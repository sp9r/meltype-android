package io.github.sp9r.meltype.core

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Build
import android.util.Log
import org.json.JSONObject
import java.io.ByteArrayOutputStream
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
 * Optional neural rerank with zenz (GPT-2 kana-kanji model, CC BY-SA 4.0) run by the official llama.cpp server binary.
 * The binary ships as a native library, runs as a child process of the keyboard and talks HTTP over a UNIX socket
 * in the app's private storage, so nothing is sent off the device and no network permission is needed.
 * Every failure falls back to Mozc's own order.
 */
class ZenzEngine(context: Context, private val enabled: () -> Boolean) : ZenzHook {
    private val appContext = context.applicationContext
    private val workDir = File(appContext.filesDir, "zenz")
    private val sockFile = File(workDir, "zenz.sock")
    private val modelFile = File(workDir, "zenz.gguf")
    private val serverBinary = File(appContext.applicationInfo.nativeLibraryDir, "libzenzserver.so")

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
    private var process: Process? = null
    private var failedUntil = 0L

    val supported: Boolean
        get() = Build.SUPPORTED_ABIS.contains("arm64-v8a") && serverBinary.exists() && assetPresent()

    private fun assetPresent(): Boolean = try {
        appContext.assets.openFd(MODEL_ASSET).use { it.length > 0 }
    } catch (_: Throwable) {
        false
    }

