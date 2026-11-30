// Copyright (c) 2026 Dorset Studios for OpenTalk-authored changes only.
// This file includes code derived from LiveBard; upstream rights and licence are unestablished. See docs/release/third-party-notices.md.
// Derived from LiveBard reference whisper_jni.cpp with multilingual BCP-47 parameterization for OpenTalk.

#include "whisper_jni.h"
#if defined(OPENTALK_HOST_TEST)
#include "jni_compat.h"
#elif __has_include(<jni.h>)
#include <jni.h>
#else
#include "jni_compat.h"
#endif
#include <unistd.h>
#include <fcntl.h>
#include <cerrno>
#include <cctype>
#include <sys/stat.h>
#include <fstream>
#include <sstream>
#include <iomanip>
#include <cmath>
#include <cstring>
#include <algorithm>
#include <unordered_set>

namespace opentalk {

static constexpr uint32_t GGML_FILE_MAGIC_LE = 0x67676d6cU; // "lmgg" in little-endian
static constexpr uint32_t GGUF_FILE_MAGIC_LE = 0x46554747U; // "GGUF"
static constexpr uint64_t MIN_PRODUCTION_MODEL_BYTES = 25ULL * 1024ULL * 1024ULL; // 25 MB (supports tiny-q5_1 & base-q5_1)
static constexpr uint64_t MIN_TEST_MODEL_BYTES = 64ULL * 1024ULL; // 64 KB for unit test fixtures

size_t querySystemPageSize() {
#if defined(_WIN32)
    return 16384;
#else
    long pageSize = sysconf(_SC_PAGESIZE);
    if (pageSize <= 0) {
        return 16384;
    }
    return static_cast<size_t>(pageSize);
#endif
}

std::string mapBcp47ToWhisperLanguage(const std::string& bcp47Code) {
    if (bcp47Code.empty()) {
        return "en";
    }
    std::string trimmed;
    for (unsigned char c : bcp47Code) {
        if (!std::isspace(c)) {
            trimmed.push_back(static_cast<char>(std::tolower(c)));
        }
    }
    if (trimmed.empty()) {
        return "en";
    }
    if (trimmed == "auto") {
        return "auto";
    }

    // Extract primary language subtag before '-' or '_'
    size_t sep = trimmed.find_first_of("-_");
    std::string primary = (sep == std::string::npos) ? trimmed : trimmed.substr(0, sep);

    // Accept full names used by OpenTalk JS worker as well as ISO 639-1 codes
    if (primary == "english") primary = "en";
    else if (primary == "hindi") primary = "hi";
    else if (primary == "telugu") primary = "te";
    else if (primary == "tamil") primary = "ta";
    else if (primary == "bengali") primary = "bn";
    else if (primary == "marathi") primary = "mr";
    else if (primary == "gujarati") primary = "gu";
    else if (primary == "kannada") primary = "kn";
    else if (primary == "malayalam") primary = "ml";
    else if (primary == "urdu") primary = "ur";
    else if (primary == "punjabi") primary = "pa";
    else if (primary == "spanish") primary = "es";
    else if (primary == "french") primary = "fr";
    else if (primary == "german") primary = "de";
    else if (primary == "italian") primary = "it";
    else if (primary == "portuguese") primary = "pt";
    else if (primary == "chinese") primary = "zh";
    else if (primary == "japanese") primary = "ja";
    else if (primary == "korean") primary = "ko";
    else if (primary == "arabic") primary = "ar";
    else if (primary == "russian") primary = "ru";

    static const std::unordered_set<std::string> kSupported = {
        "en", "hi", "te", "ta", "bn", "mr", "gu", "kn", "ml", "ur", "pa",
        "es", "fr", "de", "it", "pt", "zh", "ja", "ko", "ar", "ru"
    };
    if (kSupported.find(primary) == kSupported.end()) {
        return "";
    }
    return primary;
}

WhisperStatus validateGgmlModelFile(
    const std::string& path,
    bool requireProductionSize,
    uint64_t* outFileSizeBytes,
    uint32_t* outMagic
) {
    if (outFileSizeBytes) *outFileSizeBytes = 0;
    if (outMagic) *outMagic = 0;

    std::ifstream file(path, std::ios::binary | std::ios::ate);
    if (!file.is_open()) {
        return WhisperStatus::ERR_MODEL_MISSING;
    }

    std::streampos endPos = file.tellg();
    if (endPos <= 0) {
        return WhisperStatus::ERR_MODEL_TOO_SMALL;
    }

    uint64_t fileSize = static_cast<uint64_t>(endPos);
    if (outFileSizeBytes) *outFileSizeBytes = fileSize;
    if (fileSize < sizeof(uint32_t)) {
        return WhisperStatus::ERR_MODEL_BAD_MAGIC;
    }

    file.seekg(0, std::ios::beg);
    uint32_t magic = 0;
    file.read(reinterpret_cast<char*>(&magic), sizeof(magic));
    if (!file.good()) {
        return WhisperStatus::ERR_MODEL_BAD_MAGIC;
    }
    if (outMagic) *outMagic = magic;

    if (magic != GGML_FILE_MAGIC_LE && magic != GGUF_FILE_MAGIC_LE) {
        return WhisperStatus::ERR_MODEL_BAD_MAGIC;
    }

    uint64_t minRequired = requireProductionSize ? MIN_PRODUCTION_MODEL_BYTES : MIN_TEST_MODEL_BYTES;
    if (fileSize < minRequired) {
        return WhisperStatus::ERR_MODEL_TOO_SMALL;
    }

    return WhisperStatus::OK;
}

WhisperStatus validateGgmlModelBuffer(
    const void* buffer,
    size_t bufferSize,
    bool requireProductionSize,
    uint32_t* outMagic
) {
    if (outMagic) *outMagic = 0;
    if (buffer == nullptr || bufferSize == 0) {
        return WhisperStatus::ERR_MODEL_MISSING;
    }
    if (bufferSize < sizeof(uint32_t)) {
        return WhisperStatus::ERR_MODEL_BAD_MAGIC;
    }
    uint32_t magic = 0;
    std::memcpy(&magic, buffer, sizeof(uint32_t));
    if (outMagic) *outMagic = magic;

    if (magic != GGML_FILE_MAGIC_LE && magic != GGUF_FILE_MAGIC_LE) {
        return WhisperStatus::ERR_MODEL_BAD_MAGIC;
    }

    uint64_t minRequired = requireProductionSize ? MIN_PRODUCTION_MODEL_BYTES : MIN_TEST_MODEL_BYTES;
    if (bufferSize < minRequired) {
        return WhisperStatus::ERR_MODEL_TOO_SMALL;
    }
    return WhisperStatus::OK;
}

static std::string escapeJsonString(const std::string& input) {
    std::ostringstream ss;
    for (unsigned char c : input) {
        switch (c) {
            case '"': ss << "\\\""; break;
            case '\\': ss << "\\\\"; break;
            case '\b': ss << "\\b"; break;
            case '\f': ss << "\\f"; break;
            case '\n': ss << "\\n"; break;
            case '\r': ss << "\\r"; break;
            case '\t': ss << "\\t"; break;
            default:
                if (c < 0x20) {
                    ss << "\\u" << std::hex << std::setw(4) << std::setfill('0') << static_cast<int>(c) << std::dec;
                } else {
                    ss << c;
                }
        }
    }
    return ss.str();
}

std::string serializeTranscriptionOutputToJson(const TranscriptionOutput& output) {
    std::ostringstream ss;
    ss << std::fixed << std::setprecision(4);
    ss << "{";
    ss << "\"status\":" << static_cast<int32_t>(output.status) << ",";
    ss << "\"fullText\":\"" << escapeJsonString(output.fullText) << "\",";
    ss << "\"resolvedLanguage\":\"" << escapeJsonString(output.resolvedLanguage) << "\",";
    ss << "\"overallConfidence\":" << output.overallConfidence << ",";
    ss << "\"inferenceDurationMs\":" << output.inferenceDurationMs << ",";
    ss << "\"errorMessage\":\"" << escapeJsonString(output.errorMessage) << "\",";
    ss << "\"segments\":[";
    for (size_t i = 0; i < output.segments.size(); ++i) {
        if (i > 0) ss << ",";
        const auto& seg = output.segments[i];
        ss << "{";
        ss << "\"index\":" << seg.index << ",";
        ss << "\"startMs\":" << seg.startMs << ",";
        ss << "\"endMs\":" << seg.endMs << ",";
        ss << "\"meanConfidence\":" << seg.meanConfidence << ",";
        ss << "\"text\":\"" << escapeJsonString(seg.text) << "\",";
        ss << "\"tokens\":[";
        for (size_t j = 0; j < seg.tokens.size(); ++j) {
            if (j > 0) ss << ",";
            const auto& tok = seg.tokens[j];
            ss << "{";
            ss << "\"text\":\"" << escapeJsonString(tok.text) << "\",";
            ss << "\"probability\":" << tok.probability << ",";
            ss << "\"t0Ms\":" << tok.t0Ms << ",";
            ss << "\"t1Ms\":" << tok.t1Ms;
            ss << "}";
        }
        ss << "]";
        ss << "}";
    }
    ss << "]";
    ss << "}";
    return ss.str();
}

WhisperContextSession::WhisperContextSession() : ctx_(nullptr) {}

WhisperContextSession::~WhisperContextSession() {
    close();
}

WhisperStatus WhisperContextSession::initFromFile(const std::string& modelPath, bool requireProductionSize) {
    std::lock_guard<std::mutex> lock(inferenceMutex_);
    if (ctx_ != nullptr) {
        whisper_free(ctx_);
        ctx_ = nullptr;
    }

    uint64_t fileBytes = 0;
    uint32_t magic = 0;
    WhisperStatus validation = validateGgmlModelFile(modelPath, requireProductionSize, &fileBytes, &magic);
    if (validation != WhisperStatus::OK) {
        return validation;
    }

    whisper_context_params cparams = whisper_context_default_params();
    cparams.use_gpu = false;
    cparams.flash_attn = false;

    ctx_ = whisper_init_from_file_with_params(modelPath.c_str(), cparams);
    if (ctx_ == nullptr) {
        return WhisperStatus::ERR_INIT_FAILED;
    }
    return WhisperStatus::OK;
}

WhisperStatus WhisperContextSession::initFromBuffer(const void* bufferData, size_t bufferSize, bool requireProductionSize) {
    std::lock_guard<std::mutex> lock(inferenceMutex_);
    if (ctx_ != nullptr) {
        whisper_free(ctx_);
        ctx_ = nullptr;
    }

    uint32_t magic = 0;
    WhisperStatus validation = validateGgmlModelBuffer(bufferData, bufferSize, requireProductionSize, &magic);
    if (validation != WhisperStatus::OK) {
        return validation;
    }

    whisper_context_params cparams = whisper_context_default_params();
    cparams.use_gpu = false;
    cparams.flash_attn = false;

    ctx_ = whisper_init_from_buffer_with_params(const_cast<void*>(bufferData), bufferSize, cparams);
    if (ctx_ == nullptr) {
        return WhisperStatus::ERR_INIT_FAILED;
    }
    return WhisperStatus::OK;
}

bool WhisperContextSession::isMultilingual() const {
    std::lock_guard<std::mutex> lock(inferenceMutex_);
    if (ctx_ == nullptr) {
        return false;
    }
    return whisper_is_multilingual(ctx_) != 0;
}

void WhisperContextSession::close() {
    std::lock_guard<std::mutex> lock(inferenceMutex_);
    if (ctx_ != nullptr) {
        whisper_free(ctx_);
        ctx_ = nullptr;
    }
}

static bool whisperAbortCallback(void* userData) {
    auto* control = static_cast<WhisperJobControl*>(userData);
    if (control == nullptr) {
        return false;
    }
    return control->waitIfPausedOrCheckAbort();
}

static void whisperProgressCallback(
    struct whisper_context* /*ctx*/,
    struct whisper_state* /*state*/,
    int progress,
    void* userData
) {
    auto* control = static_cast<WhisperJobControl*>(userData);
    if (control != nullptr) {
        control->setProgress(progress);
    }
}

TranscriptionOutput WhisperContextSession::transcribePcm(
    const float* pcmSamples,
    size_t sampleCount,
    int32_t numThreads,
    const std::string& languageCode,
    const std::string& initialPrompt,
    WhisperJobControl* jobControl
) {
    std::lock_guard<std::mutex> lock(inferenceMutex_);
    auto startClock = std::chrono::steady_clock::now();
    TranscriptionOutput out{};
    out.status = WhisperStatus::OK;
    out.overallConfidence = 0.0f;
    out.inferenceDurationMs = 0;

    if (ctx_ == nullptr) {
        out.status = WhisperStatus::ERR_INVALID_HANDLE;
        out.errorMessage = "Whisper context is not initialized.";
        return out;
    }
    if (pcmSamples == nullptr || sampleCount == 0) {
        out.status = WhisperStatus::ERR_INVALID_AUDIO;
        out.errorMessage = "Audio PCM buffer is empty.";
        return out;
    }

    std::string mappedLang = mapBcp47ToWhisperLanguage(languageCode);
    if (mappedLang.empty()) {
        out.status = WhisperStatus::ERR_UNSUPPORTED_LANGUAGE;
        out.errorMessage = "Unsupported Whisper language code: " + languageCode;
        return out;
    }

    const bool multilingual = (whisper_is_multilingual(ctx_) != 0);
    if (!multilingual && mappedLang != "en" && mappedLang != "auto") {
        out.status = WhisperStatus::ERR_MODEL_NOT_MULTILINGUAL;
        out.errorMessage = "Loaded GGML model is English-only and cannot transcribe language '" + mappedLang + "'.";
        return out;
    }
    if (!multilingual && mappedLang == "auto") {
        mappedLang = "en";
    }
    out.resolvedLanguage = mappedLang;

    if (jobControl != nullptr) {
        jobControl->setProgress(0);
        if (jobControl->isAborted()) {
            out.status = WhisperStatus::ERR_ABORTED;
            out.errorMessage = "Transcription aborted before start.";
            return out;
        }
    }

    whisper_full_params wparams = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    wparams.language = (mappedLang == "auto") ? nullptr : mappedLang.c_str();
    wparams.detect_language = false;
    wparams.translate = false;
    wparams.no_context = true;
    wparams.suppress_blank = true;
    wparams.suppress_nst = true;
    wparams.no_speech_thold = 0.6f;
    wparams.print_realtime = false;
    wparams.print_progress = false;
    wparams.print_timestamps = false;
    wparams.print_special = false;
    wparams.token_timestamps = true;
    wparams.n_threads = std::max(1, std::min(numThreads, 8));

    if (!initialPrompt.empty()) {
        wparams.initial_prompt = initialPrompt.c_str();
    }

    if (jobControl != nullptr) {
        wparams.abort_callback = whisperAbortCallback;
        wparams.abort_callback_user_data = jobControl;
        wparams.progress_callback = whisperProgressCallback;
        wparams.progress_callback_user_data = jobControl;
    }

    // Early exit for silence handled after obtaining segment count
    // Reject effectively silent PCM before Whisper inference.
    // This prevents the decoder from hallucinating words from digital silence.
    bool hasSignal = false;
    for (size_t i = 0; i < sampleCount; ++i) {
        if (pcmSamples[i] > 1.0e-6f || pcmSamples[i] < -1.0e-6f) {
            hasSignal = true;
            break;
        }
    }

    if (!hasSignal) {
        out.fullText.clear();
        out.segments.clear();
        out.overallConfidence = 0.0f;

        if (jobControl != nullptr) {
            jobControl->setProgress(100);
        }

        return out;
    }

    int rc = whisper_full(ctx_, wparams, pcmSamples, static_cast<int>(sampleCount));
    auto endClock = std::chrono::steady_clock::now();
    out.inferenceDurationMs = std::chrono::duration_cast<std::chrono::milliseconds>(endClock - startClock).count();

    if (jobControl != nullptr && jobControl->isAborted()) {
        out.status = WhisperStatus::ERR_ABORTED;
        out.errorMessage = "Transcription cancelled by user.";
        return out;
    }
    if (rc != 0) {
        out.status = WhisperStatus::ERR_INFERENCE_FAILED;
        out.errorMessage = "whisper_full returned error code " + std::to_string(rc);
        return out;
    }

    const int nSegments = whisper_full_n_segments(ctx_);
    // Early exit for silence: if no segments produced, return empty transcript
    if (nSegments == 0) {
        out.fullText.clear();
        out.overallConfidence = 0.0f;
        if (jobControl != nullptr) {
            jobControl->setProgress(100);
        }
        return out;
    }
    std::ostringstream fullTextStream;
    double totalProbSum = 0.0;
    size_t totalTokenCount = 0;

    for (int i = 0; i < nSegments; ++i) {
        const float noSpeechProb = whisper_full_get_segment_no_speech_prob(ctx_, i);
        if (noSpeechProb >= wparams.no_speech_thold) {
            continue;
        }
        const char* segText = whisper_full_get_segment_text(ctx_, i);
        const int64_t t0 = whisper_full_get_segment_t0(ctx_, i) * 10;
        const int64_t t1 = whisper_full_get_segment_t1(ctx_, i) * 10;

        RecognizedSegment seg{};
        seg.index = i;
        seg.startMs = t0;
        seg.endMs = t1;
        seg.text = segText ? segText : "";

        const int nTokens = whisper_full_n_tokens(ctx_, i);
        double segProbSum = 0.0;
        int validTokens = 0;

        for (int j = 0; j < nTokens; ++j) {
            whisper_token_data tdata = whisper_full_get_token_data(ctx_, i, j);
            const char* tokenStr = whisper_full_get_token_text(ctx_, i, j);
            std::string tokText = tokenStr ? tokenStr : "";
            if (!tokText.empty() && tokText.front() != '[' && tokText.front() != '<') {
                TokenConfidence tc{};
                tc.text = tokText;
                tc.probability = tdata.p;
                tc.t0Ms = tdata.t0 * 10;
                tc.t1Ms = tdata.t1 * 10;
                seg.tokens.push_back(tc);
                segProbSum += tdata.p;
                totalProbSum += tdata.p;
                validTokens++;
                totalTokenCount++;
            }
        }

        seg.meanConfidence = (validTokens > 0)
            ? static_cast<float>(segProbSum / validTokens)
            : 0.0f;

        if (validTokens > 0) {
            out.segments.push_back(seg);
            fullTextStream << seg.text;
        }
    }

    // If no segments were added (e.g., all filtered out as silence), return empty transcript
    if (out.segments.empty()) {
        out.fullText.clear();
        out.overallConfidence = 0.0f;
        if (jobControl != nullptr) {
            jobControl->setProgress(100);
        }
        return out;
    }

    out.fullText = fullTextStream.str();
    // Ensure empty or whitespace-only transcript is represented as empty string
    if (out.fullText.find_first_not_of(" \t\r\n") == std::string::npos) {
        out.fullText.clear();
    }
    out.overallConfidence = (totalTokenCount > 0)
        ? static_cast<float>(totalProbSum / totalTokenCount)
        : 0.0f;

    if (jobControl != nullptr) {
        jobControl->setProgress(100);
    }

    return out;
}

} // namespace opentalk

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeGetSystemPageSize(
    JNIEnv* /*env*/,
    jobject /*thiz*/
) {
    return static_cast<jlong>(opentalk::querySystemPageSize());
}

