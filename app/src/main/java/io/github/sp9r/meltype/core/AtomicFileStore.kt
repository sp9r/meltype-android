package io.github.sp9r.meltype.core

import java.io.File
import java.io.FileOutputStream

/**
 * Atomic persistence helper with backup and empty-overwrite protection (#2298).
 * Writes via a temporary file + fsync + atomic replace, keeps a `.bak` copy of
 * valid non-empty payloads, and archives corrupt payloads as `.broken`.
 */
object AtomicFileStore {

    sealed class ReadResult<out T> {
        data object Missing : ReadResult<Nothing>()
        data class Ok<T>(val value: T, val fromBackup: Boolean = false) : ReadResult<T>()
        data object Corrupt : ReadResult<Nothing>()
    }

    /**
     * Atomically writes [content] to [target].
     * When [allowEmptyOverwrite] is false and [isEmptyPayload] is true for [content],
     * an existing non-empty [target] will not be overwritten.
     */
    @Synchronized
    fun writeAtomic(
        target: File,
        content: String,
        allowEmptyOverwrite: Boolean = true,
        isEmptyPayload: (String) -> Boolean = { it.isBlank() || it.trim() == "[]" }
    ): Boolean {
        val parent = target.parentFile ?: return false
        if (!parent.exists() && !parent.mkdirs()) return false

        if (!allowEmptyOverwrite && isEmptyPayload(content) && target.isFile) {
            val existing = runCatching { target.readText(Charsets.UTF_8) }.getOrNull()
            if (existing != null && !isEmptyPayload(existing)) {
                return false
            }
        }

        val bak = File(parent, "${target.name}.bak")
        if (target.isFile && target.length() > 0L) {
            val existing = runCatching { target.readText(Charsets.UTF_8) }.getOrNull()
            if (existing != null && !isEmptyPayload(existing)) {
                writeTempAndReplace(bak, existing)
            }
        }
        return writeTempAndReplace(target, content)
    }

    /**
     * Reads [target] with [parse]. On parse failure, copies [target] to `.broken` and
     * falls back to `.bak` if valid.
     */
    @Synchronized
    fun <T> readWithBackup(target: File, parse: (String) -> T?): ReadResult<T> {
        val bak = File(target.parentFile, "${target.name}.bak")
        if (!target.isFile) {
            if (bak.isFile) {
                val bakText = runCatching { bak.readText(Charsets.UTF_8) }.getOrNull()
                val parsedBak = bakText?.let { runCatching { parse(it) }.getOrNull() }
                if (parsedBak != null) return ReadResult.Ok(parsedBak, fromBackup = true)
            }
            return ReadResult.Missing
        }
        val text = runCatching { target.readText(Charsets.UTF_8) }.getOrNull() ?: return ReadResult.Corrupt
        val parsed = runCatching { parse(text) }.getOrNull()
        if (parsed != null) return ReadResult.Ok(parsed, fromBackup = false)

        // Preserve broken content for diagnostics and try backup.
        val broken = File(target.parentFile, "${target.name}.broken")
        runCatching { target.copyTo(broken, overwrite = true) }
        if (bak.isFile) {
            val bakText = runCatching { bak.readText(Charsets.UTF_8) }.getOrNull()
            val parsedBak = bakText?.let { runCatching { parse(it) }.getOrNull() }
            if (parsedBak != null) return ReadResult.Ok(parsedBak, fromBackup = true)
        }
        return ReadResult.Corrupt
    }

    private fun writeTempAndReplace(dest: File, content: String): Boolean {
        val parent = dest.parentFile ?: return false
        val tmp = File(parent, "${dest.name}.${System.nanoTime()}.tmp")
        return try {
            FileOutputStream(tmp).use { fos ->
                fos.write(content.toByteArray(Charsets.UTF_8))
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            if (tmp.renameTo(dest)) {
                true
            } else {
                // Fallback when destination exists on filesystems where renameTo does not overwrite
                dest.writeText(content, Charsets.UTF_8)
                tmp.delete()
                true
            }
        } catch (_: Throwable) {
            runCatching { tmp.delete() }
            false
        }
    }
}
