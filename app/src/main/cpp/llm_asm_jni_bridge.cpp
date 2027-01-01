#include <jni.h>
#include <android/log.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cctype>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <exception>
#include <mutex>
#include <sstream>
#include <string>
#include <type_traits>
#include <utility>
#include <vector>

#if defined(FERRITE_HAS_LLAMA_MTMD) && FERRITE_HAS_LLAMA_MTMD == 1
#include "llama.h"
#include "mtmd.h"
#include "mtmd-helper.h"
#endif

#define ASM_LOG_TAG "FerriteLlmAsmJNI"
#define ASM_LOGI(...) __android_log_print(ANDROID_LOG_INFO, ASM_LOG_TAG, __VA_ARGS__)
#define ASM_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, ASM_LOG_TAG, __VA_ARGS__)

extern "C" {
#if defined(__aarch64__)
// Reserved ARM64 NEON kernels exported by llm_asm_arm64_neon.S.
// Currently not invoked inside runInferenceLoop (llama.cpp executes its own ggml kernels);
// symbols are retained for future direct wiring and static/object completeness.
float ferrite_asm_q8_0_vec_dot(const void* q8_weights, const void* q8_activations, int64_t num_blocks);
float ferrite_asm_q4_0_vec_dot(const void* q4_weights, const void* q8_activations, int64_t num_blocks);
float ferrite_asm_q4_k_vec_dot(const void* q4_k_weights, const void* q8_activations, int64_t num_super_blocks);
float ferrite_asm_q6_k_vec_dot(const void* q6_k_weights, const void* q8_activations, int64_t num_super_blocks);
float ferrite_asm_f16_vec_dot(const uint16_t* f16_weights, const float* x, int64_t n);
float ferrite_asm_f32_vec_dot(const float* a, const float* b, int64_t n);
void ferrite_asm_rmsnorm_f32(float* out, const float* x, const float* weight, int64_t n, float eps);
void ferrite_asm_vec_mul_f32(float* out, const float* a, const float* b, int64_t n);
#endif
}

namespace {

inline std::string jstringToUtf8(JNIEnv* env, jstring jstr) {
    if (jstr == nullptr) return {};
    const char* raw = env->GetStringUTFChars(jstr, nullptr);
    std::string out = raw ? std::string(raw) : std::string();
    if (raw) env->ReleaseStringUTFChars(jstr, raw);
    return out;
}

inline size_t incompleteUtf8TailBytes(const std::string& s) {
    if (s.empty()) return 0;
    const size_t n = s.size();
    size_t i = n;
    while (i > 0 && (n - i) < 4 && (static_cast<unsigned char>(s[i - 1]) & 0xC0u) == 0x80u) {
        --i;
    }
    if (i == 0) return n;
    const unsigned char lead = static_cast<unsigned char>(s[i - 1]);
    size_t expected = 1;
    if ((lead & 0x80u) == 0x00u) expected = 1;
    else if ((lead & 0xE0u) == 0xC0u) expected = 2;
    else if ((lead & 0xF0u) == 0xE0u) expected = 3;
    else if ((lead & 0xF8u) == 0xF0u) expected = 4;
    else return 0;

    const size_t have = n - (i - 1);
    return (have < expected) ? have : 0;
}

inline jstring toSafeJString(JNIEnv* env, const std::string& text) {
    if (env == nullptr) return nullptr;
    if (text.empty()) {
        jstring empty = env->NewStringUTF("");
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return nullptr;
        }
        return empty;
    }
    const jsize byteLen = static_cast<jsize>(std::min<size_t>(text.size(), static_cast<size_t>(INT32_MAX)));
    jbyteArray bytes = env->NewByteArray(byteLen);
    if (bytes == nullptr || env->ExceptionCheck()) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        if (bytes != nullptr) env->DeleteLocalRef(bytes);
        return nullptr;
    }
    env->SetByteArrayRegion(bytes, 0, byteLen, reinterpret_cast<const jbyte*>(text.data()));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        env->DeleteLocalRef(bytes);
        return nullptr;
    }
    jclass strClass = env->FindClass("java/lang/String");
    if (strClass == nullptr || env->ExceptionCheck()) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(bytes);
        if (strClass != nullptr) env->DeleteLocalRef(strClass);
        return nullptr;
    }
    jmethodID ctor = env->GetMethodID(strClass, "<init>", "([BLjava/lang/String;)V");
    jstring utf8Charset = env->NewStringUTF("UTF-8");
    jstring result = nullptr;
    if (ctor != nullptr && utf8Charset != nullptr && !env->ExceptionCheck()) {
        result = static_cast<jstring>(env->NewObject(strClass, ctor, bytes, utf8Charset));
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            result = nullptr;
        }
    } else if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
    if (utf8Charset != nullptr) env->DeleteLocalRef(utf8Charset);
    env->DeleteLocalRef(strClass);
    env->DeleteLocalRef(bytes);
    return result;
}

