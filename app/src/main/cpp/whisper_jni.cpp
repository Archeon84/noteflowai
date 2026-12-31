#include <jni.h>
#include <string>
#include <vector>
#include <fstream>
#include <mutex>
#include <thread>
#include <algorithm>
#include <cmath>
#include <cstdlib>
#include <cstring>
#include <atomic>

#include "whisper.h"
#include <android/log.h>
#include <unistd.h>

#define LOG_TAG "WhisperJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

static struct whisper_context* g_ctx = nullptr;
static std::mutex g_mutex;
static int g_n_threads = 0;
static std::atomic<bool> g_abort{false};

static bool whisper_abort_cb(void* /* user_data */) {
    return g_abort.load(std::memory_order_relaxed);
}

struct WavMeta {
    bool valid = false;
    int16_t numChannels = 0;
    uint32_t sampleRate = 0;
    int16_t bitsPerSample = 0;
    uint64_t dataOffset = 0;
    uint64_t dataSize = 0;
    uint64_t totalSamples = 0;
    int64_t totalDurationMs = -1;
};

static WavMeta parse_wav_metadata(std::ifstream& file) {
    WavMeta meta;
    if (!file.is_open()) return meta;
    file.seekg(0, std::ios::end);
    std::streampos endPos = file.tellg();
    if (endPos < 44) return meta;
    uint64_t fileSize = static_cast<uint64_t>(endPos);
    file.seekg(0, std::ios::beg);

    char header[12];
    file.read(header, 12);
    if (file.gcount() != 12) return meta;
    if (memcmp(header, "RIFF", 4) != 0 || memcmp(header + 8, "WAVE", 4) != 0) return meta;

    bool dataFound = false;
    uint64_t offset = 12;
    while (offset + 8 <= fileSize) {
        file.seekg(static_cast<std::streamoff>(offset), std::ios::beg);
        char chunkId[4];
        file.read(chunkId, 4);
        if (file.gcount() != 4) break;
        uint32_t chunkSize = 0;
        file.read(reinterpret_cast<char*>(&chunkSize), 4);
        if (file.gcount() != 4) break;

        if (memcmp(chunkId, "fmt ", 4) == 0) {
            if (chunkSize >= 16) {
                char fmt[16];
                file.read(fmt, 16);
                if (file.gcount() != 16) break;
                meta.numChannels = *reinterpret_cast<int16_t*>(fmt + 2);
                meta.sampleRate = *reinterpret_cast<uint32_t*>(fmt + 4);
                meta.bitsPerSample = *reinterpret_cast<int16_t*>(fmt + 14);
            }
        } else if (memcmp(chunkId, "data", 4) == 0) {
            meta.dataOffset = offset + 8;
            uint64_t remaining = (meta.dataOffset <= fileSize) ? (fileSize - meta.dataOffset) : 0;
            meta.dataSize = std::min<uint64_t>(chunkSize, remaining);
            dataFound = true;
            break;
        }
        uint64_t nextOffset = offset + 8 + static_cast<uint64_t>(chunkSize);
        if (nextOffset <= offset || nextOffset > fileSize) break;
        offset = nextOffset;
    }

    if (!dataFound || meta.bitsPerSample != 16 || meta.sampleRate != 16000 || meta.numChannels != 1 || meta.dataSize < 2) {
        return meta;
    }
    meta.totalSamples = meta.dataSize / 2;
    meta.totalDurationMs = static_cast<int64_t>((meta.totalSamples * 1000ULL) / meta.sampleRate);
    meta.valid = true;
    return meta;
}

