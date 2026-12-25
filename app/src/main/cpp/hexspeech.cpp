#include <android/asset_manager_jni.h>
#include <jni.h>
#ifndef NDEBUG
#include <android/log.h>
#endif
#include <whisper.h>

#include <algorithm>
#include <atomic>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <memory>
#include <mutex>
#include <new>
#include <string>
#include <sys/stat.h>
#include <vector>
#ifdef __linux__
#include <dirent.h>
#include <sched.h>
#include <unistd.h>
#endif

namespace {
std::mutex g_model_mutex;
whisper_context *g_context = nullptr;
std::string g_context_key;
std::atomic<int64_t> g_cancelled_gen{0};
std::once_flag g_log_once;

void ensure_log_quiet() {
#ifdef NDEBUG
    // whisper.cpp also installs this callback for ggml. Set it before either engine starts.
    std::call_once(g_log_once, [] {
        whisper_log_set([](ggml_log_level, const char *, void *) {}, nullptr);
    });
#endif
}

struct UtfCharsGuard {
    JNIEnv *env;
    jstring str;
    const char *chars;
    ~UtfCharsGuard() {
        if (chars) env->ReleaseStringUTFChars(str, chars);
    }
};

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

#ifdef __linux__
void apply_performance_core_affinity() {
    struct CpuFrequency {
        int cpu;
        long long frequency;
    };
    DIR *dir = opendir("/sys/devices/system/cpu");
    if (!dir) return;
    std::vector<CpuFrequency> cpus;
    while (dirent *entry = readdir(dir)) {
        const char *name = entry->d_name;
        if (strncmp(name, "cpu", 3) != 0 || name[3] < '0' || name[3] > '9') continue;
        const int cpu = atoi(name + 3);
        if (cpu < 0 || cpu >= CPU_SETSIZE) continue;
        const std::string path = std::string("/sys/devices/system/cpu/") + name + "/cpufreq/cpuinfo_max_freq";
        FILE *file = fopen(path.c_str(), "r");
        if (!file) continue;
        long long frequency = -1;
        if (fscanf(file, "%lld", &frequency) != 1) frequency = -1;
        fclose(file);
        if (frequency > 0) cpus.push_back({cpu, frequency});
    }
    closedir(dir);
    if (cpus.empty()) return;

    const auto minmax = std::minmax_element(cpus.begin(), cpus.end(),
        [](const CpuFrequency &a, const CpuFrequency &b) { return a.frequency < b.frequency; });
    const long long slowest = minmax.first->frequency;
    cpu_set_t set;
    CPU_ZERO(&set);
    int selected = 0;
    for (const CpuFrequency &cpu : cpus) {
        if (cpu.frequency > slowest) {
            CPU_SET(cpu.cpu, &set);
            selected++;
        }
    }
    if (selected == 0) {
        for (const CpuFrequency &cpu : cpus) CPU_SET(cpu.cpu, &set);
    }
    (void)sched_setaffinity(0, sizeof(set), &set);
}
#else
void apply_performance_core_affinity() {}
#endif

#ifdef __linux__
struct AffinityRestoreGuard {
    cpu_set_t previous{};
    bool saved = false;

    AffinityRestoreGuard() {
        CPU_ZERO(&previous);
        saved = (sched_getaffinity(0, sizeof(previous), &previous) == 0);
    }

    ~AffinityRestoreGuard() {
        if (saved) {
            (void)sched_setaffinity(0, sizeof(previous), &previous);
        }
    }

    AffinityRestoreGuard(const AffinityRestoreGuard &) = delete;
    AffinityRestoreGuard &operator=(const AffinityRestoreGuard &) = delete;
};
#else
struct AffinityRestoreGuard {};
#endif

std::string file_key(const char *path) {
    struct stat info {};
    if (::stat(path, &info) != 0) return {};
    return std::string("file:") + path + ":" + std::to_string(static_cast<long long>(info.st_size)) +
           ":" + std::to_string(static_cast<long long>(info.st_mtime));
}

whisper_context *context_for(JNIEnv *env, jobject assets, jstring file, int64_t generation) {
    auto options = whisper_context_default_params();
    options.use_gpu = false;
    options.flash_attn = true;
    if (file) {
        const char *chars = env->GetStringUTFChars(file, nullptr);
        if (!chars) return nullptr;
        std::string path;
        {
            UtfCharsGuard chars_guard{env, file, chars};
            path.assign(chars);
        }
        const std::string key = file_key(path.c_str());
        if (key.empty()) return nullptr;
        if (g_context && g_context_key == key) return g_context;
        release_locked();
        if (generation_is_cancelled(generation)) return nullptr;
        whisper_context *loaded = whisper_init_from_file_with_params(path.c_str(), options);
        if (!loaded) return nullptr;
        if (generation_is_cancelled(generation)) {
            whisper_free(loaded);
            return nullptr;
        }
        g_context = loaded;
        g_context_key = key;
        return g_context;
    }

    const std::string key = "asset:whisper-tiny.bin";
    if (g_context && g_context_key == key) return g_context;
    release_locked();
    if (generation_is_cancelled(generation)) return nullptr;
    auto manager = AAssetManager_fromJava(env, assets);
    if (!manager) return nullptr;
    std::unique_ptr<AAsset, decltype(&AAsset_close)> model(
        AAssetManager_open(manager, "whisper-tiny.bin", AASSET_MODE_BUFFER), AAsset_close);
    if (!model) return nullptr;
    auto data = const_cast<void *>(AAsset_getBuffer(model.get()));
    if (!data) return nullptr;
    whisper_context *loaded = whisper_init_from_buffer_with_params(data, AAsset_getLength(model.get()), options);
    if (!loaded) return nullptr;
    if (generation_is_cancelled(generation)) {
        whisper_free(loaded);
        return nullptr;
    }
    g_context = loaded;
    g_context_key = key;
    return g_context;
}
}

