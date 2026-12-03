// Thin JNI wrapper around llama.cpp for Meltype's zenz rerank: load the GGUF model (mmap), and return the
// log-likelihood of a candidate text given a zenz prompt. Everything runs in-process; nothing touches the network.
#include <jni.h>
#include <android/log.h>

#include <cmath>
#include <mutex>
#include <string>
#include <vector>

#include "llama.h"

#define TAG "MeltypeZenz"
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)

namespace {

constexpr int kMaxTokens = 256;

struct Zenz {
    llama_model *model = nullptr;
    llama_context *ctx = nullptr;
    const llama_vocab *vocab = nullptr;
    llama_batch batch{};
    int n_vocab = 0;
    // Tokens whose keys/values currently sit in the KV cache (sequence 0).
    std::vector<llama_token> cached;
    std::vector<float> logprob_scratch;
    std::mutex mu;
    std::vector<llama_token> eog;  // tokens that end a generation (zenz ends with a pad-like token, not the vocab's EOS)
};

bool g_backend_ready = false;

void log_cb(enum ggml_log_level level, const char *text, void *) {
    if (level >= GGML_LOG_LEVEL_WARN) __android_log_print(ANDROID_LOG_WARN, TAG, "%s", text);
}

std::string to_utf8(JNIEnv *env, jstring s) {
    const char *c = env->GetStringUTFChars(s, nullptr);
    std::string out(c ? c : "");
    if (c) env->ReleaseStringUTFChars(s, c);
    return out;
}

// Java's modified UTF-8 encodes supplementary characters as surrogate pairs; the candidates handed in are BMP-only
// (the Kotlin side filters the rest), so GetStringUTFChars output is valid UTF-8 here.
bool tokenize(const llama_vocab *vocab, const std::string &text, bool add_special, bool parse_special,
              std::vector<llama_token> &out) {
    out.resize(text.size() + 8);
    int n = llama_tokenize(vocab, text.c_str(), (int32_t) text.size(), out.data(), (int32_t) out.size(),
                           add_special, parse_special);
    if (n < 0) {
        out.resize(-n);
        n = llama_tokenize(vocab, text.c_str(), (int32_t) text.size(), out.data(), (int32_t) out.size(),
                           add_special, parse_special);
        if (n < 0) return false;
    }
    out.resize(n);
    return true;
}

double log_softmax_at(const float *logits, int n_vocab, llama_token tok) {
    float mx = logits[0];
    for (int i = 1; i < n_vocab; i++) if (logits[i] > mx) mx = logits[i];
    double sum = 0.0;
    for (int i = 0; i < n_vocab; i++) sum += std::exp((double) logits[i] - mx);
    return (double) logits[tok] - mx - std::log(sum);
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_io_github_sp9r_meltype_core_ZenzNative_nativeLoad(JNIEnv *env, jobject, jstring path, jint threads) {
    if (!g_backend_ready) {
        llama_log_set(log_cb, nullptr);
        llama_backend_init();
        g_backend_ready = true;
    }
    std::string p = to_utf8(env, path);
    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = 0;
    mp.load_mode = LLAMA_LOAD_MODE_MMAP;
    mp.use_extra_bufts = false;  // keep the weights in the mmapped file instead of repacked heap copies
    llama_model *model = llama_model_load_from_file(p.c_str(), mp);
    if (!model) { LOGW("model load failed"); return 0; }

    llama_context_params cp = llama_context_default_params();
    cp.n_ctx = kMaxTokens;
    cp.n_batch = kMaxTokens;
    cp.n_ubatch = kMaxTokens;
    cp.n_seq_max = 1;
    cp.n_threads = threads;
    cp.n_threads_batch = threads;
    cp.no_perf = true;
    llama_context *ctx = llama_init_from_model(model, cp);
    if (!ctx) { LOGW("context init failed"); llama_model_free(model); return 0; }

    auto *z = new Zenz();
    z->model = model;
    z->ctx = ctx;
    z->vocab = llama_model_get_vocab(model);
    z->n_vocab = llama_vocab_n_tokens(z->vocab);
    z->batch = llama_batch_init(kMaxTokens, 0, 1);
    for (int t = 0; t < z->n_vocab; t++) if (llama_vocab_is_eog(z->vocab, t)) z->eog.push_back(t);
    if (z->eog.empty()) { LOGW("no end-of-generation token"); llama_batch_free(z->batch); llama_free(ctx); llama_model_free(model); delete z; return 0; }
    return (jlong) (intptr_t) z;
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_sp9r_meltype_core_ZenzNative_nativeFree(JNIEnv *, jobject, jlong handle) {
    auto *z = (Zenz *) (intptr_t) handle;
    if (!z) return;
    {
        std::lock_guard<std::mutex> lock(z->mu);
        llama_batch_free(z->batch);
        llama_free(z->ctx);
        llama_model_free(z->model);
    }
    delete z;
}

// Log-likelihood (natural log) of `cand` followed by the end token, given `prompt`. NaN on any failure.
extern "C" JNIEXPORT jdouble JNICALL
Java_io_github_sp9r_meltype_core_ZenzNative_nativeScore(JNIEnv *env, jobject, jlong handle, jstring prompt, jstring cand) {
    auto *z = (Zenz *) (intptr_t) handle;
    if (!z) return NAN;
    std::lock_guard<std::mutex> lock(z->mu);

    std::vector<llama_token> ptoks, ctoks;
    if (!tokenize(z->vocab, to_utf8(env, prompt), true, true, ptoks) || ptoks.empty()) return NAN;
    if (!tokenize(z->vocab, to_utf8(env, cand), false, false, ctoks) || ctoks.empty()) return NAN;
    ctoks.push_back(z->eog[0]);  // placeholder for the end position; its score is taken over all end tokens below

    const int n_prompt = (int) ptoks.size();
    const int n_total = n_prompt + (int) ctoks.size();
    if (n_total > kMaxTokens) return NAN;

    std::vector<llama_token> all(ptoks);
    all.insert(all.end(), ctoks.begin(), ctoks.end());

    // Reuse the cached prompt, but always re-decode from the last prompt token so its logits exist.
    int common = 0;
    const int limit = std::min((int) z->cached.size(), n_prompt - 1);
    while (common < limit && z->cached[common] == all[common]) common++;
    llama_memory_t mem = llama_get_memory(z->ctx);
    if (!llama_memory_seq_rm(mem, 0, common, -1)) {
        llama_memory_clear(mem, true);
        common = 0;
    }
    z->cached.resize(common);

    llama_batch &b = z->batch;
    b.n_tokens = 0;
    for (int i = common; i < n_total - 1; i++) {  // the end token is only ever a target, never an input
        int k = b.n_tokens++;
        b.token[k] = all[i];
        b.pos[k] = i;
        b.n_seq_id[k] = 1;
        b.seq_id[k][0] = 0;
        b.logits[k] = (i >= n_prompt - 1) ? 1 : 0;  // these positions predict the candidate tokens and the end token
    }
    if (llama_decode(z->ctx, b) != 0) {
        LOGW("decode failed");
        llama_memory_clear(mem, true);
        z->cached.clear();
        return NAN;
    }
    z->cached.assign(all.begin(), all.end() - 1);  // the last token (end) was never fed

    double sum = 0.0;
    for (int i = n_prompt - 1; i < n_total - 1; i++) {
        const float *lg = llama_get_logits_ith(z->ctx, i - common);
        if (!lg) return NAN;
        if (i + 1 < n_total - 1) {
            sum += log_softmax_at(lg, z->n_vocab, all[i + 1]);
        } else {
            // End of the candidate: total probability of all end-of-generation tokens.
            double p = 0.0;
            for (llama_token t : z->eog) p += std::exp(log_softmax_at(lg, z->n_vocab, t));
            sum += std::log(p > 1e-300 ? p : 1e-300);
        }
    }
    return sum;
}