static std::vector<float> load_wav_window(
    const std::string& fname,
    int64_t offsetMs,
    int64_t durationMs,
    int64_t* outTotalDurationMs
) {
    if (outTotalDurationMs) *outTotalDurationMs = -1;
    std::ifstream file(fname, std::ios::binary);
    if (!file.is_open()) return {};
    WavMeta meta = parse_wav_metadata(file);
    if (!meta.valid) return {};
    if (outTotalDurationMs) *outTotalDurationMs = meta.totalDurationMs;

    uint64_t startSample = (offsetMs > 0) ? (static_cast<uint64_t>(offsetMs) * meta.sampleRate) / 1000ULL : 0ULL;
    if (startSample >= meta.totalSamples) return {};

    uint64_t maxSamples = meta.totalSamples - startSample;
    uint64_t targetSamples = (durationMs > 0)
        ? std::min<uint64_t>(maxSamples, (static_cast<uint64_t>(durationMs) * meta.sampleRate) / 1000ULL)
        : maxSamples;
    if (targetSamples == 0) return {};

    std::vector<float> pcmf;
    pcmf.reserve(static_cast<size_t>(targetSamples));
    file.seekg(static_cast<std::streamoff>(meta.dataOffset + startSample * 2ULL), std::ios::beg);

    constexpr size_t CHUNK_SAMPLES = 8192;
    std::vector<int16_t> chunk(CHUNK_SAMPLES);
    uint64_t remaining = targetSamples;
    float fmax = 0.0f;
    while (remaining > 0) {
        size_t toRead = static_cast<size_t>(std::min<uint64_t>(CHUNK_SAMPLES, remaining));
        file.read(reinterpret_cast<char*>(chunk.data()), static_cast<std::streamsize>(toRead * 2));
        size_t samplesRead = static_cast<size_t>(file.gcount()) / 2;
        if (samplesRead == 0) break;
        for (size_t i = 0; i < samplesRead; ++i) {
            float v = chunk[i] / 32768.0f;
            float a = v < 0.0f ? -v : v;
            if (a > fmax) fmax = a;
            pcmf.push_back(v);
        }
        remaining -= samplesRead;
    }

    if (fmax > 0.0f && fmax < 0.5f) {
        float scale = 0.7f / fmax;
        for (size_t i = 0; i < pcmf.size(); ++i) {
            float x = pcmf[i] * scale;
            if (x > 1.0f) x = 1.0f - (1.0f / (x + 1.0f));
            else if (x < -1.0f) x = -1.0f + (1.0f / (-x + 1.0f));
            pcmf[i] = x;
        }
    }
    return pcmf;
}

static std::string json_escape(const char* input) {
    if (!input) return "";
    std::string out;
    out.reserve(strlen(input) + 16);
    for (const unsigned char* p = reinterpret_cast<const unsigned char*>(input); *p; ++p) {
        switch (*p) {
            case '\"': out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\b': out += "\\b"; break;
            case '\f': out += "\\f"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (*p < 0x20) {
                    char buf[8];
                    snprintf(buf, sizeof(buf), "\\u%04x", *p);
                    out += buf;
                } else {
                    out += static_cast<char>(*p);
                }
        }
    }
    return out;
}

// Native anti-tamper / anti-debug integrity check
static bool native_check_tamper() {
    // Non-destructive TracerPid check in /proc/self/status so repeated
    // initialize() calls within one process never fail with ptrace EPERM.
    std::ifstream status("/proc/self/status");
    if (status.is_open()) {
        std::string line;
        while (std::getline(status, line)) {
            if (line.rfind("TracerPid:", 0) == 0) {
                std::string pidStr = line.substr(10);
                size_t start = pidStr.find_first_not_of(" \t");
                if (start != std::string::npos) {
                    int tracerPid = std::atoi(pidStr.c_str() + start);
                    if (tracerPid > 0) {
                        LOGW("Native security: process is being traced");
                        return true;
                    }
                }
                break;
            }
        }
    }

    // Scan memory maps for Frida / Xposed dynamic libraries
    std::ifstream maps("/proc/self/maps");
    if (maps.is_open()) {
        std::string line;
        while (std::getline(maps, line)) {
            if (line.find("frida") != std::string::npos ||
                line.find("frida-gadget") != std::string::npos ||
                line.find("xposed") != std::string::npos) {
                LOGW("Native security: Hooking module detected in memory maps");
                return true; // Tampered
            }
        }
    }
    return false;
}