inline void emitBufferedUtf8(
    JNIEnv* env,
    jobject callback,
    jmethodID onTokenMethod,
    std::string& utf8Carry,
    const std::string& piece,
    bool flushAll
) {
    utf8Carry.append(piece);
    if (utf8Carry.empty()) return;

    const size_t tail = flushAll ? 0 : incompleteUtf8TailBytes(utf8Carry);
    const size_t readyLen = utf8Carry.size() - tail;
    if (readyLen == 0) return;

    std::string emitStr = utf8Carry.substr(0, readyLen);
    utf8Carry.erase(0, readyLen);

    jstring jTok = toSafeJString(env, emitStr);
    if (jTok != nullptr) {
        env->CallVoidMethod(callback, onTokenMethod, jTok);
        env->DeleteLocalRef(jTok);
    }
}

#if defined(FERRITE_HAS_LLAMA_MTMD) && FERRITE_HAS_LLAMA_MTMD == 1

static std::once_flag gLlamaBackendOnce;

// SFINAE helper for llama_sampler_init_penalties (4-arg vs 5-arg across llama.cpp commits)
template <typename Fn>
auto createPenaltiesSamplerImpl(Fn fn, int32_t penaltyLastN, float repeatPenalty, float presencePenalty, int)
    -> decltype(fn(penaltyLastN, repeatPenalty, 0.0f, presencePenalty)) {
    return fn(penaltyLastN, repeatPenalty, 0.0f, presencePenalty);
}

template <typename Fn>
auto createPenaltiesSamplerImpl(Fn fn, int32_t penaltyLastN, float repeatPenalty, float presencePenalty, long)
    -> decltype(fn(0, penaltyLastN, repeatPenalty, 0.0f, presencePenalty)) {
    return fn(0, penaltyLastN, repeatPenalty, 0.0f, presencePenalty);
}

inline llama_sampler* createPenaltiesSamplerCompat(int32_t penaltyLastN, float repeatPenalty, float presencePenalty) {
    return createPenaltiesSamplerImpl(&llama_sampler_init_penalties, penaltyLastN, repeatPenalty, presencePenalty, 0);
}

// SFINAE helper for llama_context_params KV cache type_k / type_v (0=F16, 1=Q8_0, 2=Q4_0)
template <typename T, typename = void>
struct HasKvTypeFields : std::false_type {};
template <typename T>
struct HasKvTypeFields<T, std::void_t<decltype(std::declval<T>().type_k), decltype(std::declval<T>().type_v)>> : std::true_type {};

template <typename T>
inline void configureKvCachePrecisionCompat(T& cparams, int kvPrecision) {
    if constexpr (HasKvTypeFields<T>::value) {
        if (kvPrecision == 1) {
            cparams.type_k = GGML_TYPE_Q8_0;
            cparams.type_v = GGML_TYPE_Q8_0;
        } else if (kvPrecision == 2) {
            cparams.type_k = GGML_TYPE_Q4_0;
            cparams.type_v = GGML_TYPE_Q4_0;
        } else {
            cparams.type_k = GGML_TYPE_F16;
            cparams.type_v = GGML_TYPE_F16;
        }
    }
}

// SFINAE helper for mtmd_input_text (.text_len optional across commits)
template <typename T, typename = void>
struct HasTextLenField : std::false_type {};

template <typename T>
struct HasTextLenField<T, std::void_t<decltype(std::declval<T>().text_len)>> : std::true_type {};

template <typename T>
inline void assignMtmdTextLen(T& t, size_t len) {
    if constexpr (HasTextLenField<T>::value) {
        t.text_len = len;
    }
}

// SFINAE helpers for llama_model_params (use_mmap / use_mlock / no_mmap across llama.cpp commits)
template <typename T, typename = void>
struct HasUseMmapField : std::false_type {};
template <typename T>
struct HasUseMmapField<T, std::void_t<decltype(std::declval<T>().use_mmap)>> : std::true_type {};

template <typename T, typename = void>
struct HasUseMlockField : std::false_type {};
template <typename T>
struct HasUseMlockField<T, std::void_t<decltype(std::declval<T>().use_mlock)>> : std::true_type {};

template <typename T, typename = void>
struct HasNoMmapField : std::false_type {};
template <typename T>
struct HasNoMmapField<T, std::void_t<decltype(std::declval<T>().no_mmap)>> : std::true_type {};

template <typename T, typename = void>
struct HasNUbatchField : std::false_type {};
template <typename T>
struct HasNUbatchField<T, std::void_t<decltype(std::declval<T>().n_ubatch)>> : std::true_type {};

template <typename T, typename = void>
struct HasFlashAttnTypeField : std::false_type {};
template <typename T>
struct HasFlashAttnTypeField<T, std::void_t<decltype(std::declval<T>().flash_attn_type)>> : std::true_type {};

template <typename T, typename = void>
struct HasFlashAttnBoolField : std::false_type {};
template <typename T>
struct HasFlashAttnBoolField<T, std::void_t<decltype(std::declval<T>().flash_attn)>> : std::true_type {};

template <typename T>
inline void configureModelParamsCompat(T& mparams, int loadMode = 0) {
    // Kotlin ModelLoadMode ordinal mapping: 0 = MMAP, 1 = MLOCK, 2 = STANDARD (no mmap)
    const bool useMmap = (loadMode != 2);
    const bool useMlock = (loadMode == 1);
    if constexpr (HasUseMmapField<T>::value) {
        mparams.use_mmap = useMmap;
    }
    if constexpr (HasUseMlockField<T>::value) {
        mparams.use_mlock = useMlock;
    }
    if constexpr (HasNoMmapField<T>::value) {
        mparams.no_mmap = !useMmap;
    }
}

