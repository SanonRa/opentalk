package com.dorsetstudios.opentalk;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import androidx.core.content.ContextCompat;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;
import java.util.ArrayList;

@CapacitorPlugin(
    name = "SpeechRecognition",
    permissions = {
        @Permission(
            strings = { Manifest.permission.RECORD_AUDIO },
            alias = "speechRecognition"
        )
    }
)
public class SpeechRecognitionPlugin extends Plugin {
    private static final long BASE_RESTART_DELAY_MS = 250L;
    private static final long MAX_RESTART_DELAY_MS = 4000L;
    private static final int MAX_CONSECUTIVE_RESTARTS = 5;
    private static final long STABLE_SESSION_MS = 5000L;
    // Android API 31+ language error constants (defined as literals for compileSdk/minSdk safety)
    private static final int ERROR_LANGUAGE_NOT_SUPPORTED = 12;
    private static final int ERROR_LANGUAGE_UNAVAILABLE = 13;

    private SpeechRecognizer speechRecognizer = null;
    private Handler mainHandler = null;
    private boolean isListening = false;
    private boolean isPaused = false;
    private boolean pausedByLifecycle = false;
    private String currentLanguage = "en-IN";
    private Runnable restartRunnable = null;
    private int sessionToken = 0;
    private int consecutiveRestartAttempts = 0;
    private long sessionStartedAtMs = 0L;

    @Override
    public void load() {
        super.load();
        mainHandler = new Handler(Looper.getMainLooper());
    }

    @PluginMethod
    public void checkAvailability(PluginCall call) {
        boolean available = SpeechRecognizer.isRecognitionAvailable(getContext());
        boolean hasPermission = ContextCompat.checkSelfPermission(
            getContext(),
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED;

        JSObject ret = new JSObject();
        ret.put("available", available);
        ret.put("hasPermission", hasPermission);
        call.resolve(ret);
    }

    @PluginMethod
    public void start(PluginCall call) {
        if (!SpeechRecognizer.isRecognitionAvailable(getContext())) {
            call.reject("Android SpeechRecognizer is not available on this device", "UNAVAILABLE");
            return;
        }

        if (ContextCompat.checkSelfPermission(getContext(), Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissionForAlias("speechRecognition", call, "permissionCallback");
            return;
        }

        String lang = call.getString("language", "en-IN");
        currentLanguage = lang;
        isListening = true;
        isPaused = false;
        pausedByLifecycle = false;
        consecutiveRestartAttempts = 0;

        mainHandler.post(() -> {
            startInternal();
            call.resolve();
        });
    }

    @PermissionCallback
    private void permissionCallback(PluginCall call) {
        if (ContextCompat.checkSelfPermission(getContext(), Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED) {
            String lang = call.getString("language", "en-IN");
            currentLanguage = lang;
            isListening = true;
            isPaused = false;
            pausedByLifecycle = false;
            consecutiveRestartAttempts = 0;

            mainHandler.post(() -> {
                startInternal();
                call.resolve();
            });
        } else {
            JSObject err = new JSObject();
            err.put("code", "PERMISSION_DENIED");
            err.put("message", "Microphone permission was denied for speech recognition.");
            err.put("recoverable", true);
            notifyListeners("error", err);
            call.reject("Microphone permission denied", "PERMISSION_DENIED");
        }
    }

    private void startInternal() {
        cancelRestartTimer();
        cleanupRecognizer();

        final int token = ++sessionToken;
        sessionStartedAtMs = 0L;

        try {
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(getContext());
            speechRecognizer.setRecognitionListener(new RecognitionListener() {
                @Override
                public void onReadyForSpeech(Bundle params) {
                    if (token != sessionToken || !isListening || isPaused) return;
                    sessionStartedAtMs = System.currentTimeMillis();
                    JSObject state = new JSObject();
                    state.put("state", "connected");
                    state.put("detail", "Listening via Android Speech");
                    notifyListeners("stateChange", state);
                }

                @Override
                public void onBeginningOfSpeech() {
                    if (token != sessionToken || !isListening || isPaused) return;
                    notifyListeners("speechStart", new JSObject());
                }

                @Override
                public void onRmsChanged(float rmsdB) {
                }

                @Override
                public void onBufferReceived(byte[] buffer) {
                }

                @Override
                public void onEndOfSpeech() {
                    if (token != sessionToken || !isListening || isPaused) return;
                    notifyListeners("speechEnd", new JSObject());
                }

                @Override
                public void onError(int error) {
                    if (token != sessionToken) return;
                    handleRecognizerError(error);
                }

                @Override
                public void onResults(Bundle results) {
                    if (token != sessionToken) return;
                    handleResults(results, true);
                }

                @Override
                public void onPartialResults(Bundle partialResults) {
                    if (token != sessionToken) return;
                    handleResults(partialResults, false);
                }

                @Override
                public void onEvent(int eventType, Bundle params) {
                }
            });

            Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
            intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
            if (currentLanguage != null && !currentLanguage.isEmpty()) {
                intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, currentLanguage);
                intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, currentLanguage);
            }
            // Continuous dictation extra where supported by Google Speech Recognition
            intent.putExtra("android.speech.extra.DICTATION_MODE", true);

            speechRecognizer.startListening(intent);
        } catch (Exception e) {
            JSObject err = new JSObject();
            err.put("code", "UNKNOWN");
            err.put("message", "Failed to start Android SpeechRecognizer: " + e.getMessage());
            err.put("recoverable", true);
            notifyListeners("error", err);
        }
    }

    private void handleResults(Bundle bundle, boolean isFinal) {
        if (!isListening || isPaused || bundle == null) return;

        ArrayList<String> matches = bundle.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        if (matches != null && !matches.isEmpty()) {
            String text = matches.get(0);
            if (text != null && !text.trim().isEmpty()) {
                consecutiveRestartAttempts = 0;
                JSObject result = new JSObject();
                result.put("text", text.trim());
                result.put("isFinal", isFinal);
                result.put("language", currentLanguage);
                result.put("timestamp", System.currentTimeMillis());

                if (isFinal) {
                    float[] confidences = bundle.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES);
                    if (confidences != null && confidences.length > 0) {
                        result.put("confidence", confidences[0]);
                    }
                    notifyListeners("finalResult", result);
                } else {
                    notifyListeners("partialResult", result);
                }
            }
        }

        // For final results, safely restart recognition for continuous conversation if still active
        if (isFinal && isListening && !isPaused) {
            scheduleRestart(150L, false);
        }
    }