// WAV loader – validates 16kHz mono 16-bit PCM
static std::vector<float> load_wav(const std::string& fname) {
    std::ifstream file(fname, std::ios::binary);
    if (!file.is_open()) {
        LOGW("load_wav: cannot open file: %s", fname.c_str());
        return {};
    }

    // Get file size
    file.seekg(0, std::ios::end);
    uint32_t fileSize = (uint32_t)file.tellg();
    file.seekg(0, std::ios::beg);
    LOGI("load_wav: file=%s size=%u", fname.c_str(), fileSize);

    if (fileSize < 44) {
        LOGW("load_wav: file too small (%u bytes)", fileSize);
        return {};
    }

    // Read RIFF header (12 bytes)
    char header[12];
    file.read(header, 12);
    if (file.gcount() != 12) return {};
    if (memcmp(header, "RIFF", 4) != 0) {
        LOGW("load_wav: not RIFF header");
        return {};
    }
    if (memcmp(header + 8, "WAVE", 4) != 0) {
        LOGW("load_wav: not WAVE format");
        return {};
    }

    int16_t numChannels = 0;
    uint32_t sampleRate = 0;
    int16_t bitsPerSample = 16;
    uint32_t dataSize = 0;
    bool dataFound = false;

    // Scan chunks until we find "data"
    while (file.good() && !file.eof()) {
        char chunkId[4];
        file.read(chunkId, 4);
        if (file.gcount() != 4) break;

        uint32_t chunkSize = 0;
        file.read(reinterpret_cast<char*>(&chunkSize), 4);
        if (file.gcount() != 4) break;

        if (memcmp(chunkId, "fmt ", 4) == 0) {
            if (chunkSize >= 16) {
                char fmt[16];
                file.read(fmt, 16);
                if (file.gcount() != 16) break;
                numChannels  = *reinterpret_cast<int16_t*>(fmt + 2);
                sampleRate   = *reinterpret_cast<uint32_t*>(fmt + 4);
                bitsPerSample = *reinterpret_cast<int16_t*>(fmt + 14);
                if (chunkSize > 16) file.ignore(chunkSize - 16);
            } else {
                file.ignore(chunkSize);
            }
        } else if (memcmp(chunkId, "data", 4) == 0) {
            dataSize = chunkSize;
            dataFound = true;
            break;
        } else {
            file.ignore(chunkSize);
        }
    }

    LOGI("load_wav: channels=%d rate=%u bits=%d dataSize=%u dataFound=%d",
         numChannels, sampleRate, bitsPerSample, dataSize, dataFound);

    if (!dataFound || bitsPerSample != 16) return {};
    if (sampleRate != 16000 || numChannels != 1) return {};
    if (dataSize == 0) return {};

    // Clamp dataSize to actual remaining bytes in file to prevent OOM on corrupt headers
    std::streampos dataStartPos = file.tellg();
    if (dataStartPos < 0 || (uint32_t)dataStartPos >= fileSize) return {};
    uint32_t remainingFileBytes = fileSize - (uint32_t)dataStartPos;
    if (dataSize > remainingFileBytes) {
        LOGW("load_wav: clamping header dataSize=%u to remainingFileBytes=%u", dataSize, remainingFileBytes);
        dataSize = remainingFileBytes;
    }

    // Read PCM data
    uint32_t numSamples = dataSize / 2;
    if (numSamples == 0) return {};
    std::vector<int16_t> pcm16(numSamples);

    // Read in a loop to handle partial reads
    uint32_t totalRead = 0;
    while (totalRead < numSamples) {
        uint32_t remaining = numSamples - totalRead;
        file.read(reinterpret_cast<char*>(pcm16.data() + totalRead), remaining * 2);
        uint32_t bytesRead = (uint32_t)file.gcount();
        if (bytesRead == 0) break;
        totalRead += bytesRead / 2;
    }

    LOGI("load_wav: samples=%u totalRead=%u", numSamples, totalRead);

    if (totalRead == 0) return {};

    // Check signal energy
    double sumSq = 0.0;
    int16_t maxVal = 0;
    for (size_t i = 0; i < totalRead; ++i) {
        int16_t s = pcm16[i];
        if (s < 0) s = -s;
        if (s > maxVal) maxVal = s;
        sumSq += (double)pcm16[i] * pcm16[i];
    }
    double rms = sqrt(sumSq / totalRead);
    LOGI("load_wav: maxSample=%d rms=%.1f (silence threshold ~100)", maxVal, rms);

    std::vector<float> pcmf(totalRead);
    for (size_t i = 0; i < totalRead; ++i) {
        pcmf[i] = pcm16[i] / 32768.0f;
    }

    // Normalize audio: boost quiet recordings to use full dynamic range
    // Find actual max absolute sample in float domain
    float fmax = 0.0f;
    for (size_t i = 0; i < pcmf.size(); ++i) {
        float a = pcmf[i] < 0 ? -pcmf[i] : pcmf[i];
        if (a > fmax) fmax = a;
    }
    LOGI("load_wav: float max=%.6f rms_before_norm check", fmax);

    // If max amplitude is below 0.5 (50%), normalize to ~0.7 (70%)
    // This boosts quiet recordings without clipping loud ones
    if (fmax > 0.0f && fmax < 0.5f) {
        float scale = 0.7f / fmax;  // boost to 70% of full scale
        LOGI("load_wav: normalizing audio by %.1fx (max was %.4f)", scale, fmax);
        for (size_t i = 0; i < pcmf.size(); ++i) {
            pcmf[i] *= scale;
            // Soft limiter to prevent overflow without harmonic distortion
            float x = pcmf[i];
            if (x > 1.0f) pcmf[i] = 1.0f - (1.0f / (x + 1.0f));
            else if (x < -1.0f) pcmf[i] = -1.0f + (1.0f / (-x + 1.0f));
        }
    }

    return pcmf;
}

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_noteflowai_app_whisper_WhisperBridge_verifyNativeIntegrity(
    JNIEnv *env,
    jobject /* this */) {
    return native_check_tamper() ? JNI_FALSE : JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_noteflowai_app_whisper_WhisperBridge_initialize(
    JNIEnv *env,
    jobject /* this */,
    jstring modelFilePath,
    jint nThreads) {

    if (native_check_tamper()) {
        LOGW("initialize: integrity check failed, refusing initialization");
        return JNI_FALSE;
    }

    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_ctx) {
        whisper_free(g_ctx);
        g_ctx = nullptr;
    }

    const char* path = env->GetStringUTFChars(modelFilePath, nullptr);
    LOGI("initialize: loading model from %s, threads=%d", path, nThreads);

    g_n_threads = (nThreads > 0) ? nThreads : std::max(1, (int)std::thread::hardware_concurrency());

    whisper_context_params cparams = whisper_context_default_params();
    // Enable flash attention for faster attention computation on supported hardware
    cparams.flash_attn = true;
    // Use GPU/NPU via ggml backend if available
    cparams.use_gpu = true;

    g_ctx = whisper_init_from_file_with_params(path, cparams);
    env->ReleaseStringUTFChars(modelFilePath, path);

    LOGI("initialize: result g_ctx=%p, threads=%d", (void*)g_ctx, g_n_threads);
    return g_ctx != nullptr ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_com_noteflowai_app_whisper_WhisperBridge_transcribe(
    JNIEnv *env,
    jobject /* this */,
    jstring audioFilePath,
    jstring language,
    jboolean transcribe,
    jstring initialPrompt) {

    if (!g_ctx) {
        return env->NewStringUTF("[Error: Whisper engine not initialized. Load a model first.]");
    }

    const char* audioPath = env->GetStringUTFChars(audioFilePath, nullptr);
    const char* langCode = env->GetStringUTFChars(language, nullptr);
    const char* promptStr = initialPrompt ? env->GetStringUTFChars(initialPrompt, nullptr) : nullptr;

    g_abort.store(false, std::memory_order_relaxed);
    LOGI("transcribe: lang=%s translate=%d prompt_len=%zu", langCode, !transcribe,
         promptStr ? strlen(promptStr) : 0);

    std::vector<float> pcmf = load_wav(audioPath);
    env->ReleaseStringUTFChars(audioFilePath, audioPath);

    if (pcmf.empty()) {
        LOGW("transcribe: load_wav returned empty");
        env->ReleaseStringUTFChars(language, langCode);
        if (promptStr) env->ReleaseStringUTFChars(initialPrompt, promptStr);
        return env->NewStringUTF("[Error: Could not read audio file. Ensure it is a valid 16kHz Mono WAV.]");
    }

    if (pcmf.size() < 4800) {
        env->ReleaseStringUTFChars(language, langCode);
        if (promptStr) env->ReleaseStringUTFChars(initialPrompt, promptStr);
        return env->NewStringUTF("[Error: Audio too short (less than 0.3 seconds).]");
    }

    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_ctx) {
        env->ReleaseStringUTFChars(language, langCode);
        if (promptStr) env->ReleaseStringUTFChars(initialPrompt, promptStr);
        return env->NewStringUTF("[Error: Whisper engine not initialized. Load a model first.]");
    }

    // Determine the language to use for transcription
    bool needDetect = (langCode == nullptr || langCode[0] == '\0' || strcmp(langCode, "auto") == 0);

    whisper_full_params params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);

    // Transcribe with explicit language or native whisper_full auto-detect ("auto")
    params.translate = !transcribe;
    params.language = needDetect ? "auto" : langCode;
    params.detect_language = false;
    params.print_realtime = false;
    params.print_progress = false;
    params.print_timestamps = false;

    // Greedy: evaluate only 1 candidate per step (default is 5 — wasteful)
    params.greedy.best_of = 1;

    // Thread count — use pre-configured thread count
    params.n_threads = g_n_threads;

    // Accuracy / quality settings
    params.no_speech_thold = 0.6f;
    params.logprob_thold  = -1.0f;
    params.entropy_thold  = 2.4f;
    params.max_initial_ts = 1.0f;
    params.suppress_blank = true;
    params.suppress_nst = true;
    params.no_context = false;             // allow cross-segment context for continuity
    params.single_segment = false;         // allow multiple segments for better segmentation
    params.max_tokens = 0;                 // no limit on tokens per segment
    params.abort_callback = whisper_abort_cb;
    params.abort_callback_user_data = nullptr;

    // Set initial prompt if provided
    if (promptStr && promptStr[0] != '\0') {
        params.initial_prompt = promptStr;
        LOGI("transcribe: using initial_prompt len=%zu", strlen(promptStr));
    }

    LOGI("transcribe: pcmf.size=%zu lang='%s' translate=%d threads=%d",
         pcmf.size(), params.language, params.translate, params.n_threads);

    int ret = whisper_full(g_ctx, params, pcmf.data(), pcmf.size());
    if (ret != 0) {
        LOGW("transcribe: whisper_full returned %d", ret);
        env->ReleaseStringUTFChars(language, langCode);
        if (promptStr) env->ReleaseStringUTFChars(initialPrompt, promptStr);
        return env->NewStringUTF("[Error: Whisper processing failed. The audio may be corrupted or unsupported.]");
    }

    const int n_segments = whisper_full_n_segments(g_ctx);
    LOGI("transcribe: n_segments=%d", n_segments);

    std::string result;
    for (int i = 0; i < n_segments; ++i) {
        const char* text = whisper_full_get_segment_text(g_ctx, i);
        float no_speech_prob = whisper_full_get_segment_no_speech_prob(g_ctx, i);
        size_t seg_len = text ? strlen(text) : 0;
        LOGI("transcribe: segment[%d] no_speech_prob=%.3f len=%zu", i, no_speech_prob, seg_len);
        result += text;
        if (i < n_segments - 1) result += " ";
    }

    LOGI("transcribe: result_len=%zu", result.size());
    env->ReleaseStringUTFChars(language, langCode);
    if (promptStr) env->ReleaseStringUTFChars(initialPrompt, promptStr);
    return env->NewStringUTF(result.c_str());
}

