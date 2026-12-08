package io.github.sp9r.meltype.core

import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Asks the neural model whether a clause should read differently; implemented by [ZenzEngine]. */
interface ZenzHook {
    /**
     * A replacement for [base] chosen by the model, or null (keep [base], or the answer is not ready yet).
     * Never blocks: a missing answer is scheduled in the background and [ZenzEngine.onUpdated] fires when it lands.
     */
    fun lookup(left: String?, reading: String, base: String, candidates: List<String>): String?

    /** Call after a composition was rebuilt so the answers missing from [lookup] get computed. */
    fun flush()
}

/**
 * Optional neural rerank with zenz (GPT-2 kana-kanji model, CC BY-SA 4.0) run in-process by llama.cpp through JNI.
 * The model is memory-mapped on first use, scored on a single background thread and released after a while without
 * use, so nothing is sent off the device and no network permission is needed. Every failure falls back to Mozc's order.
 */
class ZenzEngine(
    context: Context,
    private val isKnownEnglish: (String) -> Boolean = { false },
    private val enabled: () -> Boolean
) : ZenzHook {
    private val appContext = context.applicationContext
    private val workDir = File(appContext.filesDir, "zenz")
    private val modelFile = File(workDir, "zenz.gguf")

    /** Called (on a background thread) after a batch of results was cached. */
    @Volatile
    var onUpdated: (() -> Unit)? = null

    @Volatile
    var lastError: String? = null
        private set

    private class Req(val key: String, val left: String?, val reading: String, val base: String, val cands: List<String>)

    private class Cached(val best: String?)

    private val cache = object : LinkedHashMap<String, Cached>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Cached>?): Boolean = size > 96
    }
    private val pending = AtomicReference<List<Req>?>(null)
    private val collecting = ArrayList<Req>()
    private val executor = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "zenz-worker").apply { isDaemon = true } }
    private var scheduled: ScheduledFuture<*>? = null
    private var idleStop: ScheduledFuture<*>? = null

    /** Native model handle (0 = not loaded). Only touched from the worker thread. */
    private var handle = 0L
    private var failedUntil = 0L

    val supported: Boolean
        get() = Build.SUPPORTED_ABIS.contains("arm64-v8a") && ZenzNative.available && assetPresent()

    private fun assetPresent(): Boolean = try {
        appContext.assets.openFd(MODEL_ASSET).use { it.length > 0 }
    } catch (_: Throwable) {
        false
    }

    override fun lookup(left: String?, reading: String, base: String, candidates: List<String>): String? {
        if (!enabled() || reading.length < ZenzRerank.MIN_READING_LENGTH) return null
        if (System.currentTimeMillis() < failedUntil) return null
        val cands = ZenzRerank.selectCandidates(base, candidates, reading, isKnownEnglish)
        if (cands.size < 2 || cands[0] != base) return null
        val key = ZenzRerank.cacheKey(left, reading, base, cands)
        synchronized(cache) {
            cache[key]?.let { return it.best }
        }
        synchronized(collecting) { collecting.add(Req(key, left, reading, base, cands)) }
        return null
    }

    /** Hands the uncached requests collected by [lookup] to the worker (debounced). */
    override fun flush() {
        val batch = synchronized(collecting) {
            if (collecting.isEmpty()) return
            collecting.toList().also { collecting.clear() }
        }
        pending.set(batch)
        synchronized(this) {
            scheduled?.cancel(false)
            scheduled = executor.schedule({ runBatch() }, DEBOUNCE_MS, TimeUnit.MILLISECONDS)
        }
    }

    /** Loads the model ahead of the first request (e.g. when a text field gets focus). */
    fun warmUp() {
        if (!enabled() || System.currentTimeMillis() < failedUntil) return
        executor.execute {
            if (ensureLoaded()) armIdleStop()
        }
    }

    fun shutdown() {
        executor.execute { unload() }
        executor.shutdown()
    }

    private fun runBatch() {
        val batch = pending.getAndSet(null) ?: return
        var computed = false
        for (req in batch) {
            if (pending.get() != null) break // newer typing: drop the rest, results so far stay cached
            if (synchronized(cache) { cache.containsKey(req.key) }) continue
            if (!ensureLoaded()) {
                failedUntil = System.currentTimeMillis() + RETRY_AFTER_MS
                synchronized(cache) { cache[req.key] = Cached(null) }
                break
            }
            val scores = HashMap<String, Double>()
            var ok = true
            val prompt = ZenzRerank.prompt(req.left, req.reading)
            for (cand in req.cands) {
                if (pending.get() != null) { ok = false; break }
                val s = score(prompt, cand)
                if (s == null) { ok = false; break }
                scores[cand] = s
            }
            if (ok) {
                val best = ZenzRerank.pick(req.base, scores)
                synchronized(cache) { cache[req.key] = Cached(best) }
                computed = true
            }
        }
        armIdleStop()
        if (computed) onUpdated?.invoke()
    }

    /** Diagnostic run for the on-device check: load time, per-candidate scores, latency and memory. */
    fun selfTest(): String = executor.submit<String> {
        val sb = StringBuilder()
        sb.append("rss_before_load=").append(selfStatus("VmRSS")).append(" anon=").append(selfStatus("RssAnon")).append("\n")
        val t0 = System.currentTimeMillis()
        val up = ensureLoaded()
        sb.append("supported=$supported load=$up ms=${System.currentTimeMillis() - t0} err=$lastError\n")
        if (up) {
            val cases = listOf(
                Triple("私は", "はしをわたる", listOf("橋を渡る", "端を渡る", "箸を渡る")),
                Triple("ご飯を食べるときは", "はしをつかう", listOf("橋を使う", "端を使う", "箸を使う")),
                Triple("", "きしゃのきしゃがきしゃできしゃした", listOf("汽車の記者が貴社で帰社した", "記者の汽車が貴社で帰社した"))
            )
            for ((left, reading, cands) in cases) {
                val prompt = ZenzRerank.prompt(left, reading)
                for (c in cands) {
                    val t = System.currentTimeMillis()
                    val s = score(prompt, c)
                    sb.append("$left|$reading|$c score=$s ms=${System.currentTimeMillis() - t}\n")
                }
            }
            sb.append("rss=").append(selfStatus("VmRSS")).append(" rss_anon=").append(selfStatus("RssAnon"))
                .append(" rss_file=").append(selfStatus("RssFile")).append("\n")
        }
        unload()
        Runtime.getRuntime().gc()
        sb.append("rss_after_unload=").append(selfStatus("VmRSS")).append(" anon=").append(selfStatus("RssAnon")).append("\n")
        sb.toString()
    }.get(120, TimeUnit.SECONDS)

    private fun selfStatus(key: String): String = try {
        File("/proc/self/status").readLines().firstOrNull { it.startsWith("$key:") }?.substringAfter(':')?.trim() ?: "n/a"
    } catch (_: Throwable) {
        "n/a"
    }

    private fun armIdleStop() {
        synchronized(this) {
            idleStop?.cancel(false)
            idleStop = executor.schedule({ unload() }, IDLE_STOP_MS, TimeUnit.MILLISECONDS)
        }
    }

    // --- model lifecycle (worker thread only) ---

    private fun ensureLoaded(): Boolean {
        if (handle != 0L) return true
        try {
            if (!supported) { lastError = "unsupported"; return false }
            workDir.mkdirs()
            val asset = appContext.assets.openFd(MODEL_ASSET).use { it.length }
            if (!modelFile.exists() || modelFile.length() != asset) {
                val tmp = File(workDir, "zenz.gguf.part")
                appContext.assets.open(MODEL_ASSET).use { input ->
                    FileOutputStream(tmp).use { out -> input.copyTo(out, 1 shl 20) }
                }
                if (!tmp.renameTo(modelFile)) { lastError = "model rename failed"; return false }
            }
            val h = ZenzNative.nativeLoad(modelFile.absolutePath, THREADS)
            if (h == 0L) { lastError = "model load failed"; return false }
            handle = h
            lastError = null
            return true
        } catch (t: Throwable) {
            lastError = t.toString()
            Log.w(TAG, "zenz load failed", t)
            return false
        }
    }

    private fun unload() {
        val h = handle
        handle = 0L
        if (h != 0L) {
            try { ZenzNative.nativeFree(h) } catch (_: Throwable) {}
        }
    }

    // --- scoring ---

    /** Log-likelihood of [cand] given [prompt] (sum over its tokens plus the end token), or null on failure. */
    internal fun score(prompt: String, cand: String): Double? {
        if (handle == 0L) return null
        val s = try { ZenzNative.nativeScore(handle, prompt, cand) } catch (_: Throwable) { Double.NaN }
        return if (s.isNaN()) null else s
    }

    companion object {
        private const val TAG = "MeltypeZenz"
        const val MODEL_ASSET = "zenz.gguf"
        private const val DEBOUNCE_MS = 120L
        private const val IDLE_STOP_MS = 90_000L
        private const val RETRY_AFTER_MS = 60_000L
        private const val THREADS = 3
    }
}