template <typename T>
inline void configureStudioContextParamsCompat(T& cparams, int safeBatch, int safeUbatch, bool flashAttn) {
    cparams.n_batch = static_cast<uint32_t>(std::max(1, std::min(safeBatch, static_cast<int>(cparams.n_ctx))));
    if constexpr (HasNUbatchField<T>::value) {
        cparams.n_ubatch = static_cast<uint32_t>(std::max(1, std::min(safeUbatch, static_cast<int>(cparams.n_batch))));
    }
    if constexpr (HasFlashAttnTypeField<T>::value) {
        using FaType = std::decay_t<decltype(cparams.flash_attn_type)>;
        cparams.flash_attn_type = static_cast<FaType>(flashAttn ? 1 : 0);
    } else if constexpr (HasFlashAttnBoolField<T>::value) {
        cparams.flash_attn = flashAttn;
    }
}

struct LlmAsmHandle {
    llama_model* model = nullptr;
    llama_context* ctx = nullptr;
    mtmd_context* mtmd = nullptr;

    int nCtx = 2048;
    int nThreads = 4;
    float minP = 0.0f;
    int seed = -1;
    std::string modelDesc;
    std::string mmprojPath;
    std::string lastError;

    std::atomic<bool> cancelRequested{false};
    std::mutex sessionMutex;

    ~LlmAsmHandle() {
        if (mtmd != nullptr) {
            mtmd_free(mtmd);
            mtmd = nullptr;
        }
        if (ctx != nullptr) {
            llama_free(ctx);
            ctx = nullptr;
        }
        if (model != nullptr) {
            llama_model_free(model);
            model = nullptr;
        }
    }
};

static std::string buildFormattedPrompt(
    LlmAsmHandle* handle,
    const std::string& systemPrompt,
    const std::vector<std::pair<std::string, std::string>>& turns
) {
    std::vector<std::string> rolesOwned;
    std::vector<std::string> contentsOwned;
    rolesOwned.reserve(turns.size() + 1);
    contentsOwned.reserve(turns.size() + 1);

    if (!systemPrompt.empty()) {
        rolesOwned.emplace_back("system");
        contentsOwned.emplace_back(systemPrompt);
    }
    for (const auto& t : turns) {
        rolesOwned.push_back(t.first.empty() ? "user" : t.first);
        contentsOwned.push_back(t.second);
    }

    std::vector<llama_chat_message> msgs;
    msgs.reserve(rolesOwned.size());
    for (size_t i = 0; i < rolesOwned.size(); ++i) {
        msgs.push_back(llama_chat_message{
            rolesOwned[i].c_str(),
            contentsOwned[i].c_str()
        });
    }

    const char* tmpl = handle->model ? llama_model_chat_template(handle->model, nullptr) : nullptr;
    if (!msgs.empty()) {
        int32_t needed = llama_chat_apply_template(tmpl, msgs.data(), msgs.size(), true, nullptr, 0);
        if (needed > 0 && needed < 1024 * 1024) {
            std::string formatted(static_cast<size_t>(needed), '\0');
            int32_t written = llama_chat_apply_template(
                tmpl,
                msgs.data(),
                msgs.size(),
                true,
                formatted.data(),
                static_cast<int32_t>(formatted.size()) + 1
            );
            if (written > 0) {
                formatted.resize(static_cast<size_t>(written));
                return formatted;
            }
        }
    }

    // ChatML fallback (compatible with Qwen / InternVL / SmolLM / Hermes)
    std::ostringstream oss;
    for (size_t i = 0; i < rolesOwned.size(); ++i) {
        oss << "<|im_start|>" << rolesOwned[i] << "\n"
            << contentsOwned[i] << "<|im_end|>\n";
    }
    oss << "<|im_start|>assistant\n";
    return oss.str();
}

#if defined(__clang__)
#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wdeprecated-declarations"
#endif