    private void handleRecognizerError(int error) {
        if (!isListening || isPaused) return;

        // Non-fatal timeouts or no speech detected during silence interval: restart seamlessly
        if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
            if (sessionStartedAtMs > 0L && (System.currentTimeMillis() - sessionStartedAtMs) >= STABLE_SESSION_MS) {
                consecutiveRestartAttempts = 0;
            }
            if (isListening && !isPaused) {
                scheduleRestart(150L, false);
            }
            return;
        }

        boolean isPermission = (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS);
        boolean isAudio = (error == SpeechRecognizer.ERROR_AUDIO);
        boolean isLanguageUnsupported =
            (error == ERROR_LANGUAGE_NOT_SUPPORTED || error == ERROR_LANGUAGE_UNAVAILABLE);
        boolean isNetwork =
            (error == SpeechRecognizer.ERROR_NETWORK || error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT);
        boolean isBusy = (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY);

        if (isBusy) {
            scheduleBoundedRestart("UPSTREAM_ERROR");
            return;
        }

        String message;
        String code;
        boolean recoverable;
        boolean allowAutoRestart = false;

        if (isPermission) {
            code = "PERMISSION_DENIED";
            message = "Microphone permission was denied.";
            recoverable = true;
            isListening = false;
        } else if (isAudio) {
            code = "UNKNOWN";
            message = "Android audio capture error. Check that no other app is using the microphone and tap Reconnect.";
            recoverable = true;
            isListening = false;
        } else if (isLanguageUnsupported) {
            code = "UNKNOWN";
            message = "The selected language (" + currentLanguage + ") is not supported or downloaded on this Android device.";
            recoverable = false;
            isListening = false;
        } else if (isNetwork) {
            code = "NETWORK_ERROR";
            message = "Android speech recognition network error.";
            recoverable = true;
            allowAutoRestart = true;
        } else {
            code = "UNKNOWN";
            message = "Android speech recognition error code " + error;
            recoverable = true;
            allowAutoRestart = true;
        }

        JSObject err = new JSObject();
        err.put("code", code);
        err.put("message", message);
        err.put("recoverable", recoverable);
        notifyListeners("error", err);

