#include "buddy_llama_jni.h"

#include <android/log.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cstdio>
#include <cstring>
#include <memory>
#include <mutex>
#include <sstream>
#include <string>
#include <unordered_map>
#include <vector>

#include "chat.h"
#include "common.h"
#include "ggml-backend.h"
#include "llama.h"
#include "sampling.h"

#define LOG_TAG "BuddyLlamaJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

constexpr int kBatchSize = 512;
constexpr float kDefaultTemp = 0.3f;
constexpr float kDefaultTopP = 0.9f;

void androidLlamaLogCallback(enum ggml_log_level level, const char *text, void * /*user_data*/) {
    if (!text) return;
    int prio = ANDROID_LOG_INFO;
    if (level == GGML_LOG_LEVEL_ERROR) prio = ANDROID_LOG_ERROR;
    else if (level == GGML_LOG_LEVEL_WARN) prio = ANDROID_LOG_WARN;
    else if (level == GGML_LOG_LEVEL_DEBUG) prio = ANDROID_LOG_DEBUG;
    __android_log_print(prio, LOG_TAG, "%s", text);
}

void throwJavaException(JNIEnv *env, const char *className, const char *message) {
    jclass exClass = env->FindClass(className);
    if (exClass != nullptr) {
        env->ThrowNew(exClass, message);
        env->DeleteLocalRef(exClass);
    }
}

bool validateGgufHeader(const char *path, std::string &errOut) {
    FILE *fp = std::fopen(path, "rb");
    if (!fp) {
        errOut = "Model file does not exist or is not readable";
        return false;
    }
    char magic[4] = {0, 0, 0, 0};
    const size_t n = std::fread(magic, 1, sizeof(magic), fp);
    std::fclose(fp);
    if (n != 4 || std::memcmp(magic, "GGUF", 4) != 0) {
        errOut = "Invalid GGUF header magic bytes";
        return false;
    }
    return true;
}

bool isValidUtf8(const char *string) {
    if (!string) return true;
    const auto *bytes = reinterpret_cast<const unsigned char *>(string);
    while (*bytes != 0x00) {
        int num = 0;
        if ((*bytes & 0x80) == 0x00) num = 1;
        else if ((*bytes & 0xE0) == 0xC0) num = 2;
        else if ((*bytes & 0xF0) == 0xE0) num = 3;
        else if ((*bytes & 0xF8) == 0xF0) num = 4;
        else return false;

        bytes += 1;
        for (int i = 1; i < num; ++i) {
            if ((*bytes & 0xC0) != 0x80) return false;
            bytes += 1;
        }
    }
    return true;
}

std::string jsonEscape(const std::string &s) {
    std::string out;
    out.reserve(s.size() + 8);
    for (char c : s) {
        switch (c) {
            case '\"': out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default: out += c; break;
        }
    }
    return out;
}

struct BuddyLlamaSession {
    llama_model *model = nullptr;
    llama_context *ctx = nullptr;
    llama_batch batch{};
    common_sampler *sampler = nullptr;
    int32_t n_ctx = 0;
    std::vector<llama_token> cached_tokens;
    std::atomic<bool> stop_requested{false};
    std::mutex generation_mutex;

    ~BuddyLlamaSession() {
        if (sampler) {
            common_sampler_free(sampler);
            sampler = nullptr;
        }
        if (batch.token != nullptr || batch.pos != nullptr) {
            llama_batch_free(batch);
            batch = {};
        }
        if (ctx) {
            llama_free(ctx);
            ctx = nullptr;
        }
        if (model) {
            llama_model_free(model);
            model = nullptr;
        }
    }
};

std::mutex g_backend_mutex;
bool g_backend_initialized = false;

std::mutex g_handles_mutex;
std::unordered_map<jlong, std::shared_ptr<BuddyLlamaSession>> g_handles;
jlong g_next_handle = 1;

std::shared_ptr<BuddyLlamaSession> getSession(jlong handle) {
    std::lock_guard<std::mutex> lock(g_handles_mutex);
    auto it = g_handles.find(handle);
    if (it == g_handles.end()) return nullptr;
    return it->second;
}

