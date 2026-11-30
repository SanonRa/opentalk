// Copyright (c) 2026 Dorset Studios for OpenTalk-authored changes only.
// This file includes code derived from LiveBard; upstream rights and licence are unestablished. See docs/release/third-party-notices.md.
// Derived from LiveBard reference whisper_jni.h with multilingual language parameterization for OpenTalk.

#ifndef OPENTALK_WHISPER_JNI_H
#define OPENTALK_WHISPER_JNI_H

#include <cstdint>
#include <cstddef>
#include <string>
#include <vector>
#include <atomic>
#include <mutex>
#include <condition_variable>
#include <chrono>
#include "whisper.h"

namespace opentalk {

enum class WhisperStatus : int32_t {
    OK = 0,
    ERR_MODEL_MISSING = -1,
    ERR_MODEL_TOO_SMALL = -2,
    ERR_MODEL_BAD_MAGIC = -3,
    ERR_INIT_FAILED = -4,
    ERR_INVALID_HANDLE = -5,
    ERR_INVALID_AUDIO = -6,
    ERR_ABORTED = -7,
    ERR_INFERENCE_FAILED = -8,
    ERR_UNSUPPORTED_LANGUAGE = -9,
    ERR_MODEL_NOT_MULTILINGUAL = -10
};

struct TokenConfidence {
    std::string text;
    float probability;
    int64_t t0Ms;
    int64_t t1Ms;
};

struct RecognizedSegment {
    int32_t index;
    int64_t startMs;
    int64_t endMs;
    std::string text;
    float meanConfidence;
    std::vector<TokenConfidence> tokens;
};

struct TranscriptionOutput {
    WhisperStatus status;
    std::string fullText;
    std::string resolvedLanguage;
    float overallConfidence;
    std::vector<RecognizedSegment> segments;
    std::string errorMessage;
    int64_t inferenceDurationMs;
};

class WhisperJobControl {
public:
    WhisperJobControl() : abortRequested_(false), paused_(false), progressPercent_(0) {}

    void requestAbort() {
        {
            std::lock_guard<std::mutex> lock(mutex_);
            abortRequested_.store(true, std::memory_order_release);
            paused_.store(false, std::memory_order_release);
        }
        cv_.notify_all();
    }

    void setPaused(bool paused) {
        {
            std::lock_guard<std::mutex> lock(mutex_);
            paused_.store(paused, std::memory_order_release);
        }
        if (!paused) {
            cv_.notify_all();
        }
    }

    bool waitIfPausedOrCheckAbort() {
        std::unique_lock<std::mutex> lock(mutex_);
        while (paused_.load(std::memory_order_acquire) && !abortRequested_.load(std::memory_order_acquire)) {
            cv_.wait_for(lock, std::chrono::milliseconds(50));
        }
        return abortRequested_.load(std::memory_order_acquire);
    }

    bool isAborted() const {
        return abortRequested_.load(std::memory_order_acquire);
    }

    bool isPaused() const {
        return paused_.load(std::memory_order_acquire);
    }

    void setProgress(int32_t pct) {
        if (pct < 0) pct = 0;
        if (pct > 100) pct = 100;
        progressPercent_.store(pct, std::memory_order_release);
    }

    int32_t getProgress() const {
        return progressPercent_.load(std::memory_order_acquire);
    }

    void reset() {
        std::lock_guard<std::mutex> lock(mutex_);
        abortRequested_.store(false, std::memory_order_release);
        paused_.store(false, std::memory_order_release);
        progressPercent_.store(0, std::memory_order_release);
    }

private:
    std::atomic<bool> abortRequested_;
    std::atomic<bool> paused_;
    std::atomic<int32_t> progressPercent_;
    mutable std::mutex mutex_;
    std::condition_variable cv_;
};

size_t querySystemPageSize();

/**
 * Maps a BCP-47 UI language code (e.g. "en-IN", "hi-IN", "te-IN", "ta-IN", "kn-IN", "mr-IN", "bn-IN")
 * to its ISO 639-1 Whisper language code (e.g. "en", "hi", "te", "ta", "kn", "mr", "bn", "auto").
 * Returns empty string if unsupported.
 */
std::string mapBcp47ToWhisperLanguage(const std::string& bcp47Code);

WhisperStatus validateGgmlModelFile(
    const std::string& path,
    bool requireProductionSize,
    uint64_t* outFileSizeBytes,
    uint32_t* outMagic
);

WhisperStatus validateGgmlModelBuffer(
    const void* buffer,
    size_t bufferSize,
    bool requireProductionSize,
    uint32_t* outMagic
);

std::string serializeTranscriptionOutputToJson(const TranscriptionOutput& output);

class WhisperContextSession {
public:
    WhisperContextSession();
    ~WhisperContextSession();

    WhisperContextSession(const WhisperContextSession&) = delete;
    WhisperContextSession& operator=(const WhisperContextSession&) = delete;

    WhisperStatus initFromFile(const std::string& modelPath, bool requireProductionSize);
    WhisperStatus initFromBuffer(const void* bufferData, size_t bufferSize, bool requireProductionSize);
    bool isInitialized() const { return ctx_ != nullptr; }
    bool isMultilingual() const;

    TranscriptionOutput transcribePcm(
        const float* pcmSamples,
        size_t sampleCount,
        int32_t numThreads,
        const std::string& languageCode,
        const std::string& initialPrompt,
        WhisperJobControl* jobControl
    );

    void close();

private:
    whisper_context* ctx_;
    mutable std::mutex inferenceMutex_;
};

} // namespace opentalk

#endif // OPENTALK_WHISPER_JNI_H