JNIEXPORT void JNICALL
Java_com_noteflowai_app_whisper_WhisperBridge_cancelTranscription(
    JNIEnv* /* env */,
    jobject /* this */) {
    g_abort.store(true, std::memory_order_relaxed);
    LOGI("cancelTranscription: abort flag set");
}

JNIEXPORT jlong JNICALL
Java_com_noteflowai_app_whisper_WhisperBridge_getWavDurationMs(
    JNIEnv* env,
    jobject /* this */,
    jstring audioFilePath) {
    const char* audioPath = env->GetStringUTFChars(audioFilePath, nullptr);
    std::ifstream file(audioPath, std::ios::binary);
    WavMeta meta = parse_wav_metadata(file);
    env->ReleaseStringUTFChars(audioFilePath, audioPath);
    return meta.valid ? static_cast<jlong>(meta.totalDurationMs) : -1L;
}

JNIEXPORT jstring JNICALL
Java_com_noteflowai_app_whisper_WhisperBridge_transcribeWindowWithTimestamps(
    JNIEnv* env,
    jobject /* this */,
    jstring audioFilePath,
    jstring language,
    jboolean transcribe,
    jstring initialPrompt,
    jlong offsetMs,
    jlong durationMs) {

    if (!g_ctx) {
        return env->NewStringUTF("[Error: Whisper engine not initialized. Load a model first.]");
    }

    g_abort.store(false, std::memory_order_relaxed);
    const char* audioPath = env->GetStringUTFChars(audioFilePath, nullptr);
    const char* langCode = env->GetStringUTFChars(language, nullptr);
    const char* promptStr = initialPrompt ? env->GetStringUTFChars(initialPrompt, nullptr) : nullptr;

    int64_t totalDurationMs = -1;
    std::vector<float> pcmf = load_wav_window(audioPath, offsetMs, durationMs, &totalDurationMs);
    env->ReleaseStringUTFChars(audioFilePath, audioPath);

    if (pcmf.empty()) {
        env->ReleaseStringUTFChars(language, langCode);
        if (promptStr) env->ReleaseStringUTFChars(initialPrompt, promptStr);
        return env->NewStringUTF("[]");
    }
    if (pcmf.size() < 4800) {
        env->ReleaseStringUTFChars(language, langCode);
        if (promptStr) env->ReleaseStringUTFChars(initialPrompt, promptStr);
        return env->NewStringUTF("[]");
    }

    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_ctx) {
        env->ReleaseStringUTFChars(language, langCode);
        if (promptStr) env->ReleaseStringUTFChars(initialPrompt, promptStr);
        return env->NewStringUTF("[Error: Whisper engine not initialized. Load a model first.]");
    }
    if (g_abort.load(std::memory_order_relaxed)) {
        env->ReleaseStringUTFChars(language, langCode);
        if (promptStr) env->ReleaseStringUTFChars(initialPrompt, promptStr);
        return env->NewStringUTF("[ABORTED]");
    }

    bool needDetect = (langCode == nullptr || langCode[0] == '\0' || strcmp(langCode, "auto") == 0);
    whisper_full_params params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    params.translate = !transcribe;
    params.language = needDetect ? "auto" : langCode;
    params.detect_language = false;
    params.print_realtime = false;
    params.print_progress = false;
    params.print_timestamps = false;
    params.greedy.best_of = 1;
    params.n_threads = g_n_threads;
    params.no_speech_thold = 0.6f;
    params.logprob_thold = -1.0f;
    params.entropy_thold = 2.4f;
    params.max_initial_ts = 1.0f;
    params.suppress_blank = true;
    params.suppress_nst = true;
    params.no_context = false;
    params.single_segment = false;
    params.max_tokens = 0;
    params.abort_callback = whisper_abort_cb;
    params.abort_callback_user_data = nullptr;
    if (promptStr && promptStr[0] != '\0') {
        params.initial_prompt = promptStr;
    }

    LOGI("transcribeWindow: offsetMs=%lld durationMs=%lld samples=%zu totalMs=%lld",
         (long long)offsetMs, (long long)durationMs, pcmf.size(), (long long)totalDurationMs);

    int ret = whisper_full(g_ctx, params, pcmf.data(), static_cast<int>(pcmf.size()));
    env->ReleaseStringUTFChars(language, langCode);
    if (promptStr) env->ReleaseStringUTFChars(initialPrompt, promptStr);

    if (g_abort.load(std::memory_order_relaxed)) {
        return env->NewStringUTF("[ABORTED]");
    }
    if (ret != 0) {
        LOGW("transcribeWindow: whisper_full returned %d", ret);
        return env->NewStringUTF("[Error: Whisper processing failed. The audio may be corrupted or unsupported.]");
    }

    const int n_segments = whisper_full_n_segments(g_ctx);
    std::string json = "[";
    bool first = true;
    for (int i = 0; i < n_segments; ++i) {
        const char* text = whisper_full_get_segment_text(g_ctx, i);
        if (!text || text[0] == '\0') continue;
        int64_t t0Ms = whisper_full_get_segment_t0(g_ctx, i) * 10LL + static_cast<int64_t>(offsetMs);
        int64_t t1Ms = whisper_full_get_segment_t1(g_ctx, i) * 10LL + static_cast<int64_t>(offsetMs);
        float noSpeech = whisper_full_get_segment_no_speech_prob(g_ctx, i);
        if (!first) json += ",";
        first = false;
        char numBuf[128];
        snprintf(numBuf, sizeof(numBuf), "{\"t0\":%lld,\"t1\":%lld,\"noSpeech\":%.3f,\"text\":\"",
                 (long long)t0Ms, (long long)t1Ms, noSpeech);
        json += numBuf;
        json += json_escape(text);
        json += "\"}";
    }
    json += "]";
    LOGI("transcribeWindow: n_segments=%d json_len=%zu", n_segments, json.size());
    return env->NewStringUTF(json.c_str());
}

