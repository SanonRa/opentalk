// Copyright (c) 2026. All rights reserved.
// OpenTalk Stage 1 Native Android Whisper Regression & Golden-Audio Verification Suite.

#include "whisper_jni.h"
#if defined(OPENTALK_HOST_TEST)
#include "jni_compat.h"
#elif __has_include(<jni.h>)
#include <jni.h>
#else
#include "jni_compat.h"
#endif
#include <sys/resource.h>
#include <algorithm>
#include <atomic>
#include <cctype>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <iostream>
#include <sstream>
#include <string>
#include <thread>
#include <vector>

using namespace opentalk;

extern "C" {
JNIEXPORT jlong JNICALL Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeGetSystemPageSize(JNIEnv*, jobject);
JNIEXPORT jint JNICALL Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeValidateModelFile(JNIEnv*, jobject, jstring, jboolean);
JNIEXPORT jlong JNICALL Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeCreateSession(JNIEnv*, jobject);
JNIEXPORT jint JNICALL Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeInitSession(JNIEnv*, jobject, jlong, jstring, jboolean);
JNIEXPORT jboolean JNICALL Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeIsMultilingual(JNIEnv*, jobject, jlong);
JNIEXPORT jstring JNICALL Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeTranscribePcm(JNIEnv*, jobject, jlong, jfloatArray, jint, jstring, jstring, jlong);
JNIEXPORT void JNICALL Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeDestroySession(JNIEnv*, jobject, jlong);
JNIEXPORT jlong JNICALL Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeCreateJobControl(JNIEnv*, jobject);
JNIEXPORT void JNICALL Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeAbortJob(JNIEnv*, jobject, jlong);
JNIEXPORT jint JNICALL Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeGetJobProgress(JNIEnv*, jobject, jlong);
JNIEXPORT void JNICALL Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeDestroyJobControl(JNIEnv*, jobject, jlong);
}

#define REQUIRE_TRUE(cond, msg) \
    do { \
        if (!(cond)) { \
            std::cerr << "[FAIL] " << (msg) << " (" << __FILE__ << ":" << __LINE__ << ")\n"; \
            std::exit(1); \
        } \
    } while (0)

namespace {

constexpr double kPi = 3.14159265358979323846;

bool loadWav16kMonoInt16(const std::string& path, std::vector<int16_t>& outPcm) {
    std::ifstream f(path, std::ios::binary);
    if (!f.is_open()) return false;
    char riff[4];
    f.read(riff, 4);
    if (std::strncmp(riff, "RIFF", 4) != 0) return false;
    f.seekg(12, std::ios::beg);
    while (f.good()) {
        char chunkId[4];
        uint32_t chunkSize = 0;
        if (!f.read(chunkId, 4)) break;
        if (!f.read(reinterpret_cast<char*>(&chunkSize), 4)) break;
        if (std::strncmp(chunkId, "data", 4) == 0) {
            size_t count = chunkSize / sizeof(int16_t);
            outPcm.resize(count);
            f.read(reinterpret_cast<char*>(outPcm.data()), count * sizeof(int16_t));
            return !outPcm.empty();
        }
        f.seekg(chunkSize + (chunkSize % 2), std::ios::cur);
    }
    return false;
}

std::vector<float> pcm16ToFloat(const std::vector<int16_t>& pcm16) {
    std::vector<float> out(pcm16.size());
    for (size_t i = 0; i < pcm16.size(); ++i) {
        out[i] = std::clamp(static_cast<float>(pcm16[i]) / 32768.0f, -1.0f, 1.0f);
    }
    return out;
}

std::vector<std::string> normalizeWords(const std::string& text) {
    std::vector<std::string> words;
    std::string cur;
    for (unsigned char c : text) {
        if (std::isalnum(c)) {
            cur.push_back(static_cast<char>(std::tolower(c)));
        } else if (!cur.empty()) {
            words.push_back(cur);
            cur.clear();
        }
    }
    if (!cur.empty()) words.push_back(cur);
    return words;
}

double computeNormalizedWer(const std::string& refText, const std::string& hypText) {
    auto ref = normalizeWords(refText);
    auto hyp = normalizeWords(hypText);
    if (ref.empty()) return hyp.empty() ? 0.0 : 1.0;
    const size_t n = ref.size(), m = hyp.size();
    std::vector<std::vector<size_t>> dp(n + 1, std::vector<size_t>(m + 1, 0));
    for (size_t i = 0; i <= n; ++i) dp[i][0] = i;
    for (size_t j = 0; j <= m; ++j) dp[0][j] = j;
    for (size_t i = 1; i <= n; ++i) {
        for (size_t j = 1; j <= m; ++j) {
            size_t cost = (ref[i - 1] == hyp[j - 1]) ? 0 : 1;
            dp[i][j] = std::min({dp[i - 1][j] + 1, dp[i][j - 1] + 1, dp[i - 1][j - 1] + cost});
        }
    }
    return static_cast<double>(dp[n][m]) / static_cast<double>(n);
}

std::string extractJsonStringField(const std::string& json, const std::string& key) {
    std::string needle = "\"" + key + "\":\"";
    size_t pos = json.find(needle);
    if (pos == std::string::npos) return "";
    pos += needle.size();
    std::string out;
    bool esc = false;
    for (size_t i = pos; i < json.size(); ++i) {
        char c = json[i];
        if (esc) {
            out.push_back(c);
            esc = false;
        } else if (c == '\\') {
            esc = true;
        } else if (c == '"') {
            break;
        } else {
            out.push_back(c);
        }
    }
    return out;
}

// Mirror of VadUtteranceSegmenter.java for host verification
class HostVadSegmenter {
public:
    HostVadSegmenter(double onsetDbfs = -40.0, int trailingMs = 700, int minMs = 400, int maxMs = 15000, int preRollMs = 250)
        : onsetDbfs_(onsetDbfs),
          trailingSamples_(16 * trailingMs),
          minSamples_(16 * minMs),
          maxSamples_(16 * maxMs),
          preRollCap_(16 * preRollMs) {}

