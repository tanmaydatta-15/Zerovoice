#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <mutex>
#include <string>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
#include <vector>

#define LOG_TAG "ZeroVoiceJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

// Optional direct header inclusion when Cactus Needle is cloned into app/src/main/cpp/needle
#if defined(ZERO_VOICE_HAS_NEEDLE) && ZERO_VOICE_HAS_NEEDLE
  #if __has_include("whistle.h")
    #include "whistle.h"
    #define ZV_HEADER_WHISTLE 1
  #elif __has_include("cactus.h")
    #include "cactus.h"
    #define ZV_HEADER_CACTUS 1
  #elif __has_include("needle.h")
    #include "needle.h"
    #define ZV_HEADER_NEEDLE 1
  #endif
#endif

namespace {

constexpr int kSampleRateHz = 16000;
constexpr int kMaxChunkSeconds = 30;
constexpr size_t kMaxSamples = static_cast<size_t>(kSampleRateHz) * static_cast<size_t>(kMaxChunkSeconds);
constexpr size_t kMinValidModelBytes = 1024 * 64; // 64 KB sanity lower bound
constexpr size_t kTranscriptBufferCapacity = 16384;

// Dynamic C ABI bindings for Cactus Needle / Whistle symbols compiled into this shared library.
// Using dlsym(RTLD_DEFAULT, ...) guarantees compatibility across Needle/Cactus C FFI revisions
// without fragile compile-time header layout assumptions.
using FnCactusInit = void* (*)(const char* model_path, const char* corpus_dir, bool cache_index);
using FnCactusLoad = int (*)(const unsigned char* cact_bytes, unsigned long long byte_len);
using FnCactusTranscribePcm = int (*)(void* model, const float* pcm, int num_samples, const char* language, char* out_buf, int out_cap);
using FnCactusTranscribeSimple = int (*)(const float* pcm, int num_samples, const char* language, char* out_buf, int out_cap);
using FnCactusDestroy = void (*)(void* model);

using FnWhistleInit = void* (*)(const char* model_path);
using FnWhistleInitMem = void* (*)(const uint8_t* data, size_t size);
using FnWhistleTranscribe = int (*)(void* ctx, const float* pcm, int num_samples, const char* language, char* out_buf, int out_cap);
using FnWhistleFree = void (*)(void* ctx);

using FnNeedleLoad = int (*)(const unsigned char* cact_bytes, unsigned long long byte_len);
using FnNeedleTranscribe = int (*)(const float* pcm, int num_samples, const char* language, char* out_buf, int out_cap);
using FnNeedleReset = void (*)(void);

struct NativeSymbolTable {
    FnWhistleInit whistleInit = nullptr;
    FnWhistleInitMem whistleInitMem = nullptr;
    FnWhistleTranscribe whistleTranscribe = nullptr;
    FnWhistleFree whistleFree = nullptr;

    FnCactusInit cactusInit = nullptr;
    FnCactusLoad cactusLoad = nullptr;
    FnCactusTranscribePcm cactusTranscribePcm = nullptr;
    FnCactusTranscribeSimple cactusTranscribeSimple = nullptr;
    FnCactusDestroy cactusDestroy = nullptr;

    FnNeedleLoad needleLoad = nullptr;
    FnNeedleTranscribe needleTranscribe = nullptr;
    FnNeedleReset needleReset = nullptr;

