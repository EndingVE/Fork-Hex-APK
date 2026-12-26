#include <jni.h>
#ifndef NDEBUG
#include <android/log.h>
#endif
#include <transcribe.h>

#include <algorithm>
#include <atomic>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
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
transcribe_session *g_session = nullptr;
std::string g_session_key;
std::atomic<int64_t> g_cancelled_gen{0};
std::once_flag g_backends_once;

void ensure_backends_init() {
    std::call_once(g_backends_once, [] {
#ifdef NDEBUG
        transcribe_log_set(nullptr, nullptr);
#endif
        transcribe_backend_init_params bp;
        transcribe_backend_init_params_init(&bp);
        bp.allowed_backends = TRANSCRIBE_BACKEND_MASK_CPU;
        (void)transcribe_init_backends_ex(&bp);
    });
}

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

struct UtfCharsGuard {
    JNIEnv *env;
    jstring str;
    const char *chars;
    ~UtfCharsGuard() {
        if (chars) env->ReleaseStringUTFChars(str, chars);
    }
};

struct AbortGuard {
    transcribe_session *session;
    ~AbortGuard() {
        if (session) transcribe_set_abort_callback(session, nullptr, nullptr);
    }
};

void release_locked() {
    if (g_session) transcribe_session_free(g_session);
    g_session = nullptr;
    g_session_key.clear();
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

std::string file_key(const char *path, int threads) {
    struct stat info {};
    if (::stat(path, &info) != 0) return {};
    return std::string("file:") + path + ":" + std::to_string(static_cast<long long>(info.st_size)) +
           ":" + std::to_string(static_cast<long long>(info.st_mtime)) + ":" + std::to_string(threads);
}

transcribe_session *session_for(JNIEnv *env, jstring file, int threads, int64_t generation) {
    if (!file) return nullptr;
    ensure_backends_init();
    const char *chars = env->GetStringUTFChars(file, nullptr);
    if (!chars) return nullptr;
    std::string path;
    {
        UtfCharsGuard chars_guard{env, file, chars};
        path.assign(chars);
    }
    const int clamped_threads = std::clamp<int>(threads, 1, 4);
    const std::string key = file_key(path.c_str(), clamped_threads);
    if (key.empty()) return nullptr;
    if (g_session && g_session_key == key) return g_session;

    release_locked();
    if (generation_is_cancelled(generation)) return nullptr;

    transcribe_model_load_params load_params;
    transcribe_model_load_params_init(&load_params);
    load_params.backend = TRANSCRIBE_BACKEND_CPU;
    load_params.no_mmap = false;

    transcribe_session_params session_params;
    transcribe_session_params_init(&session_params);
    session_params.n_threads = clamped_threads;
    session_params.kv_type = TRANSCRIBE_KV_TYPE_AUTO;

    transcribe_session *loaded = nullptr;
    const transcribe_status st = transcribe_open(path.c_str(), &load_params, &session_params, &loaded);
    if (st != TRANSCRIBE_OK || !loaded) {
        if (loaded) transcribe_session_free(loaded);
        return nullptr;
    }
    if (generation_is_cancelled(generation)) {
        transcribe_session_free(loaded);
        return nullptr;
    }
    g_session = loaded;
    g_session_key = key;
    return g_session;
}
}  // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_ly_anoma_hex_speech_CohereNative_prewarm(JNIEnv *env, jobject, jstring file, jint threads, jlong generation) {
    try {
        const int64_t ticket_generation = static_cast<int64_t>(generation);
        if (generation_is_cancelled(ticket_generation)) return JNI_FALSE;
        std::lock_guard<std::mutex> lock(g_model_mutex);
        if (generation_is_cancelled(ticket_generation)) return JNI_FALSE;
        const bool loaded = session_for(env, file, static_cast<int>(threads), ticket_generation) != nullptr;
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
Java_ly_anoma_hex_speech_CohereNative_cancel(JNIEnv *, jobject, jlong generation) {
    cancel_generation(static_cast<int64_t>(generation));
}

extern "C" JNIEXPORT void JNICALL
Java_ly_anoma_hex_speech_CohereNative_release(JNIEnv *, jobject) {
    std::lock_guard<std::mutex> lock(g_model_mutex);
    release_locked();
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_ly_anoma_hex_speech_CohereNative_decode(JNIEnv *env, jobject, jstring file, jshortArray samples,
                                              jint offset, jint count, jint min_samples, jint threads,
                                              jstring language, jlong generation) {
    try {
        if (!file || !samples) return nullptr;
        const jsize available = env->GetArrayLength(samples);
        if (count < 1 || offset < 0 || count > available - offset || min_samples < 0) return nullptr;
        const int input_count = std::max(count, min_samples);
        int64_t ticket_generation = static_cast<int64_t>(generation);
        if (generation_is_cancelled(ticket_generation)) return nullptr;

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

        std::string lang;
        if (language) {
            const char *code = env->GetStringUTFChars(language, nullptr);
            if (!code) return nullptr;
            UtfCharsGuard code_guard{env, language, code};
            lang.assign(code);
        }

        std::lock_guard<std::mutex> lock(g_model_mutex);
        if (generation_is_cancelled(ticket_generation)) return nullptr;
        transcribe_session *session = session_for(env, file, static_cast<int>(threads), ticket_generation);
        if (!session || generation_is_cancelled(ticket_generation)) return nullptr;

        AffinityRestoreGuard affinity_guard;
        apply_performance_core_affinity();
        transcribe_set_abort_callback(session, abort_generation, &ticket_generation);
        AbortGuard abort_guard{session};

        transcribe_run_params params;
        transcribe_run_params_init(&params);
        params.task = TRANSCRIBE_TASK_TRANSCRIBE;
        params.timestamps = TRANSCRIBE_TIMESTAMPS_NONE;
        params.language = (lang.empty() || lang == "auto") ? nullptr : lang.c_str();
        params.transcript_style = TRANSCRIBE_TRANSCRIPT_STYLE_CLEAN;

        const transcribe_status st = transcribe_run(session, pcm_data, input_count, &params);
        if (generation_is_cancelled(ticket_generation)) return nullptr;
        const bool partial_result =
            st == TRANSCRIBE_ERR_OUTPUT_TRUNCATED || st == TRANSCRIBE_ERR_OUTPUT_REPETITION;
        if (st != TRANSCRIBE_OK && !partial_result) return nullptr;

        const char *raw = transcribe_full_text(session);
        const std::string text = raw ? raw : "";
        if (partial_result) {
            const bool has_content = std::any_of(text.begin(), text.end(),
                [](unsigned char ch) { return ch > ' '; });
            if (!has_content) return nullptr;
#ifndef NDEBUG
            __android_log_print(ANDROID_LOG_DEBUG, "HexCohere",
                                "cohere nano returning partial transcript (status=%d)",
                                static_cast<int>(st));
#endif
        } else {
#ifndef NDEBUG
            __android_log_print(ANDROID_LOG_DEBUG, "HexCohere", "cohere nano transcribe complete");
#endif
        }
        auto result = env->NewByteArray(static_cast<jsize>(text.size()));
        if (result && !text.empty()) {
            env->SetByteArrayRegion(result, 0, static_cast<jsize>(text.size()),
                                    reinterpret_cast<const jbyte *>(text.data()));
        }
        return result;
    } catch (const std::bad_alloc &) {
        std::lock_guard<std::mutex> lock(g_model_mutex);
        release_locked();
        return nullptr;
    } catch (...) {
        return nullptr;
    }
}