    static double rmsDbfs(const int16_t* data, size_t n) {
        if (n == 0) return -120.0;
        double sumSq = 0.0;
        for (size_t i = 0; i < n; ++i) {
            double v = static_cast<double>(data[i]) / 32768.0;
            sumSq += v * v;
        }
        double rms = std::sqrt(sumSq / static_cast<double>(n));
        return rms <= 1e-6 ? -120.0 : 20.0 * std::log10(rms);
    }

    void processFrame(const int16_t* data, size_t n) {
        if (n == 0) return;
        bool speech = rmsDbfs(data, n) >= onsetDbfs_;
        if (!inSpeech_) {
            if (speech) {
                inSpeech_ = true;
                silenceSamples_ = 0;
                active_.assign(preRoll_.begin(), preRoll_.end());
                preRoll_.clear();
                active_.insert(active_.end(), data, data + n);
            } else {
                preRoll_.insert(preRoll_.end(), data, data + n);
                if (preRoll_.size() > preRollCap_) {
                    preRoll_.erase(preRoll_.begin(), preRoll_.begin() + (preRoll_.size() - preRollCap_));
                }
            }
            return;
        }
        active_.insert(active_.end(), data, data + n);
        if (speech) silenceSamples_ = 0;
        else silenceSamples_ += n;

        if (active_.size() >= maxSamples_ || silenceSamples_ >= trailingSamples_) {
            emit();
        }
    }

    void flush() {
        if (inSpeech_ && active_.size() >= minSamples_) emit();
        else { inSpeech_ = false; active_.clear(); silenceSamples_ = 0; }
    }

    std::vector<std::vector<float>> utterances;

private:
    void emit() {
        inSpeech_ = false;
        silenceSamples_ = 0;
        if (active_.size() >= minSamples_) {
            utterances.push_back(pcm16ToFloat(active_));
        }
        active_.clear();
    }

    double onsetDbfs_;
    size_t trailingSamples_, minSamples_, maxSamples_, preRollCap_;
    bool inSpeech_ = false;
    size_t silenceSamples_ = 0;
    std::vector<int16_t> preRoll_, active_;
};

} // namespace