    bool hasAnyTranscribeBackend() const {
        return (whistleTranscribe != nullptr) ||
               (cactusTranscribePcm != nullptr) ||
               (cactusTranscribeSimple != nullptr) ||
               (needleTranscribe != nullptr);
    }
};

NativeSymbolTable resolveNeedleSymbols() {
    NativeSymbolTable table;
    table.whistleInit = reinterpret_cast<FnWhistleInit>(dlsym(RTLD_DEFAULT, "whistle_init"));
    table.whistleInitMem = reinterpret_cast<FnWhistleInitMem>(dlsym(RTLD_DEFAULT, "whistle_init_from_memory"));
    table.whistleTranscribe = reinterpret_cast<FnWhistleTranscribe>(dlsym(RTLD_DEFAULT, "whistle_transcribe"));
    table.whistleFree = reinterpret_cast<FnWhistleFree>(dlsym(RTLD_DEFAULT, "whistle_free"));

    table.cactusInit = reinterpret_cast<FnCactusInit>(dlsym(RTLD_DEFAULT, "cactus_init"));
    table.cactusLoad = reinterpret_cast<FnCactusLoad>(dlsym(RTLD_DEFAULT, "cactus_load"));
    table.cactusTranscribePcm = reinterpret_cast<FnCactusTranscribePcm>(dlsym(RTLD_DEFAULT, "cactus_transcribe_pcm"));
    table.cactusTranscribeSimple = reinterpret_cast<FnCactusTranscribeSimple>(dlsym(RTLD_DEFAULT, "cactus_transcribe"));
    table.cactusDestroy = reinterpret_cast<FnCactusDestroy>(dlsym(RTLD_DEFAULT, "cactus_destroy"));

    table.needleLoad = reinterpret_cast<FnNeedleLoad>(dlsym(RTLD_DEFAULT, "needle_load"));
    table.needleTranscribe = reinterpret_cast<FnNeedleTranscribe>(dlsym(RTLD_DEFAULT, "needle_transcribe"));
    table.needleReset = reinterpret_cast<FnNeedleReset>(dlsym(RTLD_DEFAULT, "needle_reset"));
    return table;
}

enum class BackendKind {
    NONE,
    WHISTLE_HANDLE,
    CACTUS_HANDLE,
    CACTUS_GLOBAL,
    NEEDLE_GLOBAL
};

struct WhistleEngineHandle {
    std::mutex mutex;
    std::string modelPath;
    int fd = -1;
    void* mappedPtr = nullptr;
    size_t mappedSize = 0;

    NativeSymbolTable symbols;
    BackendKind backendKind = BackendKind::NONE;
    void* nativeModelHandle = nullptr;

    ~WhistleEngineHandle() {
        releaseInternal();
    }