extern "C" JNIEXPORT jboolean JNICALL
Java_ly_anoma_hex_speech_Whisper_prewarm(JNIEnv *env, jobject, jobject assets, jstring file, jlong generation) {
    try {
        ensure_log_quiet();
        const int64_t ticket_generation = static_cast<int64_t>(generation);
        if (generation_is_cancelled(ticket_generation)) return JNI_FALSE;
        std::lock_guard<std::mutex> lock(g_model_mutex);
        if (generation_is_cancelled(ticket_generation)) return JNI_FALSE;
        const bool loaded = context_for(env, assets, file, ticket_generation) != nullptr;
        return loaded && !generation_is_cancelled(ticket_generation) ? JNI_TRUE : JNI_FALSE;
    } catch (const std::bad_alloc &) {
        std::lock_guard<std::mutex> lock(g_model_mutex);
        release_locked();
        return JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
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
                                         jshortArray samples, jint offset, jint count, jint min_samples,
                                         jint threads, jstring language, jboolean translate, jstring prompt,
                                         jlong generation) {
    try {
        if (!samples) return nullptr;
        const jsize available = env->GetArrayLength(samples);
        if (count < 1 || offset < 0 || count > available - offset || min_samples < 0) return nullptr;
        const int input_count = std::max(count, min_samples);
        int64_t ticket_generation = static_cast<int64_t>(generation);
        if (generation_is_cancelled(ticket_generation)) return nullptr;
        ensure_log_quiet();

        struct ScratchShrinkGuard {
            std::vector<float> &buf;
            ~ScratchShrinkGuard() {
                constexpr size_t kMaxRetainedSamples = 16000 * 15;
                if (buf.capacity() > kMaxRetainedSamples) {
                    std::vector<float>().swap(buf);
                }
            }
        };
        thread_local std::vector<float> g_pcm_scratch;
        ScratchShrinkGuard scratch_guard{g_pcm_scratch};
        if (static_cast<int>(g_pcm_scratch.size()) < input_count) {
            g_pcm_scratch.resize(input_count);
        }
        float *pcm_data = g_pcm_scratch.data();
        if (input_count > count) {
            std::fill(pcm_data + count, pcm_data + input_count, 0.0f);
        }
        jshort page[2048];
        for (int i = 0; i < count; i += 2048) {
            const int n = std::min(2048, count - i);
            env->GetShortArrayRegion(samples, offset + i, n, page);
            if (env->ExceptionCheck()) return nullptr;
            for (int j = 0; j < n; ++j) pcm_data[i + j] = page[j] * (1.0f / 32768.0f);
        }
        if (generation_is_cancelled(ticket_generation)) return nullptr;

        std::lock_guard<std::mutex> lock(g_model_mutex);
        if (generation_is_cancelled(ticket_generation)) return nullptr;
        whisper_context *ctx = context_for(env, assets, file, ticket_generation);
        if (!ctx || generation_is_cancelled(ticket_generation)) return nullptr;

        AffinityRestoreGuard affinity_guard;
        apply_performance_core_affinity();
        auto params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
        params.n_threads = std::clamp<int>(threads, 1, 4);
        std::string lang;
        if (language) {
            const char *code = env->GetStringUTFChars(language, nullptr);
            if (!code) return nullptr;
            UtfCharsGuard code_guard{env, language, code};
            lang.assign(code);
        }
        const bool auto_language = lang.empty() || lang == "auto";
        params.language = auto_language ? nullptr : lang.c_str();
        params.detect_language = false;
        params.translate = translate;
        // Custom vocabulary as Whisper's initial prompt biases its spelling of those names.
        std::string hint;
        if (prompt) {
            const char *chars = env->GetStringUTFChars(prompt, nullptr);
            if (!chars) return nullptr;
            UtfCharsGuard chars_guard{env, prompt, chars};
            hint.assign(chars);
        }
        if (!hint.empty()) params.initial_prompt = hint.c_str();
        const int needed_frames = (input_count + 319) / 320 + 64;
        int audio_ctx = ((needed_frames + 63) / 64) * 64;
        if (audio_ctx < 256) audio_ctx = 256;
        if (audio_ctx >= 1500) params.audio_ctx = 0;
        else params.audio_ctx = audio_ctx;
        params.temperature = 0.0f;
        params.temperature_inc = 0.0f;
        params.greedy.best_of = 1;
        params.abort_callback = abort_generation;
        params.abort_callback_user_data = &ticket_generation;
        params.no_context = (input_count <= 30 * 16000);
        params.no_timestamps = true;
        params.print_progress = params.print_realtime = params.print_timestamps = params.print_special = false;
        params.suppress_nst = true;
        if (whisper_full(ctx, params, pcm_data, input_count) != 0) return nullptr;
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
    } catch (const std::bad_alloc &) {
        std::lock_guard<std::mutex> lock(g_model_mutex);
        release_locked();
        return nullptr;
    } catch (...) {
        return nullptr;
    }
}