static int runInferenceLoop(
    JNIEnv* env,
    LlmAsmHandle* handle,
    const std::string& systemPrompt,
    const std::vector<std::pair<std::string, std::string>>& inputTurns,
    const uint8_t* imageRgb,
    int imageWidth,
    int imageHeight,
    int maxTokens,
    float temperature,
    float topP,
    int topK,
    float presencePenalty,
    float repeatPenalty,
    jobject callback,
    jmethodID onTokenMethod
) {
    std::lock_guard<std::mutex> lock(handle->sessionMutex);
    handle->cancelRequested.store(false);
    if (handle->model == nullptr || handle->ctx == nullptr) {
        handle->lastError = "llama.cpp context is not initialized.";
        return -1;
    }

    llama_memory_clear(llama_get_memory(handle->ctx), true);

    std::vector<std::pair<std::string, std::string>> turns = inputTurns;
    const bool useImage = (
        imageRgb != nullptr &&
        imageWidth > 0 &&
        imageHeight > 0 &&
        handle->mtmd != nullptr
    );

    if (useImage) {
        const char* mediaMarkerC = mtmd_default_marker();
        const std::string marker = (mediaMarkerC != nullptr && mediaMarkerC[0] != '\0')
            ? std::string(mediaMarkerC)
            : std::string("<__media__>");

        bool injected = false;
        for (auto it = turns.rbegin(); it != turns.rend(); ++it) {
            if (it->first == "user") {
                if (it->second.find(marker) == std::string::npos) {
                    it->second = marker + "\n" + it->second;
                }
                injected = true;
                break;
            }
        }
        if (!injected) {
            turns.emplace_back("user", marker + "\nDescribe what is shown in this image.");
        }
    }

    const std::string formattedPrompt = buildFormattedPrompt(handle, systemPrompt, turns);
    const llama_vocab* vocab = llama_model_get_vocab(handle->model);
    const int32_t nBatch = std::min(512, std::max(64, handle->nCtx / 2));
    llama_pos nPast = 0;

    if (useImage) {
        mtmd_bitmap* bmp = mtmd_bitmap_init(
            static_cast<uint32_t>(imageWidth),
            static_cast<uint32_t>(imageHeight),
            imageRgb
        );
        if (bmp == nullptr) {
            handle->lastError = "Failed to allocate mtmd_bitmap for RGB image.";
            return -2;
        }
        const mtmd_bitmap* bitmaps[] = { bmp };

        mtmd_input_text textInput{};
        textInput.text = formattedPrompt.c_str();
        assignMtmdTextLen(textInput, formattedPrompt.size());
        textInput.add_special = true;
        textInput.parse_special = true;

        mtmd_input_chunks* chunks = mtmd_input_chunks_init();
        int32_t tokStatus = mtmd_tokenize(handle->mtmd, chunks, &textInput, bitmaps, 1);
        mtmd_bitmap_free(bmp);

        if (tokStatus != 0) {
            mtmd_input_chunks_free(chunks);
            handle->lastError = "mtmd_tokenize failed (code " + std::to_string(tokStatus) + ")";
            return -3;
        }

        llama_pos newNPast = 0;
        int32_t evalStatus = mtmd_helper_eval_chunks(
            handle->mtmd,
            handle->ctx,
            chunks,
            0,
            0,
            nBatch,
            true,
            &newNPast
        );
        mtmd_input_chunks_free(chunks);

        if (evalStatus != 0) {
            handle->lastError = "mtmd_helper_eval_chunks failed (code " + std::to_string(evalStatus) + ")";
            return -4;
        }
        nPast = newNPast;
    } else {
        int32_t nPrompt = -llama_tokenize(
            vocab,
            formattedPrompt.c_str(),
            static_cast<int32_t>(formattedPrompt.size()),
            nullptr,
            0,
            true,
            true
        );
        if (nPrompt <= 0) nPrompt = 1;

        std::vector<llama_token> promptTokens(static_cast<size_t>(nPrompt));
        int32_t actual = llama_tokenize(
            vocab,
            formattedPrompt.c_str(),
            static_cast<int32_t>(formattedPrompt.size()),
            promptTokens.data(),
            static_cast<int32_t>(promptTokens.size()),
            true,
            true
        );
        if (actual < 0) {
            handle->lastError = "Failed to tokenize text prompt.";
            return -2;
        }
        promptTokens.resize(static_cast<size_t>(actual));

        // Trim oldest tokens if prompt exceeds 75% of context window
        const int32_t maxPrompt = std::max(128, (handle->nCtx * 3) / 4);
        if (static_cast<int32_t>(promptTokens.size()) > maxPrompt) {
            const size_t drop = promptTokens.size() - static_cast<size_t>(maxPrompt);
            promptTokens.erase(promptTokens.begin(), promptTokens.begin() + static_cast<std::ptrdiff_t>(drop));
        }

        llama_batch batch = llama_batch_init(nBatch, 0, 1);
        for (size_t offset = 0; offset < promptTokens.size(); offset += static_cast<size_t>(nBatch)) {
            if (handle->cancelRequested.load()) {
                llama_batch_free(batch);
                return 0;
            }
            const size_t count = std::min(static_cast<size_t>(nBatch), promptTokens.size() - offset);
            batch.n_tokens = static_cast<int32_t>(count);
            for (size_t i = 0; i < count; ++i) {
                batch.token[i] = promptTokens[offset + i];
                batch.pos[i] = nPast + static_cast<llama_pos>(i);
                batch.n_seq_id[i] = 1;
                batch.seq_id[i][0] = 0;
                batch.logits[i] = (offset + i + 1 == promptTokens.size()) ? 1 : 0;
            }
            if (llama_decode(handle->ctx, batch) != 0) {
                llama_batch_free(batch);
                handle->lastError = "llama_decode failed during prompt prefill.";
                return -4;
            }
            nPast += static_cast<llama_pos>(count);
        }
        llama_batch_free(batch);
    }

    auto sparams = llama_sampler_chain_default_params();
    llama_sampler* sampler = llama_sampler_chain_init(sparams);
    const float clampedRepeat = std::clamp(repeatPenalty, 0.80f, 1.50f);
    const float clampedPresence = std::clamp(presencePenalty, 0.00f, 2.00f);
    const int clampedTopK = std::clamp(topK, 1, 128);
    llama_sampler_chain_add(sampler, createPenaltiesSamplerCompat(64, clampedRepeat, clampedPresence));
    llama_sampler_chain_add(sampler, llama_sampler_init_top_k(clampedTopK));
    llama_sampler_chain_add(sampler, llama_sampler_init_top_p(std::clamp(topP, 0.30f, 1.00f), 1));
    if (handle->minP > 0.0f) {
        llama_sampler_chain_add(sampler, llama_sampler_init_min_p(std::clamp(handle->minP, 0.0f, 1.0f), 1));
    }
    llama_sampler_chain_add(sampler, llama_sampler_init_temp(std::clamp(temperature, 0.01f, 1.50f)));
    const uint32_t distSeed = (handle->seed >= 0) ? static_cast<uint32_t>(handle->seed) : LLAMA_DEFAULT_SEED;
    llama_sampler_chain_add(sampler, llama_sampler_init_dist(distSeed));

    llama_batch nextBatch = llama_batch_init(1, 0, 1);
    std::string utf8Carry;
    int generated = 0;
    const int limit = std::max(32, std::min(maxTokens, std::max(64, handle->nCtx - static_cast<int>(nPast) - 4)));

    char pieceBuf[256];
    while (generated < limit) {
        if (handle->cancelRequested.load()) break;

        llama_token tok = llama_sampler_sample(sampler, handle->ctx, -1);
        llama_sampler_accept(sampler, tok);

        if (llama_vocab_is_eog(vocab, tok)) {
            break;
        }

        int nBytes = llama_token_to_piece(vocab, tok, pieceBuf, sizeof(pieceBuf), 0, false);
        if (nBytes < 0) {
            std::vector<char> bigBuf(static_cast<size_t>(-nBytes));
            int nBig = llama_token_to_piece(vocab, tok, bigBuf.data(), static_cast<int>(bigBuf.size()), 0, false);
            if (nBig > 0) {
                emitBufferedUtf8(env, callback, onTokenMethod, utf8Carry, std::string(bigBuf.data(), static_cast<size_t>(nBig)), false);
            }
        } else if (nBytes > 0) {
            emitBufferedUtf8(env, callback, onTokenMethod, utf8Carry, std::string(pieceBuf, static_cast<size_t>(nBytes)), false);
        }

        nextBatch.n_tokens = 1;
        nextBatch.token[0] = tok;
        nextBatch.pos[0] = nPast;
        nextBatch.n_seq_id[0] = 1;
        nextBatch.seq_id[0][0] = 0;
        nextBatch.logits[0] = 1;

        if (llama_decode(handle->ctx, nextBatch) != 0) {
            break;
        }
        ++nPast;
        ++generated;
    }

    emitBufferedUtf8(env, callback, onTokenMethod, utf8Carry, std::string(), true);

    llama_batch_free(nextBatch);
    llama_sampler_free(sampler);
    return generated;
}