    void releaseInternal() {
        if (nativeModelHandle != nullptr) {
            if (backendKind == BackendKind::WHISTLE_HANDLE && symbols.whistleFree != nullptr) {
                symbols.whistleFree(nativeModelHandle);
            } else if (backendKind == BackendKind::CACTUS_HANDLE && symbols.cactusDestroy != nullptr) {
                symbols.cactusDestroy(nativeModelHandle);
            }
            nativeModelHandle = nullptr;
        }
        if (backendKind == BackendKind::NEEDLE_GLOBAL && symbols.needleReset != nullptr) {
            symbols.needleReset();
        }
        if (mappedPtr != nullptr && mappedPtr != MAP_FAILED) {
            munmap(mappedPtr, mappedSize);
            mappedPtr = nullptr;
            mappedSize = 0;
        }
        if (fd >= 0) {
            close(fd);
            fd = -1;
        }
        backendKind = BackendKind::NONE;
    }
};

std::string trimTranscript(const char* raw) {
    if (raw == nullptr) return "";
    std::string s(raw);
    const char* whitespace = " \t\n\r";
    const size_t start = s.find_first_not_of(whitespace);
    if (start == std::string::npos) return "";
    const size_t end = s.find_last_not_of(whitespace);
    return s.substr(start, end - start + 1);
}

bool normalizeLanguageCode(const std::string& input, std::string& normalized) {
    static const char* kSupported[] = {"en", "de", "fr", "es", "it", "nl", "pl"};
    std::string lower = input;
    std::transform(lower.begin(), lower.end(), lower.begin(), [](unsigned char c) {
        return static_cast<char>(std::tolower(c));
    });
    for (const char* code : kSupported) {
        if (lower == code) {
            normalized = code;
            return true;
        }
    }
    normalized = "en";
    return false;
}

} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_tanmaydatta_zerovoice_engine_WhistleEngine_isNativeEngineLinked(
        JNIEnv* /*env*/,
        jobject /*thiz*/) {
    const NativeSymbolTable symbols = resolveNeedleSymbols();
#if defined(ZERO_VOICE_HAS_NEEDLE) && ZERO_VOICE_HAS_NEEDLE
    const bool compiledWithNeedle = true;
#else
    const bool compiledWithNeedle = false;
#endif
    return (compiledWithNeedle || symbols.hasAnyTranscribeBackend()) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL
Java_com_tanmaydatta_zerovoice_engine_WhistleEngine_initModel(
        JNIEnv* env,
        jobject /*thiz*/,
        jstring modelPathJ) {
    if (modelPathJ == nullptr) {
        LOGE("initModel failed: modelPath is null");
        return 0L;
    }

    const char* rawPath = env->GetStringUTFChars(modelPathJ, nullptr);
    if (rawPath == nullptr) {
        LOGE("initModel failed: unable to decode JNI UTF-8 string");
        return 0L;
    }
    const std::string modelPath(rawPath);
    env->ReleaseStringUTFChars(modelPathJ, rawPath);

    if (modelPath.empty()) {
        LOGE("initModel failed: modelPath is empty");
        return 0L;
    }

    const auto startTime = std::chrono::steady_clock::now();

    int fd = open(modelPath.c_str(), O_RDONLY);
    if (fd < 0) {
        LOGE("initModel failed: cannot open '%s' (errno=%d: %s)",
             modelPath.c_str(), errno, strerror(errno));
        return 0L;
    }

    struct stat st {};
    if (fstat(fd, &st) != 0 || st.st_size <= 0) {
        LOGE("initModel failed: fstat error or empty model file '%s' (errno=%d)",
             modelPath.c_str(), errno);
        close(fd);
        return 0L;
    }

    const size_t fileSize = static_cast<size_t>(st.st_size);
    if (fileSize < kMinValidModelBytes) {
        LOGW("Model file '%s' is unexpectedly small (%zu bytes); expected ~16.9 MB whistle.cact",
             modelPath.c_str(), fileSize);
    }

    void* mapped = mmap(nullptr, fileSize, PROT_READ, MAP_PRIVATE, fd, 0);
    if (mapped == MAP_FAILED) {
        LOGE("initModel failed: mmap(%zu bytes) failed for '%s' (errno=%d: %s)",
             fileSize, modelPath.c_str(), errno, strerror(errno));
        close(fd);
        return 0L;
    }
    madvise(mapped, fileSize, MADV_SEQUENTIAL);

    auto* handle = new (std::nothrow) WhistleEngineHandle();
    if (handle == nullptr) {
        LOGE("initModel failed: out of memory allocating WhistleEngineHandle");
        munmap(mapped, fileSize);
        close(fd);
        return 0L;
    }

    handle->modelPath = modelPath;
    handle->fd = fd;
    handle->mappedPtr = mapped;
    handle->mappedSize = fileSize;
    handle->symbols = resolveNeedleSymbols();

    // Bind to whichever Cactus Needle / Whistle C entry point is linked in this binary
    if (handle->symbols.whistleInitMem != nullptr && handle->symbols.whistleTranscribe != nullptr) {
        handle->nativeModelHandle = handle->symbols.whistleInitMem(
                static_cast<const uint8_t*>(mapped), fileSize);
        if (handle->nativeModelHandle != nullptr) {
            handle->backendKind = BackendKind::WHISTLE_HANDLE;
            LOGI("Initialized Whistle via whistle_init_from_memory (%zu bytes)", fileSize);
        } else {
            LOGE("whistle_init_from_memory returned null handle");
        }
    } else if (handle->symbols.whistleInit != nullptr && handle->symbols.whistleTranscribe != nullptr) {
        handle->nativeModelHandle = handle->symbols.whistleInit(modelPath.c_str());
        if (handle->nativeModelHandle != nullptr) {
            handle->backendKind = BackendKind::WHISTLE_HANDLE;
            LOGI("Initialized Whistle via whistle_init('%s')", modelPath.c_str());
        } else {
            LOGE("whistle_init returned null handle for '%s'", modelPath.c_str());
        }
    } else if (handle->symbols.cactusInit != nullptr && handle->symbols.cactusTranscribePcm != nullptr) {
        handle->nativeModelHandle = handle->symbols.cactusInit(modelPath.c_str(), nullptr, false);
        if (handle->nativeModelHandle != nullptr) {
            handle->backendKind = BackendKind::CACTUS_HANDLE;
            LOGI("Initialized Cactus Whistle via cactus_init('%s')", modelPath.c_str());
        } else {
            LOGE("cactus_init returned null handle for '%s'", modelPath.c_str());
        }
    } else if (handle->symbols.cactusLoad != nullptr && handle->symbols.cactusTranscribeSimple != nullptr) {
        const int rc = handle->symbols.cactusLoad(
                static_cast<const unsigned char*>(mapped),
                static_cast<unsigned long long>(fileSize));
        if (rc == 0) {
            handle->backendKind = BackendKind::CACTUS_GLOBAL;
            LOGI("Initialized Cactus Whistle via cactus_load (%zu bytes)", fileSize);
        } else {
            LOGE("cactus_load failed with status=%d", rc);
        }
    } else if (handle->symbols.needleLoad != nullptr && handle->symbols.needleTranscribe != nullptr) {
        const int rc = handle->symbols.needleLoad(
                static_cast<const unsigned char*>(mapped),
                static_cast<unsigned long long>(fileSize));
        if (rc == 0) {
            handle->backendKind = BackendKind::NEEDLE_GLOBAL;
            LOGI("Initialized Cactus Needle via needle_load (%zu bytes)", fileSize);
        } else {
            LOGE("needle_load failed with status=%d", rc);
        }
    } else {
        LOGW("whistle.cact memory-mapped (%zu bytes), but Cactus Needle C++ engine sources were "
             "not present in app/src/main/cpp/needle at build time. Run the GitHub Actions build "
             "or clone https://github.com/cactus-compute/needle.git into app/src/main/cpp/needle.",
             fileSize);
        handle->backendKind = BackendKind::NONE;
    }

    const auto elapsedMs = std::chrono::duration_cast<std::chrono::milliseconds>(
            std::chrono::steady_clock::now() - startTime).count();
    LOGI("initModel completed in %lld ms (path=%s, size=%zu bytes, backend=%d)",
         static_cast<long long>(elapsedMs),
         modelPath.c_str(),
         fileSize,
         static_cast<int>(handle->backendKind));

    return reinterpret_cast<jlong>(handle);
}

JNIEXPORT jstring JNICALL
Java_com_tanmaydatta_zerovoice_engine_WhistleEngine_transcribePcm(
        JNIEnv* env,
        jobject /*thiz*/,
        jlong handlePtr,
        jfloatArray pcmData,
        jstring languageJ) {
    if (handlePtr == 0L) {
        LOGE("transcribePcm failed: invalid null engine handle");
        return env->NewStringUTF("");
    }
    if (pcmData == nullptr) {
        LOGE("transcribePcm failed: pcmData array is null");
        return env->NewStringUTF("");
    }

    auto* handle = reinterpret_cast<WhistleEngineHandle*>(handlePtr);
    std::lock_guard<std::mutex> lock(handle->mutex);

    const jsize rawLen = env->GetArrayLength(pcmData);
    if (rawLen <= 0) {
        LOGW("transcribePcm skipped: empty PCM buffer");
        return env->NewStringUTF("");
    }

    std::string langInput = "en";
    if (languageJ != nullptr) {
        const char* langChars = env->GetStringUTFChars(languageJ, nullptr);
        if (langChars != nullptr) {
            langInput.assign(langChars);
            env->ReleaseStringUTFChars(languageJ, langChars);
        }
    }
    std::string languageCode;
    if (!normalizeLanguageCode(langInput, languageCode)) {
        LOGW("Unsupported language '%s'; falling back to 'en'", langInput.c_str());
    }

    const size_t sampleCount = std::min(static_cast<size_t>(rawLen), kMaxSamples);
    if (static_cast<size_t>(rawLen) > kMaxSamples) {
        LOGW("PCM buffer (%d samples) exceeds Whistle 30s limit; truncating to %zu samples",
             static_cast<int>(rawLen), kMaxSamples);
    }

    jfloat* rawSamples = env->GetFloatArrayElements(pcmData, nullptr);
    if (rawSamples == nullptr) {
        LOGE("transcribePcm failed: GetFloatArrayElements returned null");
        return env->NewStringUTF("");
    }

    // Sanitize and clamp float32 PCM strictly to [-1.0f, 1.0f] and compute energy stats
    std::vector<float> sanitized(sampleCount);
    double sumSquares = 0.0;
    for (size_t i = 0; i < sampleCount; ++i) {
        float v = rawSamples[i];
        if (!std::isfinite(v)) {
            v = 0.0f;
        } else if (v > 1.0f) {
            v = 1.0f;
        } else if (v < -1.0f) {
            v = -1.0f;
        }
        sanitized[i] = v;
        sumSquares += static_cast<double>(v) * static_cast<double>(v);
    }
    env->ReleaseFloatArrayElements(pcmData, rawSamples, JNI_ABORT);

    const double rms = std::sqrt(sumSquares / static_cast<double>(sampleCount));
    if (rms < 1e-4) {
        LOGI("transcribePcm skipped near-silent buffer (samples=%zu, rms=%.6f)", sampleCount, rms);
        return env->NewStringUTF("");
    }

    const auto inferStart = std::chrono::steady_clock::now();
    std::vector<char> outBuf(kTranscriptBufferCapacity, '\0');
    int status = -1;

    switch (handle->backendKind) {
        case BackendKind::WHISTLE_HANDLE:
            if (handle->nativeModelHandle != nullptr && handle->symbols.whistleTranscribe != nullptr) {
                status = handle->symbols.whistleTranscribe(
                        handle->nativeModelHandle,
                        sanitized.data(),
                        static_cast<int>(sampleCount),
                        languageCode.c_str(),
                        outBuf.data(),
                        static_cast<int>(outBuf.size()));
            }
            break;

        case BackendKind::CACTUS_HANDLE:
            if (handle->nativeModelHandle != nullptr && handle->symbols.cactusTranscribePcm != nullptr) {
                status = handle->symbols.cactusTranscribePcm(
                        handle->nativeModelHandle,
                        sanitized.data(),
                        static_cast<int>(sampleCount),
                        languageCode.c_str(),
                        outBuf.data(),
                        static_cast<int>(outBuf.size()));
            }
            break;

        case BackendKind::CACTUS_GLOBAL:
            if (handle->symbols.cactusTranscribeSimple != nullptr) {
                status = handle->symbols.cactusTranscribeSimple(
                        sanitized.data(),
                        static_cast<int>(sampleCount),
                        languageCode.c_str(),
                        outBuf.data(),
                        static_cast<int>(outBuf.size()));
            }
            break;

        case BackendKind::NEEDLE_GLOBAL:
            if (handle->symbols.needleTranscribe != nullptr) {
                status = handle->symbols.needleTranscribe(
                        sanitized.data(),
                        static_cast<int>(sampleCount),
                        languageCode.c_str(),
                        outBuf.data(),
                        static_cast<int>(outBuf.size()));
            }
            break;

        case BackendKind::NONE:
            LOGE("transcribePcm cannot run inference: Needle C++ engine not compiled into APK. "
                 "Build via GitHub Actions or clone cactus-compute/needle into app/src/main/cpp/needle.");
            return env->NewStringUTF("");
    }

    const auto inferMs = std::chrono::duration_cast<std::chrono::milliseconds>(
            std::chrono::steady_clock::now() - inferStart).count();

    if (status < 0) {
        LOGE("Whistle transcription failed (status=%d, samples=%zu, lang=%s, elapsed=%lld ms)",
             status, sampleCount, languageCode.c_str(), static_cast<long long>(inferMs));
        return env->NewStringUTF("");
    }

    outBuf[outBuf.size() - 1] = '\0';
    const std::string transcript = trimTranscript(outBuf.data());
    LOGI("Transcribed %.2fs audio in %lld ms (lang=%s, chars=%zu)",
         static_cast<double>(sampleCount) / static_cast<double>(kSampleRateHz),
         static_cast<long long>(inferMs),
         languageCode.c_str(),
         transcript.size());

    return env->NewStringUTF(transcript.c_str());
}

JNIEXPORT void JNICALL
Java_com_tanmaydatta_zerovoice_engine_WhistleEngine_releaseModel(
        JNIEnv* /*env*/,
        jobject /*thiz*/,
        jlong handlePtr) {
    if (handlePtr == 0L) {
        return;
    }
    auto* handle = reinterpret_cast<WhistleEngineHandle*>(handlePtr);
    {
        std::lock_guard<std::mutex> lock(handle->mutex);
        handle->releaseInternal();
    }
    delete handle;
    LOGI("Released WhistleEngineHandle");
}

} // extern "C"
