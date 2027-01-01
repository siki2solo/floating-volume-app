#include <jni.h>
#include <algorithm>
#include <atomic>
#include <cstdint>
#include <exception>
#include <mutex>
#include <new>
#include <string>
#include <unordered_set>
#include <vector>
#include "whisper.h"

namespace {

constexpr jsize MAX_WHISPER_SAMPLES = 960000; // 60s @ 16 kHz hard safety cap

struct WhisperSlotHandle {
    whisper_context* ctx = nullptr;
    std::mutex mutex;
    std::atomic<bool> abortFlag{false};
};

std::mutex gWhisperRegistryMutex;
std::unordered_set<jlong> gActiveWhisperHandles;

bool abortCallback(void* user_data) {
    if (!user_data) return false;
    auto* flag = static_cast<std::atomic<bool>*>(user_data);
    return flag->load(std::memory_order_relaxed);
}

std::string jstringToUtf8(JNIEnv* env, jstring jstr) {
    if (!jstr) return "";
    const char* chars = env->GetStringUTFChars(jstr, nullptr);
    if (!chars) return "";
    std::string out(chars);
    env->ReleaseStringUTFChars(jstr, chars);
    return out;
}

jstring toSafeJString(JNIEnv* env, const std::string& text) {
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

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_example_floatingvolume_WhisperCppJni_nativeInitModel(JNIEnv* env, jobject /*thiz*/, jstring jModelPath) {
    const std::string path = jstringToUtf8(env, jModelPath);
    if (path.empty()) return 0L;

    whisper_context_params cparams = whisper_context_default_params();
    cparams.use_gpu = false;

    whisper_context* ctx = whisper_init_from_file_with_params(path.c_str(), cparams);
    if (!ctx) return 0L;

    auto* handle = new (std::nothrow) WhisperSlotHandle();
    if (!handle) {
        whisper_free(ctx);
        return 0L;
    }
    handle->ctx = ctx;
    const jlong ptr = reinterpret_cast<jlong>(handle);
    {
        std::lock_guard<std::mutex> regLock(gWhisperRegistryMutex);
        gActiveWhisperHandles.insert(ptr);
    }
    return ptr;
}

JNIEXPORT void JNICALL
Java_com_example_floatingvolume_WhisperCppJni_nativeRequestAbort(JNIEnv* /*env*/, jobject /*thiz*/, jlong ptr) {
    if (ptr == 0L) return;
    std::lock_guard<std::mutex> regLock(gWhisperRegistryMutex);
    if (gActiveWhisperHandles.find(ptr) == gActiveWhisperHandles.end()) return;
    auto* handle = reinterpret_cast<WhisperSlotHandle*>(ptr);
    handle->abortFlag.store(true, std::memory_order_relaxed);
}

JNIEXPORT jstring JNICALL
Java_com_example_floatingvolume_WhisperCppJni_nativeTranscribePcm16(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong ptr,
    jshortArray jPcm16,
    jstring jLangCode,
    jint nThreads
) {
    if (ptr == 0L || !jPcm16) return toSafeJString(env, "");
    try {
        auto* handle = reinterpret_cast<WhisperSlotHandle*>(ptr);
        std::lock_guard<std::mutex> lock(handle->mutex);
        if (!handle->ctx) return toSafeJString(env, "");

        handle->abortFlag.store(false, std::memory_order_relaxed);

        const jsize rawSamples = env->GetArrayLength(jPcm16);
        if (rawSamples <= 0) return toSafeJString(env, "");
        const jsize nSamples = std::min(rawSamples, MAX_WHISPER_SAMPLES);

        std::vector<float> pcmf32(static_cast<size_t>(nSamples));
        jshort* samples = env->GetShortArrayElements(jPcm16, nullptr);
        if (!samples) return toSafeJString(env, "");
        for (jsize i = 0; i < nSamples; ++i) {
            pcmf32[static_cast<size_t>(i)] = static_cast<float>(samples[i]) / 32768.0f;
        }
        env->ReleaseShortArrayElements(jPcm16, samples, JNI_ABORT);

        const std::string lang = jstringToUtf8(env, jLangCode);

        whisper_full_params params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
        params.n_threads = (nThreads >= 1 && nThreads <= 8) ? nThreads : 2;
        params.print_progress = false;
        params.print_realtime = false;
        params.print_special = false;
        params.print_timestamps = false;
        params.single_segment = false;
        params.no_timestamps = true;
        params.translate = false;
        params.detect_language = lang.empty() || lang == "auto";
        params.language = params.detect_language ? "auto" : lang.c_str();
        params.abort_callback = abortCallback;
        params.abort_callback_user_data = &handle->abortFlag;

        const int rc = whisper_full(handle->ctx, params, pcmf32.data(), static_cast<int>(pcmf32.size()));
        if (rc != 0 || handle->abortFlag.load(std::memory_order_relaxed)) {
            return toSafeJString(env, "");
        }

        const int nSegments = whisper_full_n_segments(handle->ctx);
        std::string transcript;
        for (int i = 0; i < nSegments; ++i) {
            const char* text = whisper_full_get_segment_text(handle->ctx, i);
            if (text) transcript += text;
        }
        return toSafeJString(env, transcript);
    } catch (const std::exception&) {
        return toSafeJString(env, "");
    } catch (...) {
        return toSafeJString(env, "");
    }
}

JNIEXPORT void JNICALL
Java_com_example_floatingvolume_WhisperCppJni_nativeFreeModel(JNIEnv* /*env*/, jobject /*thiz*/, jlong ptr) {
    if (ptr == 0L) return;
    WhisperSlotHandle* handle = nullptr;
    {
        std::lock_guard<std::mutex> regLock(gWhisperRegistryMutex);
        auto it = gActiveWhisperHandles.find(ptr);
        if (it == gActiveWhisperHandles.end()) return;
        gActiveWhisperHandles.erase(it);
        handle = reinterpret_cast<WhisperSlotHandle*>(ptr);
        handle->abortFlag.store(true, std::memory_order_relaxed);
    }
    {
        std::lock_guard<std::mutex> lock(handle->mutex);
        if (handle->ctx) {
            whisper_free(handle->ctx);
            handle->ctx = nullptr;
        }
    }
    delete handle;
}

} // extern "C"
