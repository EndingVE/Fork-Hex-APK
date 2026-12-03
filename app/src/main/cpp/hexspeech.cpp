#include <android/asset_manager_jni.h>
#include <jni.h>
#ifndef NDEBUG
#include <android/log.h>
#endif
#include <whisper.h>

#include <algorithm>
#include <atomic>
#include <cstdint>
#include <memory>
#include <mutex>
#include <string>
#include <sys/stat.h>
#include <vector>

namespace {
std::mutex g_model_mutex;
whisper_context *g_context = nullptr;
std::string g_context_key;
std::atomic<int64_t> g_cancelled_gen{0};

void cancel_generation(int64_t generation) {
    int64_t current = g_cancelled_gen.load(std::memory_order_relaxed);
    while (current < generation &&
           !g_cancelled_gen.compare_exchange_weak(current, generation, std::memory_order_relaxed,
                                                  std::memory_order_relaxed)) {
    }
}

bool generation_is_cancelled(int64_t generation) {
    return g_cancelled_gen.load(std::memory_order_relaxed) >= generation;
}

bool abort_generation(void *user_data) {
    return generation_is_cancelled(*static_cast<int64_t *>(user_data));
}

void release_locked() {
    if (g_context) whisper_free(g_context);
    g_context = nullptr;
    g_context_key.clear();
}

std::string file_key(const char *path) {
    struct stat info {};
    if (::stat(path, &info) != 0) return {};
    return std::string("file:") + path + ":" + std::to_string(static_cast<long long>(info.st_size)) +
           ":" + std::to_string(static_cast<long long>(info.st_mtime));
}

whisper_context *context_for(JNIEnv *env, jobject assets, jstring file) {
    auto options = whisper_context_default_params();
    options.use_gpu = false;
    if (file) {
        const char *chars = env->GetStringUTFChars(file, nullptr);
        if (!chars) return nullptr;
        const std::string path(chars);
        env->ReleaseStringUTFChars(file, chars);
        const std::string key = file_key(path.c_str());
        if (key.empty()) return nullptr;
        if (g_context && g_context_key == key) return g_context;
        release_locked();
        whisper_context *loaded = whisper_init_from_file_with_params(path.c_str(), options);
        if (!loaded) return nullptr;
        g_context = loaded;
        g_context_key = key;
        return g_context;
    }

    const std::string key = "asset:whisper-tiny.bin";
    if (g_context && g_context_key == key) return g_context;
    release_locked();
    auto manager = AAssetManager_fromJava(env, assets);
    if (!manager) return nullptr;
    std::unique_ptr<AAsset, decltype(&AAsset_close)> model(
        AAssetManager_open(manager, "whisper-tiny.bin", AASSET_MODE_BUFFER), AAsset_close);
    if (!model) return nullptr;
    auto data = const_cast<void *>(AAsset_getBuffer(model.get()));
    if (!data) return nullptr;
    whisper_context *loaded = whisper_init_from_buffer_with_params(data, AAsset_getLength(model.get()), options);
    if (!loaded) return nullptr;
    g_context = loaded;
    g_context_key = key;
    return g_context;
}
}

extern "C" JNIEXPORT jboolean JNICALL
Java_ly_anoma_hex_speech_Whisper_prewarm(JNIEnv *env, jobject, jobject assets, jstring file) {
#ifdef NDEBUG
    static const bool quiet = [] {
        whisper_log_set([](ggml_log_level, const char *, void *) {}, nullptr);
        return true;
    }();
    (void)quiet;
#endif
    std::lock_guard<std::mutex> lock(g_model_mutex);
    return context_for(env, assets, file) != nullptr;
}

extern "C" JNIEXPORT void JNICALL
Java_ly_anoma_hex_speech_Whisper_cancel(JNIEnv *, jobject, jlong generation) {
    cancel_generation(static_cast<int64_t>(generation));
}