#if defined(__clang__)
#pragma clang diagnostic pop
#endif

#else

struct LlmAsmHandle {
    int nCtx = 2048;
    int nThreads = 4;
    float minP = 0.0f;
    int seed = -1;
    std::string lastError = "llama.cpp + libmtmd sources were not bundled at native build time.";
    std::atomic<bool> cancelRequested{false};
    std::mutex sessionMutex;
};

#endif

static jlong loadModelInternal(
    JNIEnv* env,
    jstring jModelPath,
    jstring jMmprojPath,
    jint nCtx,
    jint nThreads,
    jint kvPrecision,
    bool flashAttn,
    int loadMode,
    int nBatch,
    int nUbatch,
    float minP,
    int seed
) {
    auto* handle = new (std::nothrow) LlmAsmHandle();
    if (!handle) return 0L;
    const std::string modelPath = jstringToUtf8(env, jModelPath);
    const std::string mmprojPath = jstringToUtf8(env, jMmprojPath);

    handle->nCtx = std::clamp(static_cast<int>(nCtx), 512, 8192);
    const int hw = static_cast<int>(sysconf(_SC_NPROCESSORS_ONLN));
    handle->nThreads = std::clamp(static_cast<int>(nThreads), 1, std::max(1, hw > 0 ? hw : 4));
    handle->minP = std::clamp(minP, 0.0f, 1.0f);
    handle->seed = seed;

#if defined(FERRITE_HAS_LLAMA_MTMD) && FERRITE_HAS_LLAMA_MTMD == 1
    handle->mmprojPath = mmprojPath;
    std::call_once(gLlamaBackendOnce, []() {
        llama_backend_init();
    });

    auto mparams = llama_model_default_params();
    configureModelParamsCompat(mparams, loadMode);

    handle->model = llama_model_load_from_file(modelPath.c_str(), mparams);
    if (handle->model == nullptr) {
        handle->lastError = "llama_model_load_from_file failed for " + modelPath;
        ASM_LOGE("%s", handle->lastError.c_str());
        return reinterpret_cast<jlong>(handle);
    }

    auto cparams = llama_context_default_params();
    cparams.n_ctx = static_cast<uint32_t>(handle->nCtx);
    cparams.n_threads = handle->nThreads;
    cparams.n_threads_batch = handle->nThreads;
    const int safeBatch = std::clamp(nBatch, 32, 2048);
    const int safeUbatch = std::clamp(nUbatch, 16, safeBatch);
    configureStudioContextParamsCompat(cparams, safeBatch, safeUbatch, flashAttn);
    configureKvCachePrecisionCompat(cparams, static_cast<int>(kvPrecision));

    handle->ctx = llama_init_from_model(handle->model, cparams);
    if (handle->ctx == nullptr) {
        handle->lastError = "llama_init_from_model failed (insufficient RAM or unsupported GGUF).";
        ASM_LOGE("%s", handle->lastError.c_str());
        return reinterpret_cast<jlong>(handle);
    }

    if (!mmprojPath.empty()) {
        auto vparams = mtmd_context_params_default();
        vparams.use_gpu = false;
        vparams.n_threads = handle->nThreads;
        vparams.print_timings = false;
        handle->mtmd = mtmd_init_from_file(mmprojPath.c_str(), handle->model, vparams);
        if (handle->mtmd == nullptr) {
            ASM_LOGE("mmproj failed to initialize (%s); continuing in text + OCR mode", mmprojPath.c_str());
        } else {
            ASM_LOGI("mmproj vision projector initialized: %s", mmprojPath.c_str());
        }
    }

    char descBuf[128] = {0};
    llama_model_desc(handle->model, descBuf, sizeof(descBuf));
    handle->modelDesc = descBuf;
    handle->lastError.clear();
#else
    (void)kvPrecision;
    (void)flashAttn;
    (void)loadMode;
    (void)nBatch;
    (void)nUbatch;
    ASM_LOGE("%s", handle->lastError.c_str());
#endif

    return reinterpret_cast<jlong>(handle);
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_example_floatingvolume_data_engine_LlmAsmEngineImpl_nativeLoadModelEx(
    JNIEnv* env,
    jobject /* thiz */,
    jstring jModelPath,
    jstring jMmprojPath,
    jint nCtx,
    jint nThreads,
    jint kvPrecision
) {
    return loadModelInternal(
        env, jModelPath, jMmprojPath, nCtx, nThreads, kvPrecision,
        /* flashAttn = */ false,
        /* loadMode = */ 0,
        /* nBatch = */ 512,
        /* nUbatch = */ 256,
        /* minP = */ 0.0f,
        /* seed = */ -1
    );
}

JNIEXPORT jlong JNICALL
Java_com_example_floatingvolume_data_engine_LlmAsmEngineImpl_nativeLoadModel(
    JNIEnv* env,
    jobject thiz,
    jstring jModelPath,
    jstring jMmprojPath,
    jint nCtx,
    jint nThreads
) {
    return Java_com_example_floatingvolume_data_engine_LlmAsmEngineImpl_nativeLoadModelEx(
        env, thiz, jModelPath, jMmprojPath, nCtx, nThreads, 0
    );
}

JNIEXPORT jlong JNICALL
Java_com_example_floatingvolume_data_engine_LlmAsmEngineImpl_nativeLoadModelStudioEx(
    JNIEnv* env,
    jobject /* thiz */,
    jstring jModelPath,
    jstring jMmprojPath,
    jint nCtx,
    jint nThreads,
    jint kvPrecision,
    jboolean flashAttn,
    jint loadMode,
    jint nBatch,
    jint nUbatch,
    jfloat minP,
    jint seed,
    jstring jChatTemplateOverride,
    jstring jLoraPath,
    jstring jDraftPath,
    jint corePinMode
) {
    // Wired: nBatch, nUbatch (SFINAE), flashAttn (SFINAE), loadMode (SFINAE), minP, seed.
    // Pending native support (marked read-only / labeled in ModelStudioSheet.kt):
    // jChatTemplateOverride, jLoraPath, jDraftPath, corePinMode.
    (void)jChatTemplateOverride;
    (void)jLoraPath;
    (void)jDraftPath;
    (void)corePinMode;

    const int safeBatch = std::clamp(static_cast<int>(nBatch), 32, 2048);
    const int safeUbatch = std::clamp(static_cast<int>(nUbatch), 16, safeBatch);
    const int safeLoadMode = std::clamp(static_cast<int>(loadMode), 0, 2);
    const float safeMinP = std::clamp(static_cast<float>(minP), 0.0f, 1.0f);
    jlong ptr = loadModelInternal(
        env, jModelPath, jMmprojPath, nCtx, nThreads, kvPrecision,
        flashAttn == JNI_TRUE, safeLoadMode, safeBatch, safeUbatch, safeMinP, static_cast<int>(seed)
    );
#if defined(FERRITE_HAS_LLAMA_MTMD) && FERRITE_HAS_LLAMA_MTMD == 1
    if (ptr != 0L) {
        auto* handle = reinterpret_cast<LlmAsmHandle*>(ptr);
        if (handle->lastError.empty()) {
            ASM_LOGI(
                "Studio knobs wired (batch=%d, ubatch=%d, fa=%d, load=%d, minP=%.3f, seed=%d); pending=(tmpl, lora, draft, pin=%d)",
                safeBatch, safeUbatch, flashAttn ? 1 : 0, safeLoadMode,
                static_cast<double>(safeMinP), static_cast<int>(seed), static_cast<int>(corePinMode)
            );
        }
    }
#endif
    return ptr;
}

JNIEXPORT jboolean JNICALL
Java_com_example_floatingvolume_data_engine_LlmAsmEngineImpl_nativeHasVision(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handlePtr
) {
#if defined(FERRITE_HAS_LLAMA_MTMD) && FERRITE_HAS_LLAMA_MTMD == 1
    if (handlePtr == 0L) return JNI_FALSE;
    auto* handle = reinterpret_cast<LlmAsmHandle*>(handlePtr);
    return (handle->mtmd != nullptr) ? JNI_TRUE : JNI_FALSE;
#else
    (void)handlePtr;
    return JNI_FALSE;
#endif
}

JNIEXPORT jstring JNICALL
Java_com_example_floatingvolume_data_engine_LlmAsmEngineImpl_nativeGetLastError(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handlePtr
) {
    if (handlePtr == 0L) return toSafeJString(env, "");
    auto* handle = reinterpret_cast<LlmAsmHandle*>(handlePtr);
    return toSafeJString(env, handle->lastError);
}

JNIEXPORT jstring JNICALL
Java_com_example_floatingvolume_data_engine_LlmAsmEngineImpl_nativeGetQuantLabel(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handlePtr
) {
#if defined(FERRITE_HAS_LLAMA_MTMD) && FERRITE_HAS_LLAMA_MTMD == 1
    if (handlePtr == 0L) return toSafeJString(env, "GGUF");
    auto* handle = reinterpret_cast<LlmAsmHandle*>(handlePtr);
    std::string label = handle->modelDesc.empty() ? "llama.cpp" : handle->modelDesc;
    if (handle->mtmd != nullptr) {
        label += " + Vision";
    }
    return toSafeJString(env, label);
#else
    (void)handlePtr;
    return toSafeJString(env, "Stub");
#endif
}

JNIEXPORT jstring JNICALL
Java_com_example_floatingvolume_data_engine_LlmAsmEngineImpl_nativeGetDiagnostics(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handlePtr
) {
    if (handlePtr == 0L) return toSafeJString(env, "No native handle.");
    auto* handle = reinterpret_cast<LlmAsmHandle*>(handlePtr);
    std::ostringstream oss;
#if defined(FERRITE_HAS_LLAMA_MTMD) && FERRITE_HAS_LLAMA_MTMD == 1
    oss << "Engine: llama.cpp + libmtmd (ARM64 NEON)"
        << "\nModel: " << (handle->modelDesc.empty() ? "Loaded" : handle->modelDesc)
        << "\nContext Window: " << handle->nCtx << " | Threads: " << handle->nThreads
        << "\nVision mmproj: " << (handle->mtmd ? ("Active (" + handle->mmprojPath + ")") : "Text + ML Kit OCR fallback");
#else
    oss << "Engine: Stub (clone llama.cpp before building)";
#endif
    return toSafeJString(env, oss.str());
}

JNIEXPORT jint JNICALL
Java_com_example_floatingvolume_data_engine_LlmAsmEngineImpl_nativeGenerate(
    JNIEnv* env,
    jobject thiz,
    jlong handlePtr,
    jstring jSystemPrompt,
    jstring jUserPrompt,
    jint maxTokens,
    jfloat temperature,
    jfloat topP,
    jobject callback
) {
    if (handlePtr == 0L || callback == nullptr) return -1;
    auto* handle = reinterpret_cast<LlmAsmHandle*>(handlePtr);
#if defined(FERRITE_HAS_LLAMA_MTMD) && FERRITE_HAS_LLAMA_MTMD == 1
    jclass cbClass = env->GetObjectClass(callback);
    jmethodID onTokenMethod = env->GetMethodID(cbClass, "onToken", "(Ljava/lang/String;)V");
    env->DeleteLocalRef(cbClass);
    if (onTokenMethod == nullptr) return -1;

    std::vector<std::pair<std::string, std::string>> turns;
    turns.emplace_back("user", jstringToUtf8(env, jUserPrompt));
    (void)thiz;
    return runInferenceLoop(
        env,
        handle,
        jstringToUtf8(env, jSystemPrompt),
        turns,
        nullptr,
        0,
        0,
        static_cast<int>(maxTokens > 0 ? maxTokens : 768),
        static_cast<float>(temperature),
        static_cast<float>(topP),
        40,
        0.0f,
        1.05f,
        callback,
        onTokenMethod
    );
#else
    (void)thiz; (void)jSystemPrompt; (void)jUserPrompt; (void)maxTokens; (void)temperature; (void)topP;
    return -1;
#endif
}

JNIEXPORT jint JNICALL
Java_com_example_floatingvolume_data_engine_LlmAsmEngineImpl_nativeGenerateMultimodalEx(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handlePtr,
    jstring jSystemPrompt,
    jobjectArray jRoles,
    jobjectArray jContents,
    jbyteArray jImageRgb,
    jint imageWidth,
    jint imageHeight,
    jint maxTokens,
    jfloat temperature,
    jfloat topP,
    jint topK,
    jfloat presencePenalty,
    jfloat repeatPenalty,
    jobject callback
) {
    if (handlePtr == 0L || callback == nullptr) return -1;
    auto* handle = reinterpret_cast<LlmAsmHandle*>(handlePtr);

#if defined(FERRITE_HAS_LLAMA_MTMD) && FERRITE_HAS_LLAMA_MTMD == 1
    jclass cbClass = env->GetObjectClass(callback);
    jmethodID onTokenMethod = env->GetMethodID(cbClass, "onToken", "(Ljava/lang/String;)V");
    env->DeleteLocalRef(cbClass);
    if (onTokenMethod == nullptr) return -1;

    const std::string sysPrompt = jstringToUtf8(env, jSystemPrompt);
    std::vector<std::pair<std::string, std::string>> turns;
    if (jRoles != nullptr && jContents != nullptr) {
        const jsize n = std::min(env->GetArrayLength(jRoles), env->GetArrayLength(jContents));
        turns.reserve(static_cast<size_t>(n));
        for (jsize i = 0; i < n; ++i) {
            auto* jRole = static_cast<jstring>(env->GetObjectArrayElement(jRoles, i));
            auto* jContent = static_cast<jstring>(env->GetObjectArrayElement(jContents, i));
            std::string role = jRole ? jstringToUtf8(env, jRole) : std::string("user");
            std::string content = jContent ? jstringToUtf8(env, jContent) : std::string();
            if (jRole) env->DeleteLocalRef(jRole);
            if (jContent) env->DeleteLocalRef(jContent);
            if (!content.empty()) {
                turns.emplace_back(std::move(role), std::move(content));
            }
        }
    }

    std::vector<uint8_t> rgbBuf;
    if (jImageRgb != nullptr && imageWidth > 0 && imageHeight > 0) {
        const jsize len = env->GetArrayLength(jImageRgb);
        const int64_t expected64 = static_cast<int64_t>(imageWidth) * static_cast<int64_t>(imageHeight) * 3LL;
        constexpr int64_t kMaxRgbBytes = 64LL * 1024LL * 1024LL;
        if (expected64 > 0 && expected64 <= kMaxRgbBytes && static_cast<int64_t>(len) >= expected64) {
            rgbBuf.resize(static_cast<size_t>(expected64));
            env->GetByteArrayRegion(jImageRgb, 0, static_cast<jsize>(expected64), reinterpret_cast<jbyte*>(rgbBuf.data()));
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                rgbBuf.clear();
            }
        }
    }

    return runInferenceLoop(
        env,
        handle,
        sysPrompt,
        turns,
        rgbBuf.empty() ? nullptr : rgbBuf.data(),
        static_cast<int>(imageWidth),
        static_cast<int>(imageHeight),
        static_cast<int>(maxTokens > 0 ? maxTokens : 768),
        static_cast<float>(temperature),
        static_cast<float>(topP),
        static_cast<int>(topK > 0 ? topK : 40),
        static_cast<float>(presencePenalty),
        static_cast<float>(repeatPenalty > 0.0f ? repeatPenalty : 1.0f),
        callback,
        onTokenMethod
    );
#else
    (void)jSystemPrompt; (void)jRoles; (void)jContents; (void)jImageRgb;
    (void)imageWidth; (void)imageHeight; (void)maxTokens; (void)temperature; (void)topP;
    (void)topK; (void)presencePenalty; (void)repeatPenalty;
    return -1;
#endif
}