int main(int argc, char** argv) {
    if (argc == 3 && std::string(argv[1]) == "--verify-multilingual") {
        JNIEnv env;
        jstring mp = env.NewStringUTF(argv[2]);
        jlong sess = Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeCreateSession(&env, nullptr);
        jint rc = Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeInitSession(&env, nullptr, sess, mp, JNI_TRUE);
        if (rc != 0) {
            std::cerr << "[FAIL] nativeInitSession failed with code " << rc << "\n";
            Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeDestroySession(&env, nullptr, sess);
            std::free(reinterpret_cast<void*>(mp));
            return 2;
        }
        jboolean multi = Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeIsMultilingual(&env, nullptr, sess);
        Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeDestroySession(&env, nullptr, sess);
        std::free(reinterpret_cast<void*>(mp));
        if (multi != JNI_TRUE) {
            std::cerr << "[FAIL] Model is NOT multilingual (whisper_is_multilingual == 0). Refusing English-only model.\n";
            return 3;
        }
        std::cout << "[PASS] Verified multilingual GGML model via whisper.cpp.\n";
        return 0;
    }
    if (argc == 4 && std::string(argv[1]) == "--benchmark") {
        // Dedicated benchmark mode (Stage 1.4.3):
        // Returns exit code 0 whenever model loading, fixture loading, and inference execute cleanly
        // and emit valid BENCHMARK_METRICS (regardless of whether WER/latency/RSS meets production thresholds).
        // Returns nonzero ONLY on execution failure (load error, invalid fixture, or inference failure).
        const std::string bModelPath = argv[2];
        const std::string bJfkPath = argv[3];

        std::vector<int16_t> jfkPcm16;
        if (!loadWav16kMonoInt16(bJfkPath, jfkPcm16) || jfkPcm16.size() != 176000) {
            std::cerr << "[FAIL] Invalid or missing 16 kHz mono jfk.wav fixture: " << bJfkPath << "\n";
            return 2;
        }

        JNIEnv env;
        jstring mp = env.NewStringUTF(bModelPath.c_str());
        jlong sess = Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeCreateSession(&env, nullptr);
        if (sess == 0) {
            std::cerr << "[FAIL] nativeCreateSession returned 0\n";
            std::free(reinterpret_cast<void*>(mp));
            return 2;
        }
        jint rc = Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeInitSession(&env, nullptr, sess, mp, JNI_TRUE);
        if (rc != 0) {
            std::cerr << "[FAIL] nativeInitSession failed with code " << rc << "\n";
            Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeDestroySession(&env, nullptr, sess);
            std::free(reinterpret_cast<void*>(mp));
            return 2;
        }
        jboolean isMulti = Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeIsMultilingual(&env, nullptr, sess);
        int32_t hwThreads = static_cast<int32_t>(std::max(2u, std::min(4u, std::thread::hardware_concurrency())));

        HostVadSegmenter vad;
        for (size_t off = 0; off < jfkPcm16.size(); off += 800) {
            vad.processFrame(jfkPcm16.data() + off, std::min<size_t>(800, jfkPcm16.size() - off));
        }
        vad.flush();
        if (vad.utterances.empty()) {
            std::cerr << "[FAIL] VAD produced 0 utterances for fixture: " << bJfkPath << "\n";
            Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeDestroySession(&env, nullptr, sess);
            std::free(reinterpret_cast<void*>(mp));
            return 4;
        }

        std::string combined;
        int64_t totalLatencyMs = 0;
        jstring enJ = env.NewStringUTF("en-IN");
        for (const auto& utt : vad.utterances) {
            jlong ctrl = Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeCreateJobControl(&env, nullptr);
            HostFloatArray arr{}; arr.data = const_cast<float*>(utt.data()); arr.length = static_cast<jsize>(utt.size());
            auto t0 = std::chrono::steady_clock::now();
            jstring resJ = Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeTranscribePcm(&env, nullptr, sess, &arr, hwThreads, enJ, nullptr, ctrl);
            auto t1 = std::chrono::steady_clock::now();
            totalLatencyMs += std::chrono::duration_cast<std::chrono::milliseconds>(t1 - t0).count();
            std::string resStr(reinterpret_cast<const char*>(resJ));
            Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeDestroyJobControl(&env, nullptr, ctrl);
            std::free(reinterpret_cast<void*>(resJ));
            if (resStr.find("\"status\":0") == std::string::npos) {
                std::cerr << "[FAIL] Native inference failed during benchmark: " << resStr << "\n";
                std::free(reinterpret_cast<void*>(enJ));
                Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeDestroySession(&env, nullptr, sess);
                std::free(reinterpret_cast<void*>(mp));
                return 4;
            }
            std::string piece = extractJsonStringField(resStr, "fullText");
            if (!combined.empty() && !piece.empty()) combined += " ";
            combined += piece;
        }
        std::free(reinterpret_cast<void*>(enJ));
        Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeDestroySession(&env, nullptr, sess);
        std::free(reinterpret_cast<void*>(mp));

        const std::string refJfk = "And so my fellow Americans, ask not what your country can do for you, ask what you can do for your country.";
        double wer = computeNormalizedWer(refJfk, combined);
        struct rusage ru{};
        getrusage(RUSAGE_SELF, &ru);
        double peakRssMb = ru.ru_maxrss / 1024.0;
        std::cout << "BENCHMARK_METRICS: utterances=" << vad.utterances.size()
                  << " latency_ms=" << totalLatencyMs
                  << " peak_rss_mb=" << peakRssMb
                  << " wer=" << wer
                  << " multilingual=" << (isMulti == JNI_TRUE ? "true" : "false") << "\n";
        std::cout << "       Transcript: \"" << combined << "\"\n";
        return 0;
    }
    if (argc < 3) {
        std::cerr << "Usage: " << argv[0] << " <ggml-model.bin> <jfk.wav> [real_two_speaker_dialog.wav]\n";
        std::cerr << "   or: " << argv[0] << " --verify-multilingual <ggml-model.bin>\n";
        std::cerr << "   or: " << argv[0] << " --benchmark <ggml-model.bin> <jfk.wav>\n";
        return 1;
    }
    const std::string modelPath = argv[1];
    const std::string jfkPath = argv[2];
    const std::string dialogPath = (argc >= 4) ? argv[3] : "";

    std::cout << "=== OpenTalk Stage 1 Native Android Whisper Regression Suite ===\n";

    // 1. Language code BCP-47 mapping checks
    REQUIRE_TRUE(mapBcp47ToWhisperLanguage("en-IN") == "en", "en-IN -> en");
    REQUIRE_TRUE(mapBcp47ToWhisperLanguage("en-US") == "en", "en-US -> en");
    REQUIRE_TRUE(mapBcp47ToWhisperLanguage("hi-IN") == "hi", "hi-IN -> hi");
    REQUIRE_TRUE(mapBcp47ToWhisperLanguage("te-IN") == "te", "te-IN -> te");
    REQUIRE_TRUE(mapBcp47ToWhisperLanguage("ta-IN") == "ta", "ta-IN -> ta");
    REQUIRE_TRUE(mapBcp47ToWhisperLanguage("kn-IN") == "kn", "kn-IN -> kn");
    REQUIRE_TRUE(mapBcp47ToWhisperLanguage("mr-IN") == "mr", "mr-IN -> mr");
    REQUIRE_TRUE(mapBcp47ToWhisperLanguage("bn-IN") == "bn", "bn-IN -> bn");
    REQUIRE_TRUE(mapBcp47ToWhisperLanguage("auto") == "auto", "auto -> auto");
    REQUIRE_TRUE(mapBcp47ToWhisperLanguage("xx-ZZ").empty(), "unsupported language rejected");
    std::cout << "[PASS] Test 1: BCP-47 to Whisper language-code mapping verified (en/hi/te/ta/kn/mr/bn/auto/reject).\n";

    // 2. Native model validation failure modes (missing / bad magic / too small)
    JNIEnv env;
    jstring missingJ = env.NewStringUTF("/tmp/nonexistent_opentalk_model.bin");
    REQUIRE_TRUE(Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeValidateModelFile(&env, nullptr, missingJ, JNI_TRUE) == -1,
                 "Missing model must return ERR_MODEL_MISSING (-1)");
    {
        std::ofstream bad("/tmp/bad_magic_opentalk.bin", std::ios::binary);
        bad << "NOT_GGML_HEADER";
    }
    jstring badJ = env.NewStringUTF("/tmp/bad_magic_opentalk.bin");
    REQUIRE_TRUE(Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeValidateModelFile(&env, nullptr, badJ, JNI_TRUE) == -3,
                 "Bad magic must return ERR_MODEL_BAD_MAGIC (-3)");
    std::remove("/tmp/bad_magic_opentalk.bin");
    std::cout << "[PASS] Test 2: Fail-closed model validation (missing=-1, bad_magic=-3) verified.\n";

    // 3. VAD segmentation tests: silence rejection, onset/trailing finalization, max utterance cap, multi-utterance
    {
        HostVadSegmenter vadSil;
        std::vector<int16_t> silence3s(48000, 0);
        for (size_t off = 0; off < silence3s.size(); off += 800) {
            vadSil.processFrame(silence3s.data() + off, 800);
        }
        vadSil.flush();
        REQUIRE_TRUE(vadSil.utterances.empty(), "Pure silence must emit 0 VAD utterances");

        // Two sequential utterances separated by 1.0s silence
        HostVadSegmenter vadMulti;
        std::vector<int16_t> speech1s(16000);
        for (size_t i = 0; i < speech1s.size(); ++i) {
            speech1s[i] = static_cast<int16_t>(10000.0 * std::sin(2.0 * kPi * 440.0 * i / 16000.0));
        }
        std::vector<int16_t> sil1s(16000, 0);
        auto feed = [&](const std::vector<int16_t>& buf) {
            for (size_t off = 0; off < buf.size(); off += 800) {
                vadMulti.processFrame(buf.data() + off, std::min<size_t>(800, buf.size() - off));
            }
        };
        feed(sil1s); feed(speech1s); feed(sil1s); feed(speech1s); feed(sil1s);
        vadMulti.flush();
        REQUIRE_TRUE(vadMulti.utterances.size() == 2, "Two sequential utterances must produce 2 VAD segments");

        // Max utterance cap (18s continuous speech -> capped at 15s)
        HostVadSegmenter vadMax;
        std::vector<int16_t> longSpeech(18 * 16000);
        for (size_t i = 0; i < longSpeech.size(); ++i) {
            longSpeech[i] = static_cast<int16_t>(10000.0 * std::sin(2.0 * kPi * 300.0 * i / 16000.0));
        }
        for (size_t off = 0; off < longSpeech.size(); off += 800) {
            vadMax.processFrame(longSpeech.data() + off, 800);
        }
        vadMax.flush();
        REQUIRE_TRUE(vadMax.utterances.size() >= 2, "18s continuous speech must split at 15s max utterance cap");
        REQUIRE_TRUE(vadMax.utterances[0].size() <= 15 * 16000 + 800, "First utterance respects 15s cap");
    }
    std::cout << "[PASS] Test 3: VAD silence rejection, 2-utterance segmentation, and 15s max-duration cap verified.\n";

    // 4. Initialize native Whisper session via exported OpenTalk JNI symbols
    jlong pageSize = Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeGetSystemPageSize(&env, nullptr);
    REQUIRE_TRUE(pageSize >= 4096, "System page size valid");

    jstring modelPathJ = env.NewStringUTF(modelPath.c_str());
    jlong session = Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeCreateSession(&env, nullptr);
    REQUIRE_TRUE(session != 0, "nativeCreateSession returned non-zero");
    jint initRc = Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeInitSession(&env, nullptr, session, modelPathJ, JNI_TRUE);
    REQUIRE_TRUE(initRc == 0, "nativeInitSession succeeded");
    jboolean isMulti = Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeIsMultilingual(&env, nullptr, session);
    std::cout << "[INFO] Loaded model: " << modelPath << " (multilingual=" << (isMulti == JNI_TRUE ? "true" : "false") << ")\n";

    int32_t hwThreads = static_cast<int32_t>(std::max(2u, std::min(4u, std::thread::hardware_concurrency())));

    // 5. Verify English-only model fails closed on non-English language request (if fixture is .en)
    if (isMulti == JNI_FALSE) {
        std::vector<float> dummyPcm(16000, 0.0f);
        HostFloatArray arr{}; arr.data = dummyPcm.data(); arr.length = static_cast<jsize>(dummyPcm.size());
        jstring hiJ = env.NewStringUTF("hi-IN");
        jstring resJ = Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeTranscribePcm(&env, nullptr, session, &arr, hwThreads, hiJ, nullptr, 0);
        std::string resStr(reinterpret_cast<const char*>(resJ));
        REQUIRE_TRUE(resStr.find("\"status\":-10") != std::string::npos, "English-only model must return ERR_MODEL_NOT_MULTILINGUAL (-10) for hi-IN");
        std::free(reinterpret_cast<void*>(hiJ));
        std::free(reinterpret_cast<void*>(resJ));
        std::cout << "[PASS] Test 4: Fail-closed ERR_MODEL_NOT_MULTILINGUAL (-10) verified for hi-IN on English-only fixture.\n";
    }

    // 6. Direct silence inference must produce zero fabricated transcript
    {
        std::vector<float> sil(3 * 16000, 0.0f);
        HostFloatArray arr{}; arr.data = sil.data(); arr.length = static_cast<jsize>(sil.size());
        jstring enJ = env.NewStringUTF("en-IN");
        jstring resJ = Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeTranscribePcm(&env, nullptr, session, &arr, hwThreads, enJ, nullptr, 0);
        std::string resStr(reinterpret_cast<const char*>(resJ));
        std::string txt = extractJsonStringField(resStr, "fullText");
        REQUIRE_TRUE(resStr.find("\"status\":0") != std::string::npos, "Silence inference returns status 0");
        REQUIRE_TRUE(normalizeWords(txt).empty(), "Silence must produce zero fabricated transcript words");
        std::free(reinterpret_cast<void*>(enJ));
        std::free(reinterpret_cast<void*>(resJ));
        std::cout << "[PASS] Test 5: 3.0s pure silence produced 0 fabricated words.\n";
    }

    // 7. Golden audio: samples/jfk.wav via 50ms frame replay -> VAD -> JNI nativeTranscribePcm
    {
        std::vector<int16_t> jfkPcm16;
        REQUIRE_TRUE(loadWav16kMonoInt16(jfkPath, jfkPcm16), "Loaded samples/jfk.wav");
        REQUIRE_TRUE(jfkPcm16.size() == 176000, "jfk.wav is 176,000 samples (11.0s)");

        HostVadSegmenter vad;
        for (size_t off = 0; off < jfkPcm16.size(); off += 800) {
            vad.processFrame(jfkPcm16.data() + off, std::min<size_t>(800, jfkPcm16.size() - off));
        }
        vad.flush();
        REQUIRE_TRUE(!vad.utterances.empty(), "VAD segmented jfk.wav into at least 1 utterance");

        std::string combined;
        int64_t totalLatencyMs = 0;
        jstring enJ = env.NewStringUTF("en-IN");
        for (const auto& utt : vad.utterances) {
            jlong ctrl = Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeCreateJobControl(&env, nullptr);
            HostFloatArray arr{}; arr.data = const_cast<float*>(utt.data()); arr.length = static_cast<jsize>(utt.size());
            auto t0 = std::chrono::steady_clock::now();
            jstring resJ = Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeTranscribePcm(&env, nullptr, session, &arr, hwThreads, enJ, nullptr, ctrl);
            auto t1 = std::chrono::steady_clock::now();
            totalLatencyMs += std::chrono::duration_cast<std::chrono::milliseconds>(t1 - t0).count();
            std::string resStr(reinterpret_cast<const char*>(resJ));
            REQUIRE_TRUE(resStr.find("\"status\":0") != std::string::npos, "jfk.wav utterance inference status == 0");
            std::string piece = extractJsonStringField(resStr, "fullText");
            if (!combined.empty() && !piece.empty()) combined += " ";
            combined += piece;
            Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeDestroyJobControl(&env, nullptr, ctrl);
            std::free(reinterpret_cast<void*>(resJ));
        }
        std::free(reinterpret_cast<void*>(enJ));

        const std::string refJfk = "And so my fellow Americans, ask not what your country can do for you, ask what you can do for your country.";
        double wer = computeNormalizedWer(refJfk, combined);
        struct rusage ru{};
        getrusage(RUSAGE_SELF, &ru);
        double peakRssMb = ru.ru_maxrss / 1024.0;
        std::cout << "BENCHMARK_METRICS: utterances=" << vad.utterances.size()
                  << " latency_ms=" << totalLatencyMs
                  << " peak_rss_mb=" << peakRssMb
                  << " wer=" << wer
                  << " multilingual=" << (isMulti == JNI_TRUE ? "true" : "false") << "\n";
        std::cout << "       Transcript: \"" << combined << "\"\n";
        REQUIRE_TRUE(wer <= 0.15, "Normalized WER on jfk.wav must be <= 0.15");
        std::cout << "[PASS] Test 6 (jfk.wav 50ms->VAD->JNI): utterances=" << vad.utterances.size()
                  << ", latency=" << totalLatencyMs << " ms, peakRSS=" << peakRssMb << " MB, WER=" << wer << "\n";
    }

    // 8. Optional fixture: samples/real_two_speaker_dialog.wav (transcription only; no diarization claim)
    if (!dialogPath.empty()) {
        std::vector<int16_t> dlgPcm16;
        REQUIRE_TRUE(loadWav16kMonoInt16(dialogPath, dlgPcm16), "Loaded samples/real_two_speaker_dialog.wav");
        auto dlgF32 = pcm16ToFloat(dlgPcm16);
        HostFloatArray arr{}; arr.data = dlgF32.data(); arr.length = static_cast<jsize>(dlgF32.size());
        jstring enJ = env.NewStringUTF("en-US");
        jstring resJ = Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeTranscribePcm(&env, nullptr, session, &arr, hwThreads, enJ, nullptr, 0);
        std::string resStr(reinterpret_cast<const char*>(resJ));
        std::string txt = extractJsonStringField(resStr, "fullText");
        REQUIRE_TRUE(resStr.find("\"status\":0") != std::string::npos && !normalizeWords(txt).empty(), "real_two_speaker_dialog.wav transcribed non-empty");
        std::cout << "[PASS] Test 7 (real_two_speaker_dialog.wav): \"" << txt << "\"\n";
        std::free(reinterpret_cast<void*>(enJ));
        std::free(reinterpret_cast<void*>(resJ));
    } else {
        std::cout << "[SKIP] Test 7: optional dialog WAV not provided.\n";
    }

    // 9. Mid-inference cancellation & cleanup
    {
        std::vector<int16_t> jfkPcm16;
        loadWav16kMonoInt16(jfkPath, jfkPcm16);
        auto jfkF32 = pcm16ToFloat(jfkPcm16);
        HostFloatArray arr{}; arr.data = jfkF32.data(); arr.length = static_cast<jsize>(jfkF32.size());
        jlong abortCtrl = Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeCreateJobControl(&env, nullptr);
        jstring enJ = env.NewStringUTF("en-IN");
        std::thread aborter([&]() {
            std::this_thread::sleep_for(std::chrono::milliseconds(100));
            Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeAbortJob(&env, nullptr, abortCtrl);
        });
        jstring resJ = Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeTranscribePcm(&env, nullptr, session, &arr, hwThreads, enJ, nullptr, abortCtrl);
        aborter.join();
        std::string resStr(reinterpret_cast<const char*>(resJ));
        REQUIRE_TRUE(resStr.find("\"status\":-7") != std::string::npos, "Mid-inference abort must return status:-7 (ERR_ABORTED)");
        Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeDestroyJobControl(&env, nullptr, abortCtrl);
        std::free(reinterpret_cast<void*>(enJ));
        std::free(reinterpret_cast<void*>(resJ));
        std::cout << "[PASS] Test 8: Mid-inference nativeAbortJob returned status:-7 (ERR_ABORTED).\n";
    }

    Java_com_dorsetstudios_opentalk_whisper_WhisperNativeBridge_nativeDestroySession(&env, nullptr, session);
    std::free(reinterpret_cast<void*>(missingJ));
    std::free(reinterpret_cast<void*>(badJ));
    std::free(reinterpret_cast<void*>(modelPathJ));

    std::cout << "=== ALL OPENTALK STAGE 1 NATIVE ASR REGRESSION TESTS PASSED ===\n";
    return 0;
}