JNIEXPORT jint JNICALL
Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeValidateModelFile(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring modelPathJ,
    jboolean requireProductionSize
) {
    if (modelPathJ == nullptr) {
        return static_cast<jint>(opentalk::WhisperStatus::ERR_MODEL_MISSING);
    }
    const char* pathChars = env->GetStringUTFChars(modelPathJ, nullptr);
    std::string modelPath(pathChars ? pathChars : "");
    env->ReleaseStringUTFChars(modelPathJ, pathChars);

    uint64_t bytes = 0;
    uint32_t magic = 0;
    auto status = opentalk::validateGgmlModelFile(
        modelPath,
        requireProductionSize == JNI_TRUE,
        &bytes,
        &magic
    );
    return static_cast<jint>(status);
}

JNIEXPORT jlong JNICALL
Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeCreateSession(
    JNIEnv* /*env*/,
    jobject /*thiz*/
) {
    auto* session = new opentalk::WhisperContextSession();
    return reinterpret_cast<jlong>(session);
}

JNIEXPORT jint JNICALL
Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeInitSession(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong sessionHandle,
    jstring modelPathJ,
    jboolean requireProductionSize
) {
    auto* session = reinterpret_cast<opentalk::WhisperContextSession*>(sessionHandle);
    if (session == nullptr) {
        return static_cast<jint>(opentalk::WhisperStatus::ERR_INVALID_HANDLE);
    }
    const char* pathChars = env->GetStringUTFChars(modelPathJ, nullptr);
    std::string modelPath(pathChars ? pathChars : "");
    env->ReleaseStringUTFChars(modelPathJ, pathChars);

    return static_cast<jint>(session->initFromFile(modelPath, requireProductionSize == JNI_TRUE));
}