    override fun lookup(left: String?, reading: String, base: String, candidates: List<String>): String? {
        if (!enabled() || reading.length < ZenzRerank.MIN_READING_LENGTH) return null
        if (System.currentTimeMillis() < failedUntil) return null
        val cands = ZenzRerank.selectCandidates(base, candidates)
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

    /** Starts the server ahead of the first request (e.g. when a text field gets focus). */
    fun warmUp() {
        if (!enabled() || System.currentTimeMillis() < failedUntil) return
        executor.execute {
            if (ensureServer()) armIdleStop()
        }
    }

    fun shutdown() {
        executor.execute { stopServer() }
        executor.shutdown()
    }

    private fun runBatch() {
        val batch = pending.getAndSet(null) ?: return
        var computed = false
        for (req in batch) {
            if (pending.get() != null) break // newer typing: drop the rest, results so far stay cached
            if (synchronized(cache) { cache.containsKey(req.key) }) continue
            if (!ensureServer()) {
                failedUntil = System.currentTimeMillis() + RETRY_AFTER_MS
                synchronized(cache) { cache[req.key] = Cached(null) }
                break
            }
            val scores = HashMap<String, Double>()
            var ok = true
            for (cand in req.cands) {
                if (pending.get() != null) { ok = false; break }
                val s = score(ZenzRerank.prompt(req.left, req.reading), cand)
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

    /** Diagnostic run for the on-device check: start time, per-candidate scores and latency. */
    fun selfTest(): String = executor.submit<String> {
        val sb = StringBuilder()
        val t0 = System.currentTimeMillis()
        val up = ensureServer()
        sb.append("supported=$supported start=$up ms=${System.currentTimeMillis() - t0} err=$lastError\n")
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
            val rss = try { File("/proc/${processPid()}/status").readLines().filter { it.startsWith("VmRSS") }.joinToString() } catch (_: Throwable) { "n/a" }
            sb.append("server_rss=$rss\n")
        }
        sb.append("log_tail=").append(lastServerLog.takeLast(400))
        sb.toString()
    }.get(120, TimeUnit.SECONDS)

    private fun processPid(): Long = try {
        val f = process!!.javaClass.getDeclaredField("pid")
        f.isAccessible = true
        (f.get(process) as Number).toLong()
    } catch (_: Throwable) { -1L }

    private fun armIdleStop() {
        synchronized(this) {
            idleStop?.cancel(false)
            idleStop = executor.schedule({ stopServer() }, IDLE_STOP_MS, TimeUnit.MILLISECONDS)
        }
    }

    // --- server process ---

    private fun ensureServer(): Boolean {
        val p = process
        if (p != null && p.isAlive && sockFile.exists()) return true
        stopServer()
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
            sockFile.delete()
            val cmd = listOf(
                serverBinary.absolutePath, "-m", modelFile.absolutePath,
                "--host", sockFile.absolutePath,
                "--no-webui", "--no-slots", "--no-warmup", "-np", "1", "-c", "512", "-t", "3"
            )
            val pb = ProcessBuilder(cmd).directory(workDir).redirectErrorStream(true)
            pb.environment()["LD_LIBRARY_PATH"] = appContext.applicationInfo.nativeLibraryDir
            val proc = pb.start()
            process = proc
            Thread({
                try {
                    val tail = ByteArrayOutputStream()
                    val buf = ByteArray(4096)
                    proc.inputStream.use { ins ->
                        while (true) {
                            val n = ins.read(buf)
                            if (n < 0) break
                            tail.write(buf, 0, n)
                            if (tail.size() > 16384) {
                                val keep = tail.toByteArray().takeLast(4096).toByteArray()
                                tail.reset(); tail.write(keep)
                            }
                            lastServerLog = String(tail.toByteArray(), Charsets.UTF_8)
                        }
                    }
                } catch (_: Throwable) {
                }
            }, "zenz-log").apply { isDaemon = true }.start()
            val deadline = System.currentTimeMillis() + START_TIMEOUT_MS
            while (System.currentTimeMillis() < deadline) {
                if (!proc.isAlive) {
                    lastError = "server exited: " + lastServerLog.takeLast(300)
                    return false
                }
                if (sockFile.exists() && httpGet("/health") != null) return true
                Thread.sleep(40)
            }
            lastError = "server start timeout: " + lastServerLog.takeLast(300)
            stopServer()
            return false
        } catch (t: Throwable) {
            lastError = t.toString()
            Log.w(TAG, "zenz start failed", t)
            stopServer()
            return false
        }
    }

    @Volatile
    private var lastServerLog: String = ""

    private fun stopServer() {
        process?.let {
            try { it.destroy() } catch (_: Throwable) {}
        }
        process = null
        sockFile.delete()
    }

    // --- scoring ---

    /** Log-likelihood of [cand] given [prompt] (sum over its tokens plus the end token), or null on failure. */
    internal fun score(prompt: String, cand: String): Double? {
        val body = JSONObject()
            .put("prompt", prompt)
            .put("grammar", ZenzRerank.grammarFor(cand))
            .put("n_predict", (cand.length * 4 + 8).coerceAtMost(128))
            .put("n_probs", 1)
            .put("temperature", 0)
            .put("cache_prompt", true)
            .toString()
        val resp = httpPost("/completion", body) ?: return null
        return try {
            val j = JSONObject(resp)
            val probs = j.optJSONArray("completion_probabilities") ?: return null
            if (probs.length() == 0 || j.optString("content") != cand) return Double.NEGATIVE_INFINITY
            var sum = 0.0
            for (i in 0 until probs.length()) sum += probs.getJSONObject(i).getDouble("logprob")
            sum
        } catch (_: Throwable) {
            null
        }
    }

    private fun httpGet(path: String): String? = http("GET", path, null)
    private fun httpPost(path: String, body: String): String? = http("POST", path, body)

    private fun http(method: String, path: String, body: String?): String? {
        val sock = LocalSocket()
        try {
            sock.connect(LocalSocketAddress(sockFile.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
            sock.soTimeout = REQUEST_TIMEOUT_MS
            val bytes = body?.toByteArray(Charsets.UTF_8)
            val head = StringBuilder("$method $path HTTP/1.1\r\nHost: zenz\r\nConnection: close\r\n")
            if (bytes != null) head.append("Content-Type: application/json\r\nContent-Length: ${bytes.size}\r\n")
            head.append("\r\n")
            val out = sock.outputStream
            out.write(head.toString().toByteArray(Charsets.ISO_8859_1))
            if (bytes != null) out.write(bytes)
            out.flush()
            val data = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            val ins = sock.inputStream
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                data.write(buf, 0, n)
            }
            return parseResponse(data.toByteArray())
        } catch (_: Throwable) {
            return null
        } finally {
            try { sock.close() } catch (_: Throwable) {}
        }
    }

    companion object {
        private const val TAG = "MeltypeZenz"
        const val MODEL_ASSET = "zenz.gguf"
        private const val DEBOUNCE_MS = 120L
        private const val IDLE_STOP_MS = 150_000L
        private const val RETRY_AFTER_MS = 60_000L
        private const val START_TIMEOUT_MS = 20_000L
        private const val REQUEST_TIMEOUT_MS = 5_000

        /** Body of a 200 response (de-chunked), or null for any other status or a malformed reply. */
        internal fun parseResponse(raw: ByteArray): String? {
            val text = String(raw, Charsets.ISO_8859_1)
            val split = text.indexOf("\r\n\r\n")
            if (split < 0) return null
            val head = text.substring(0, split)
            val status = head.lineSequence().firstOrNull()?.split(' ')?.getOrNull(1)?.toIntOrNull()
            if (status != 200) return null
            val bodyBytes = raw.copyOfRange(split + 4, raw.size)
            val chunked = head.lineSequence().any { it.startsWith("Transfer-Encoding:", true) && it.contains("chunked", true) }
            val decoded = if (chunked) dechunk(bodyBytes) ?: return null else bodyBytes
            return String(decoded, Charsets.UTF_8)
        }

        private fun dechunk(b: ByteArray): ByteArray? {
            val out = ByteArrayOutputStream()
            var i = 0
            while (i < b.size) {
                var j = i
                while (j + 1 < b.size && !(b[j] == '\r'.code.toByte() && b[j + 1] == '\n'.code.toByte())) j++
                if (j + 1 >= b.size) return null
                val size = String(b, i, j - i, Charsets.ISO_8859_1).substringBefore(';').trim().toIntOrNull(16) ?: return null
                i = j + 2
                if (size == 0) return out.toByteArray()
                if (i + size > b.size) return null
                out.write(b, i, size)
                i += size + 2
            }
            return null
        }
    }
}
