#include <jni.h>
#include <atomic>
#include <cstdint>
#include <mutex>
#include <new>
#include <string>
#include <vector>
#include "whisper.h"

namespace {

struct WhisperSlotHandle {
    whisper_context* ctx = nullptr;
    std::mutex mutex;
    std::atomic<bool> abortFlag{false};
};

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
    return reinterpret_cast<jlong>(handle);
}

JNIEXPORT void JNICALL
Java_com_example_floatingvolume_WhisperCppJni_nativeRequestAbort(JNIEnv* /*env*/, jobject /*thiz*/, jlong ptr) {
    if (ptr == 0L) return;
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
    if (ptr == 0L || !jPcm16) return env->NewStringUTF("");
    auto* handle = reinterpret_cast<WhisperSlotHandle*>(ptr);
    std::lock_guard<std::mutex> lock(handle->mutex);
    if (!handle->ctx) return env->NewStringUTF("");

    handle->abortFlag.store(false, std::memory_order_relaxed);

    const jsize nSamples = env->GetArrayLength(jPcm16);
    if (nSamples <= 0) return env->NewStringUTF("");

    std::vector<float> pcmf32(static_cast<size_t>(nSamples));
    jshort* samples = env->GetShortArrayElements(jPcm16, nullptr);
    if (!samples) return env->NewStringUTF("");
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
        return env->NewStringUTF("");
    }

    const int nSegments = whisper_full_n_segments(handle->ctx);
    std::string transcript;
    for (int i = 0; i < nSegments; ++i) {
        const char* text = whisper_full_get_segment_text(handle->ctx, i);
        if (text) transcript += text;
    }
    return env->NewStringUTF(transcript.c_str());
}

JNIEXPORT void JNICALL
Java_com_example_floatingvolume_WhisperCppJni_nativeFreeModel(JNIEnv* /*env*/, jobject /*thiz*/, jlong ptr) {
    if (ptr == 0L) return;
    auto* handle = reinterpret_cast<WhisperSlotHandle*>(ptr);
    handle->abortFlag.store(true, std::memory_order_relaxed);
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