JNIEXPORT void JNICALL
Java_com_noteflowai_app_whisper_WhisperBridge_release(
    JNIEnv *env,
    jobject /* this */) {

    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_ctx) {
        whisper_free(g_ctx);
        g_ctx = nullptr;
    }
}

JNIEXPORT jstring JNICALL
Java_com_noteflowai_app_whisper_WhisperBridge_diagnoseWav(
    JNIEnv *env,
    jobject /* this */,
    jstring audioFilePath) {

    const char* audioPath = env->GetStringUTFChars(audioFilePath, nullptr);

    std::ifstream file(audioPath, std::ios::binary);
    if (!file.is_open()) {
        env->ReleaseStringUTFChars(audioFilePath, audioPath);
        return env->NewStringUTF("ERROR: Cannot open file");
    }

    file.seekg(0, std::ios::end);
    uint32_t fileSize = (uint32_t)file.tellg();
    file.seekg(0, std::ios::beg);

    char header[12];
    file.read(header, 12);
    if (file.gcount() != 12) {
        env->ReleaseStringUTFChars(audioFilePath, audioPath);
        return env->NewStringUTF("ERROR: File too small for RIFF header");
    }

    bool isRiff = (memcmp(header, "RIFF", 4) == 0);
    bool isWave = (memcmp(header + 8, "WAVE", 4) == 0);

    int16_t numChannels = 0;
    uint32_t sampleRate = 0;
    int16_t bitsPerSample = 0;
    uint32_t dataSize = 0;
    bool dataFound = false;

    while (file.good() && !file.eof()) {
        char chunkId[4];
        file.read(chunkId, 4);
        if (file.gcount() != 4) break;

        uint32_t chunkSize = 0;
        file.read(reinterpret_cast<char*>(&chunkSize), 4);
        if (file.gcount() != 4) break;

        if (memcmp(chunkId, "fmt ", 4) == 0) {
            if (chunkSize >= 16) {
                char fmt[16];
                file.read(fmt, 16);
                if (file.gcount() != 16) break;
                numChannels  = *reinterpret_cast<int16_t*>(fmt + 2);
                sampleRate   = *reinterpret_cast<uint32_t*>(fmt + 4);
                bitsPerSample = *reinterpret_cast<int16_t*>(fmt + 14);
                if (chunkSize > 16) file.ignore(chunkSize - 16);
            } else {
                file.ignore(chunkSize);
            }
        } else if (memcmp(chunkId, "data", 4) == 0) {
            dataSize = chunkSize;
            dataFound = true;
            break;
        } else {
            file.ignore(chunkSize);
        }
    }

    std::string diag = "File: " + std::to_string(fileSize) + " bytes\n";
    diag += "RIFF: " + std::string(isRiff ? "yes" : "NO") + "\n";
    diag += "WAVE: " + std::string(isWave ? "yes" : "NO") + "\n";
    diag += "Channels: " + std::to_string(numChannels) + "\n";
    diag += "Sample Rate: " + std::to_string(sampleRate) + " Hz\n";
    diag += "Bits/Sample: " + std::to_string(bitsPerSample) + "\n";
    diag += "Data Chunk: " + std::string(dataFound ? "found" : "NOT FOUND") + "\n";
    diag += "Data Size: " + std::to_string(dataSize) + " bytes\n";

    if (dataFound && dataSize > 0) {
        std::streampos dataPos = file.tellg();
        uint32_t remainingBytes = (dataPos >= 0 && (uint32_t)dataPos < fileSize)
            ? (fileSize - (uint32_t)dataPos) : 0;
        uint32_t safeDataSize = std::min(dataSize, remainingBytes);
        uint32_t numSamples = safeDataSize / 2;
        diag += "Samples: " + std::to_string(numSamples) + "\n";
        float durationSec = (sampleRate > 0) ? ((float)numSamples / sampleRate) : 0.0f;
        diag += "Duration: " + std::to_string(durationSec) + "s\n";

        // Read first few samples to check energy
        std::vector<int16_t> check(std::min(numSamples, (uint32_t)16000));
        if (!check.empty()) {
            file.read(reinterpret_cast<char*>(check.data()), check.size() * 2);
        }
        uint32_t nRead = check.empty() ? 0 : (uint32_t)file.gcount() / 2;

        double sumSq = 0;
        int16_t maxVal = 0;
        for (uint32_t i = 0; i < nRead; ++i) {
            int16_t s = check[i];
            if (s < 0) s = -s;
            if (s > maxVal) maxVal = s;
            sumSq += (double)check[i] * check[i];
        }
        double rms = (nRead > 0) ? sqrt(sumSq / nRead) : 0.0;
        diag += "Max Sample: " + std::to_string(maxVal) + "\n";
        diag += "RMS: " + std::to_string(rms) + "\n";

        // Check first 16 bytes as hex
        file.clear();
        file.seekg(dataPos >= 0 ? dataPos : std::streampos(44), std::ios::beg);
        char pcmCheck[16] = {0};
        file.read(pcmCheck, 16);
        int hexBytes = (int)file.gcount();
        diag += "First PCM hex: ";
        for (int i = 0; i < hexBytes; i++) {
            char buf[4];
            snprintf(buf, sizeof(buf), "%02x", (unsigned char)pcmCheck[i]);
            diag += buf;
            diag += " ";
        }
    }

    env->ReleaseStringUTFChars(audioFilePath, audioPath);
    return env->NewStringUTF(diag.c_str());
}

} // extern "C"