        if (allowAutoRestart && isListening && !isPaused) {
            scheduleBoundedRestart(code);
        }
    }

    private void scheduleBoundedRestart(String lastErrorCode) {
        if (!isListening || isPaused) return;
        if (consecutiveRestartAttempts >= MAX_CONSECUTIVE_RESTARTS) {
            isListening = false;
            JSObject err = new JSObject();
            err.put("code", "NETWORK_ERROR".equals(lastErrorCode) ? "NETWORK_ERROR" : "SESSION_LIMIT");
            err.put(
                "message",
                "NETWORK_ERROR".equals(lastErrorCode)
                    ? "Android speech recognition could not reconnect due to network errors. Tap Reconnect to try again."
                    : "Android speech recognition stopped after repeated errors. Tap Reconnect to try again."
            );
            err.put("recoverable", true);
            notifyListeners("error", err);
            return;
        }

        long delayMs = Math.min(
            BASE_RESTART_DELAY_MS * (1L << consecutiveRestartAttempts),
            MAX_RESTART_DELAY_MS
        );
        consecutiveRestartAttempts += 1;

        JSObject state = new JSObject();
        state.put("state", "reconnecting");
        state.put("detail", "Reconnecting Android speech recognition…");
        notifyListeners("stateChange", state);

        scheduleRestart(delayMs, true);
    }

    private void scheduleRestart(long delayMs, boolean countAsReconnect) {
        cancelRestartTimer();
        final int scheduledToken = sessionToken;
        restartRunnable = () -> {
            if (scheduledToken == sessionToken && isListening && !isPaused) {
                startInternal();
            }
        };
        mainHandler.postDelayed(restartRunnable, delayMs);
    }

    private void cancelRestartTimer() {
        if (restartRunnable != null && mainHandler != null) {
            mainHandler.removeCallbacks(restartRunnable);
            restartRunnable = null;
        }
    }

    @PluginMethod
    public void pause(PluginCall call) {
        isPaused = true;
        pausedByLifecycle = false;
        sessionToken += 1;
        cancelRestartTimer();
        mainHandler.post(() -> {
            cleanupRecognizer();
            JSObject state = new JSObject();
            state.put("state", "paused");
            state.put("detail", "Paused");
            notifyListeners("stateChange", state);
            call.resolve();
        });
    }

    @PluginMethod
    public void resume(PluginCall call) {
        if (!isListening) {
            call.resolve();
            return;
        }
        isPaused = false;
        pausedByLifecycle = false;
        consecutiveRestartAttempts = 0;
        mainHandler.post(() -> {
            startInternal();
            call.resolve();
        });
    }

    @PluginMethod
    public void stop(PluginCall call) {
        isListening = false;
        isPaused = false;
        pausedByLifecycle = false;
        consecutiveRestartAttempts = 0;
        sessionToken += 1;
        cancelRestartTimer();
        mainHandler.post(() -> {
            cleanupRecognizer();
            JSObject state = new JSObject();
            state.put("state", "idle");
            state.put("detail", "Stopped");
            notifyListeners("stateChange", state);
            call.resolve();
        });
    }

    private void cleanupRecognizer() {
        if (speechRecognizer != null) {
            try {
                speechRecognizer.cancel();
                speechRecognizer.destroy();
            } catch (Exception ignored) {
            }
            speechRecognizer = null;
        }
    }

    @Override
    protected void handleOnPause() {
        if (isListening && !isPaused) {
            pausedByLifecycle = true;
            isPaused = true;
            sessionToken += 1;
            cancelRestartTimer();
            mainHandler.post(() -> {
                cleanupRecognizer();
                JSObject state = new JSObject();
                state.put("state", "paused");
                state.put("detail", "Paused in background");
                notifyListeners("stateChange", state);
            });
        }
        super.handleOnPause();
    }

    @Override
    protected void handleOnResume() {
        super.handleOnResume();
        if (isListening && pausedByLifecycle) {
            pausedByLifecycle = false;
            isPaused = false;
            consecutiveRestartAttempts = 0;
            mainHandler.post(this::startInternal);
        }
    }

    @Override
    protected void handleOnDestroy() {
        isListening = false;
        isPaused = false;
        pausedByLifecycle = false;
        sessionToken += 1;
        cancelRestartTimer();
        cleanupRecognizer();
        super.handleOnDestroy();
    }
}