void ensureBackendInitialized(const char *nativeLibDir) {
    std::lock_guard<std::mutex> lock(g_backend_mutex);
    if (ggml_backend_reg_count() == 0) {
        llama_log_set(androidLlamaLogCallback, nullptr);
        if (nativeLibDir != nullptr && nativeLibDir[0] != '\0') {
            LOGI("Loading ggml backends from: %s", nativeLibDir);
            ggml_backend_load_all_from_path(nativeLibDir);
        } else {
            ggml_backend_load_all();
        }
        LOGI("ggml backend registry count=%zu", ggml_backend_reg_count());
    }
    if (!g_backend_initialized) {
        llama_backend_init();
        g_backend_initialized = true;
    }
}

std::string activeBackendNames() {
    std::vector<std::string> names;
    for (size_t i = 0; i < ggml_backend_reg_count(); ++i) {
        auto *reg = ggml_backend_reg_get(i);
        if (reg) {
            names.emplace_back(ggml_backend_reg_name(reg));
        }
    }
    if (names.empty()) return "CPU";
    std::ostringstream oss;
    for (size_t i = 0; i < names.size(); ++i) {
        if (i > 0) oss << ",";
        oss << names[i];
    }
    return oss.str();
}

template <typename TokenConsumer>
bool runGeneration(
    const std::shared_ptr<BuddyLlamaSession> &session,
    const std::string &prompt,
    int maxTokens,
    TokenConsumer &&onValidUtf8Piece,
    std::string &errorOut
) {
    std::lock_guard<std::mutex> genLock(session->generation_mutex);
    session->stop_requested.store(false);

    llama_memory_t mem = llama_get_memory(session->ctx);
    common_sampler_reset(session->sampler);

    auto promptTokens = common_tokenize(session->ctx, prompt, true, true);
    if (promptTokens.empty()) {
        errorOut = "Tokenization produced zero tokens";
        return false;
    }

    const int maxPromptTokens = std::max(1, session->n_ctx - 8);
    if (static_cast<int>(promptTokens.size()) > maxPromptTokens) {
        const int drop = static_cast<int>(promptTokens.size()) - maxPromptTokens;
        promptTokens.erase(promptTokens.begin(), promptTokens.begin() + drop);
        LOGW("Prompt truncated by %d tokens to fit context %d", drop, session->n_ctx);
    }

    // Reuse KV cache for the longest matching token prefix (system prompt + surviving conversation turns)
    size_t commonPrefix = 0;
    const size_t minLen = std::min(session->cached_tokens.size(), promptTokens.size());
    while (commonPrefix < minLen && session->cached_tokens[commonPrefix] == promptTokens[commonPrefix]) {
        ++commonPrefix;
    }
    // Always leave at least 1 token to decode so logits are freshly computed at the final prompt position
    if (commonPrefix >= promptTokens.size() && commonPrefix > 0) {
        commonPrefix = promptTokens.size() - 1;
    }

    if (commonPrefix == 0) {
        llama_memory_clear(mem, false);
        session->cached_tokens.clear();
    } else {
        const llama_pos maxPos = llama_memory_seq_pos_max(mem, 0);
        if (maxPos < 0 || (static_cast<size_t>(maxPos) + 1) < commonPrefix) {
            llama_memory_clear(mem, false);
            session->cached_tokens.clear();
            commonPrefix = 0;
        } else if ((static_cast<size_t>(maxPos) + 1) > commonPrefix ||
                   session->cached_tokens.size() > commonPrefix) {
            if (!llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(commonPrefix), -1)) {
                LOGW("llama_memory_seq_rm failed at pos %zu; clearing KV cache", commonPrefix);
                llama_memory_clear(mem, false);
                session->cached_tokens.clear();
                commonPrefix = 0;
            } else {
                session->cached_tokens.resize(commonPrefix);
            }
        }
    }

    const int nPrompt = static_cast<int>(promptTokens.size());
    const int nToEval = nPrompt - static_cast<int>(commonPrefix);
    LOGI("KV cache reuse: hit=%zu/%d tokens (eval=%d)", commonPrefix, nPrompt, nToEval);

    // Decode only the uncached prompt suffix in batches
    for (int i = static_cast<int>(commonPrefix); i < nPrompt; i += kBatchSize) {
        if (session->stop_requested.load()) {
            return true;
        }
        const int cur = std::min(nPrompt - i, kBatchSize);
        common_batch_clear(session->batch);
        for (int j = 0; j < cur; ++j) {
            const bool wantLogit = (i + j == nPrompt - 1);
            common_batch_add(session->batch, promptTokens[i + j], i + j, {0}, wantLogit);
        }
        if (llama_decode(session->ctx, session->batch) != 0) {
            // Reset KV cache cleanly if decode fails mid-suffix so subsequent turns stay consistent
            llama_memory_clear(mem, false);
            session->cached_tokens.clear();
            errorOut = "llama_decode failed during prompt evaluation";
            return false;
        }
        session->cached_tokens.insert(
            session->cached_tokens.end(),
            promptTokens.begin() + i,
            promptTokens.begin() + i + cur
        );
    }

    const llama_vocab *vocab = llama_model_get_vocab(session->model);
    int curPos = nPrompt;
    std::string utf8Buffer;

    for (int generated = 0; generated < maxTokens; ++generated) {
        if (session->stop_requested.load()) {
            LOGI("Generation cancelled by caller at token %d", generated);
            break;
        }
        if (curPos >= session->n_ctx - 1) {
            LOGW("Reached context limit (%d); stopping generation", session->n_ctx);
            break;
        }

        const llama_token tok = common_sampler_sample(session->sampler, session->ctx, -1);
        common_sampler_accept(session->sampler, tok, true);

        if (llama_vocab_is_eog(vocab, tok)) {
            break;
        }

        utf8Buffer += common_token_to_piece(session->ctx, tok);
        if (isValidUtf8(utf8Buffer.c_str())) {
            onValidUtf8Piece(utf8Buffer);
            utf8Buffer.clear();
        }

        common_batch_clear(session->batch);
        common_batch_add(session->batch, tok, curPos, {0}, true);
        if (llama_decode(session->ctx, session->batch) != 0) {
            errorOut = "llama_decode failed during token generation";
            return false;
        }
        session->cached_tokens.push_back(tok);
        ++curPos;
    }

    return true;
}

} // namespace