JNIEXPORT jint JNICALL
Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeInitSessionFromDirectBuffer(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong sessionHandle,
    jobject directByteBuffer,
    jboolean requireProductionSize
) {
    auto* session = reinterpret_cast<opentalk::WhisperContextSession*>(sessionHandle);
    if (session == nullptr || directByteBuffer == nullptr) {
        return static_cast<jint>(opentalk::WhisperStatus::ERR_INVALID_HANDLE);
    }
    void* bufAddr = env->GetDirectBufferAddress(directByteBuffer);
    jlong bufCap = env->GetDirectBufferCapacity(directByteBuffer);
    if (bufAddr == nullptr || bufCap <= 0) {
        return static_cast<jint>(opentalk::WhisperStatus::ERR_MODEL_MISSING);
    }
    return static_cast<jint>(session->initFromBuffer(
        bufAddr,
        static_cast<size_t>(bufCap),
        requireProductionSize == JNI_TRUE
    ));
}

JNIEXPORT jboolean JNICALL
Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeIsMultilingual(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong sessionHandle
) {
    auto* session = reinterpret_cast<opentalk::WhisperContextSession*>(sessionHandle);
    if (session == nullptr) {
        return JNI_FALSE;
    }
    return session->isMultilingual() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeTranscribePcm(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong sessionHandle,
    jfloatArray pcmSamplesJ,
    jint numThreads,
    jstring languageCodeJ,
    jstring initialPromptJ,
    jlong controlHandle
) {
    auto* session = reinterpret_cast<opentalk::WhisperContextSession*>(sessionHandle);
    if (session == nullptr) {
        opentalk::TranscriptionOutput err{};
        err.status = opentalk::WhisperStatus::ERR_INVALID_HANDLE;
        err.errorMessage = "Invalid native session handle.";
        std::string json = opentalk::serializeTranscriptionOutputToJson(err);
        return env->NewStringUTF(json.c_str());
    }
    if (pcmSamplesJ == nullptr) {
        opentalk::TranscriptionOutput err{};
        err.status = opentalk::WhisperStatus::ERR_INVALID_AUDIO;
        err.errorMessage = "Null PCM float array.";
        std::string json = opentalk::serializeTranscriptionOutputToJson(err);
        return env->NewStringUTF(json.c_str());
    }

    jsize sampleCount = env->GetArrayLength(pcmSamplesJ);
    jfloat* pcmPtr = env->GetFloatArrayElements(pcmSamplesJ, nullptr);

    std::string languageCode = "en";
    if (languageCodeJ != nullptr) {
        const char* langChars = env->GetStringUTFChars(languageCodeJ, nullptr);
        if (langChars != nullptr) {
            languageCode.assign(langChars);
        }
        env->ReleaseStringUTFChars(languageCodeJ, langChars);
    }

    std::string initialPrompt;
    if (initialPromptJ != nullptr) {
        const char* promptChars = env->GetStringUTFChars(initialPromptJ, nullptr);
        if (promptChars != nullptr) {
            initialPrompt.assign(promptChars);
        }
        env->ReleaseStringUTFChars(initialPromptJ, promptChars);
    }

    auto* ctrl = reinterpret_cast<opentalk::WhisperJobControl*>(controlHandle);
    opentalk::TranscriptionOutput out = session->transcribePcm(
        pcmPtr,
        static_cast<size_t>(sampleCount > 0 ? sampleCount : 0),
        static_cast<int32_t>(numThreads),
        languageCode,
        initialPrompt,
        ctrl
    );

    if (pcmPtr != nullptr) {
        env->ReleaseFloatArrayElements(pcmSamplesJ, pcmPtr, 0);
    }

    std::string json = opentalk::serializeTranscriptionOutputToJson(out);
    return env->NewStringUTF(json.c_str());
}

JNIEXPORT void JNICALL
Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeDestroySession(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong sessionHandle
) {
    auto* session = reinterpret_cast<opentalk::WhisperContextSession*>(sessionHandle);
    delete session;
}

JNIEXPORT jlong JNICALL
Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeCreateJobControl(
    JNIEnv* /*env*/,
    jobject /*thiz*/
) {
    auto* ctrl = new opentalk::WhisperJobControl();
    return reinterpret_cast<jlong>(ctrl);
}

JNIEXPORT void JNICALL
Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeSetJobPaused(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong controlHandle,
    jboolean paused
) {
    auto* ctrl = reinterpret_cast<opentalk::WhisperJobControl*>(controlHandle);
    if (ctrl != nullptr) {
        ctrl->setPaused(paused == JNI_TRUE);
    }
}

JNIEXPORT void JNICALL
Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeAbortJob(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong controlHandle
) {
    auto* ctrl = reinterpret_cast<opentalk::WhisperJobControl*>(controlHandle);
    if (ctrl != nullptr) {
        ctrl->requestAbort();
    }
}

JNIEXPORT jint JNICALL
Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeGetJobProgress(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong controlHandle
) {
    auto* ctrl = reinterpret_cast<opentalk::WhisperJobControl*>(controlHandle);
    return ctrl != nullptr ? static_cast<jint>(ctrl->getProgress()) : 0;
}

JNIEXPORT void JNICALL
Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeDestroyJobControl(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong controlHandle
) {
    auto* ctrl = reinterpret_cast<opentalk::WhisperJobControl*>(controlHandle);
    delete ctrl;
}

} // extern "C"
