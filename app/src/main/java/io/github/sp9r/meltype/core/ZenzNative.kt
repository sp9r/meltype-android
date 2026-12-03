package io.github.sp9r.meltype.core

/** JNI bridge to the in-process llama.cpp build (see app/src/main/cpp/zenz_jni.cpp). */
internal object ZenzNative {
    /** True when the native library is present (arm64 builds only). */
    val available: Boolean by lazy {
        try {
            System.loadLibrary("zenzjni")
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** Loads the GGUF model with mmap; returns a handle, or 0 on failure. */
    external fun nativeLoad(modelPath: String, threads: Int): Long

    external fun nativeFree(handle: Long)

    /** Log-likelihood (nats) of [cand] plus the end token given [prompt]; NaN on failure. */
    external fun nativeScore(handle: Long, prompt: String, cand: String): Double
}