extern "C" {

JNIEXPORT void JNICALL
Java_com_buddy_mobile_llama_BuddyLlama_nativeInitializeBackend(
    JNIEnv *env,
    jobject /* thiz */,
    jstring native_lib_dir
) {
    const char *dir = native_lib_dir ? env->GetStringUTFChars(native_lib_dir, nullptr) : nullptr;
    ensureBackendInitialized(dir);
    if (native_lib_dir && dir) {
        env->ReleaseStringUTFChars(native_lib_dir, dir);
    }
}

JNIEXPORT jlong JNICALL
Java_com_buddy_mobile_llama_BuddyLlama_nativeInitializeModel(
    JNIEnv *env,
    jobject /* thiz */,
    jstring model_path,
    jint context_size,
    jint threads
) {
    if (model_path == nullptr || context_size <= 0 || threads <= 0) {
        throwJavaException(env, "java/lang/IllegalArgumentException", "Invalid model initialization arguments");
        return 0L;
    }

    ensureBackendInitialized(nullptr);

    const char *rawPath = env->GetStringUTFChars(model_path, nullptr);
    std::string pathStr(rawPath ? rawPath : "");
    if (rawPath) env->ReleaseStringUTFChars(model_path, rawPath);

    std::string err;
    if (!validateGgufHeader(pathStr.c_str(), err)) {
        throwJavaException(env, "java/lang/IllegalArgumentException", err.c_str());
        return 0L;
    }

    llama_model_params modelParams = llama_model_default_params();
    llama_model *model = llama_model_load_from_file(pathStr.c_str(), modelParams);
    if (!model) {
        throwJavaException(env, "java/lang/IllegalStateException", "Failed to load GGUF model");
        return 0L;
    }

    const int32_t trainCtx = llama_model_n_ctx_train(model);
    const int32_t effectiveCtx = (trainCtx > 0) ? std::min<int32_t>(context_size, trainCtx) : context_size;

    llama_context_params ctxParams = llama_context_default_params();
    ctxParams.n_ctx = static_cast<uint32_t>(effectiveCtx);
    ctxParams.n_batch = kBatchSize;
    ctxParams.n_ubatch = kBatchSize;
    ctxParams.n_threads = threads;
    ctxParams.n_threads_batch = threads;

    llama_context *ctx = llama_init_from_model(model, ctxParams);
    if (!ctx) {
        llama_model_free(model);
        throwJavaException(env, "java/lang/IllegalStateException", "Failed to allocate llama_context (insufficient memory)");
        return 0L;
    }

    auto session = std::make_shared<BuddyLlamaSession>();
    session->model = model;
    session->ctx = ctx;
    session->n_ctx = effectiveCtx;
    session->batch = llama_batch_init(kBatchSize, 0, 1);

    common_params_sampling sparams;
    sparams.temp = kDefaultTemp;
    sparams.top_p = kDefaultTopP;
    session->sampler = common_sampler_init(model, sparams);
    if (!session->sampler) {
        throwJavaException(env, "java/lang/IllegalStateException", "Failed to initialize common_sampler");
        return 0L;
    }

    std::lock_guard<std::mutex> lock(g_handles_mutex);
    const jlong handle = g_next_handle++;
    g_handles.emplace(handle, std::move(session));
    LOGI("Initialized GGUF model handle=%lld n_ctx=%d threads=%d", static_cast<long long>(handle), effectiveCtx, threads);
    return handle;
}

JNIEXPORT jstring JNICALL
Java_com_buddy_mobile_llama_BuddyLlama_nativeGenerateResponse(
    JNIEnv *env,
    jobject /* thiz */,
    jlong handle,
    jstring prompt,
    jint max_tokens
) {
    auto session = getSession(handle);
    if (!session) {
        throwJavaException(env, "java/lang/IllegalStateException", "Invalid or unloaded model handle");
        return nullptr;
    }
    if (!prompt || max_tokens <= 0) {
        throwJavaException(env, "java/lang/IllegalArgumentException", "Invalid prompt or max_tokens");
        return nullptr;
    }

    const char *rawPrompt = env->GetStringUTFChars(prompt, nullptr);
    std::string promptStr(rawPrompt ? rawPrompt : "");
    if (rawPrompt) env->ReleaseStringUTFChars(prompt, rawPrompt);

    std::string accumulated;
    std::string err;
    const bool ok = runGeneration(
        session,
        promptStr,
        max_tokens,
        [&accumulated](const std::string &piece) { accumulated += piece; },
        err
    );

    if (!ok) {
        throwJavaException(env, "java/lang/IllegalStateException", err.c_str());
        return nullptr;
    }
    return env->NewStringUTF(accumulated.c_str());
}

JNIEXPORT jint JNICALL
Java_com_buddy_mobile_llama_BuddyLlama_nativeGenerateStreaming(
    JNIEnv *env,
    jobject /* thiz */,
    jlong handle,
    jstring prompt,
    jint max_tokens,
    jobject callback
) {
    auto session = getSession(handle);
    if (!session) {
        throwJavaException(env, "java/lang/IllegalStateException", "Invalid or unloaded model handle");
        return -1;
    }
    if (!prompt || max_tokens <= 0 || !callback) {
        throwJavaException(env, "java/lang/IllegalArgumentException", "Invalid streaming arguments");
        return -1;
    }

    jclass cbClass = env->GetObjectClass(callback);
    jmethodID onTokenMethod = env->GetMethodID(cbClass, "onToken", "(Ljava/lang/String;)V");
    jmethodID onCompletedMethod = env->GetMethodID(cbClass, "onCompleted", "()V");
    jmethodID onErrorMethod = env->GetMethodID(cbClass, "onError", "(Ljava/lang/String;)V");
    env->DeleteLocalRef(cbClass);

    if (!onTokenMethod || !onCompletedMethod || !onErrorMethod) {
        throwJavaException(env, "java/lang/NoSuchMethodError", "TokenStreamCallback methods missing");
        return -1;
    }

    const char *rawPrompt = env->GetStringUTFChars(prompt, nullptr);
    std::string promptStr(rawPrompt ? rawPrompt : "");
    if (rawPrompt) env->ReleaseStringUTFChars(prompt, rawPrompt);

    std::string err;
    const bool ok = runGeneration(
        session,
        promptStr,
        max_tokens,
        [env, callback, onTokenMethod](const std::string &piece) {
            jstring jPiece = env->NewStringUTF(piece.c_str());
            if (jPiece != nullptr) {
                env->CallVoidMethod(callback, onTokenMethod, jPiece);
                env->DeleteLocalRef(jPiece);
            }
        },
        err
    );

    if (!ok) {
        jstring jErr = env->NewStringUTF(err.c_str());
        if (jErr != nullptr) {
            env->CallVoidMethod(callback, onErrorMethod, jErr);
            env->DeleteLocalRef(jErr);
        }
        return -1;
    }

    env->CallVoidMethod(callback, onCompletedMethod);
    return 0;
}

JNIEXPORT void JNICALL
Java_com_buddy_mobile_llama_BuddyLlama_nativeStopGeneration(
    JNIEnv * /* env */,
    jobject /* thiz */,
    jlong handle
) {
    auto session = getSession(handle);
    if (session) {
        session->stop_requested.store(true);
    }
}

JNIEXPORT void JNICALL
Java_com_buddy_mobile_llama_BuddyLlama_nativeClearKvCache(
    JNIEnv * /* env */,
    jobject /* thiz */,
    jlong handle
) {
    auto session = getSession(handle);
    if (session) {
        std::lock_guard<std::mutex> genLock(session->generation_mutex);
        llama_memory_clear(llama_get_memory(session->ctx), false);
        session->cached_tokens.clear();
        LOGI("Cleared KV cache for handle=%lld", static_cast<long long>(handle));
    }
}

JNIEXPORT void JNICALL
Java_com_buddy_mobile_llama_BuddyLlama_nativeUnloadModel(
    JNIEnv * /* env */,
    jobject /* thiz */,
    jlong handle
) {
    std::shared_ptr<BuddyLlamaSession> removed;
    {
        std::lock_guard<std::mutex> lock(g_handles_mutex);
        auto it = g_handles.find(handle);
        if (it != g_handles.end()) {
            removed = std::move(it->second);
            g_handles.erase(it);
        }
    }
    if (removed) {
        removed->stop_requested.store(true);
        // Acquire generation_mutex so destructor never frees while generation is still active
        std::lock_guard<std::mutex> genLock(removed->generation_mutex);
        LOGI("Unloaded GGUF model handle=%lld", static_cast<long long>(handle));
    }
}

JNIEXPORT jstring JNICALL
Java_com_buddy_mobile_llama_BuddyLlama_nativeGetModelInformation(
    JNIEnv *env,
    jobject /* thiz */,
    jlong handle
) {
    auto session = getSession(handle);
    if (!session) {
        throwJavaException(env, "java/lang/IllegalStateException", "Invalid or unloaded model handle");
        return nullptr;
    }

    char desc[256] = {0};
    llama_model_desc(session->model, desc, sizeof(desc));
    const int32_t nCtxTrain = llama_model_n_ctx_train(session->model);
    const uint64_t sizeBytes = llama_model_size(session->model);
    const uint64_t nParams = llama_model_n_params(session->model);
    const int32_t vocabSize = llama_vocab_n_tokens(llama_model_get_vocab(session->model));
    const std::string backends = activeBackendNames();

    std::ostringstream oss;
    oss << "{"
        << "\"description\":\"" << jsonEscape(desc) << "\","
        << "\"n_ctx_train\":" << nCtxTrain << ","
        << "\"n_ctx_active\":" << session->n_ctx << ","
        << "\"model_size_bytes\":" << sizeBytes << ","
        << "\"n_params\":" << nParams << ","
        << "\"vocab_size\":" << vocabSize << ","
        << "\"backends\":\"" << jsonEscape(backends) << "\""
        << "}";

    return env->NewStringUTF(oss.str().c_str());
}

JNIEXPORT jlong JNICALL
Java_com_buddy_mobile_llama_BuddyLlama_nativeGetNativeMemoryUsage(
    JNIEnv * /* env */,
    jobject /* thiz */
) {
    FILE *fp = std::fopen("/proc/self/statm", "r");
    if (!fp) return 0L;
    long totalPages = 0;
    long residentPages = 0;
    const int matched = std::fscanf(fp, "%ld %ld", &totalPages, &residentPages);
    std::fclose(fp);
    if (matched < 2 || residentPages <= 0) return 0L;
    const long pageSize = sysconf(_SC_PAGESIZE);
    return static_cast<jlong>(residentPages) * static_cast<jlong>(pageSize);
}

} // extern "C"