extern "C" JNIEXPORT void JNICALL
Java_ly_anoma_hex_speech_Whisper_release(JNIEnv *, jobject) {
    std::lock_guard<std::mutex> lock(g_model_mutex);
    release_locked();
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_ly_anoma_hex_speech_Whisper_decode(JNIEnv *env, jobject, jobject assets, jstring file,
                                         jshortArray samples, jint count, jint threads, jstring language,
                                         jboolean translate, jstring prompt, jlong generation) {
    if (count < 1 || count > env->GetArrayLength(samples)) return nullptr;
    int64_t ticket_generation = static_cast<int64_t>(generation);
    if (generation_is_cancelled(ticket_generation)) return nullptr;
#ifdef NDEBUG
    // whisper.cpp also installs this callback for ggml. Set it before either engine starts.
    static const bool quiet = [] {
        whisper_log_set([](ggml_log_level, const char *, void *) {}, nullptr);
        return true;
    }();
    (void)quiet;
#endif

    std::vector<float> pcm(count);
    jshort page[2048];
    for (int i = 0; i < count; i += 2048) {
        const int n = std::min(2048, count - i);
        env->GetShortArrayRegion(samples, i, n, page);
        if (env->ExceptionCheck()) return nullptr;
        for (int j = 0; j < n; ++j) pcm[i + j] = page[j] / 32768.0f;
    }
    if (generation_is_cancelled(ticket_generation)) return nullptr;

    std::lock_guard<std::mutex> lock(g_model_mutex);
    if (generation_is_cancelled(ticket_generation)) return nullptr;
    whisper_context *ctx = context_for(env, assets, file);
    if (!ctx || generation_is_cancelled(ticket_generation)) return nullptr;

    auto params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    params.n_threads = std::clamp<int>(threads, 1, 4);
    const char *code = env->GetStringUTFChars(language, nullptr);
    if (!code) return nullptr;
    std::string lang(code);
    env->ReleaseStringUTFChars(language, code);
    params.language = lang.c_str();
    params.translate = translate;
    // Custom vocabulary as Whisper's initial prompt biases its spelling of those names.
    std::string hint;
    if (prompt) {
        const char *chars = env->GetStringUTFChars(prompt, nullptr);
        if (!chars) return nullptr;
        hint = chars;
        env->ReleaseStringUTFChars(prompt, chars);
    }
    if (!hint.empty()) params.initial_prompt = hint.c_str();
    const int needed_frames = (count + 319) / 320 + 64;
    int audio_ctx = ((needed_frames + 63) / 64) * 64;
    if (audio_ctx < 256) audio_ctx = 256;
    if (audio_ctx >= 1500) params.audio_ctx = 0;
    else params.audio_ctx = audio_ctx;
    params.temperature = 0.0f;
    params.temperature_inc = 0.0f;
    params.greedy.best_of = 1;
    params.abort_callback = abort_generation;
    params.abort_callback_user_data = &ticket_generation;
    params.no_context = true;
    params.no_timestamps = true;
    params.print_progress = params.print_realtime = params.print_timestamps = params.print_special = false;
    params.suppress_nst = true;
    if (whisper_full(ctx, params, pcm.data(), count) != 0) return nullptr;
#ifndef NDEBUG
    // Diagnostics identify the engine and task only; no audio or recognized text is logged.
    __android_log_print(ANDROID_LOG_DEBUG, "HexSpeech", "%s %s complete",
                        file ? "small" : "tiny", translate ? "translate" : "transcribe");
#endif
    std::string text;
    for (int i = 0; i < whisper_full_n_segments(ctx); ++i)
        text += whisper_full_get_segment_text(ctx, i);
    // JNI's modified UTF-8 is not standard UTF-8 (notably for supplementary code points).
    auto result = env->NewByteArray(static_cast<jsize>(text.size()));
    if (result) env->SetByteArrayRegion(result, 0, static_cast<jsize>(text.size()),
                                        reinterpret_cast<const jbyte *>(text.data()));
    return result;
}