JNIEXPORT jint JNICALL
Java_com_example_floatingvolume_data_engine_LlmAsmEngineImpl_nativeGenerateMultimodal(
    JNIEnv* env,
    jobject thiz,
    jlong handlePtr,
    jstring jSystemPrompt,
    jobjectArray jRoles,
    jobjectArray jContents,
    jbyteArray jImageRgb,
    jint imageWidth,
    jint imageHeight,
    jint maxTokens,
    jfloat temperature,
    jfloat topP,
    jobject callback
) {
    return Java_com_example_floatingvolume_data_engine_LlmAsmEngineImpl_nativeGenerateMultimodalEx(
        env, thiz, handlePtr, jSystemPrompt, jRoles, jContents,
        jImageRgb, imageWidth, imageHeight, maxTokens, temperature, topP,
        40, 0.0f, 1.05f, callback
    );
}

JNIEXPORT jint JNICALL
Java_com_example_floatingvolume_data_engine_LlmAsmEngineImpl_nativeGenerateChat(
    JNIEnv* env,
    jobject thiz,
    jlong handlePtr,
    jstring jSystemPrompt,
    jobjectArray jRoles,
    jobjectArray jContents,
    jint maxTokens,
    jfloat temperature,
    jfloat topP,
    jobject callback
) {
    return Java_com_example_floatingvolume_data_engine_LlmAsmEngineImpl_nativeGenerateMultimodalEx(
        env, thiz, handlePtr, jSystemPrompt, jRoles, jContents,
        nullptr, 0, 0, maxTokens, temperature, topP, 40, 0.0f, 1.05f, callback
    );
}

JNIEXPORT void JNICALL
Java_com_example_floatingvolume_data_engine_LlmAsmEngineImpl_nativeCancel(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handlePtr
) {
    if (handlePtr == 0L) return;
    reinterpret_cast<LlmAsmHandle*>(handlePtr)->cancelRequested.store(true);
}

JNIEXPORT void JNICALL
Java_com_example_floatingvolume_data_engine_LlmAsmEngineImpl_nativeFreeModel(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handlePtr
) {
    if (handlePtr == 0L) return;
    auto* handle = reinterpret_cast<LlmAsmHandle*>(handlePtr);
    handle->cancelRequested.store(true);
    {
        std::lock_guard<std::mutex> lock(handle->sessionMutex);
    }
    delete handle;
}

} // extern "C"
