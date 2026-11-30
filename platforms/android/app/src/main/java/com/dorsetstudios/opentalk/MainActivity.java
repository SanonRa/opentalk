package com.dorsetstudios.opentalk;

import android.Manifest;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.core.content.ContextCompat;
import com.getcapacitor.BridgeActivity;
import com.getcapacitor.BridgeWebChromeClient;
import java.util.Arrays;
import java.util.Locale;

public class MainActivity extends BridgeActivity {
    private PermissionRequest pendingAudioRequest = null;
    private ActivityResultLauncher<String> audioPermissionLauncher;
    private TextToSpeech textToSpeech = null;
    private volatile boolean ttsReady = false;
    private volatile String activeUtteranceId = null;

    private void dispatchTtsEvent(String eventName, String utteranceId) {
        final String safeId = utteranceId != null
            ? utteranceId.replace("\\", "\\\\").replace("'", "\\'")
            : "";
        runOnUiThread(() -> {
            if (bridge != null && bridge.getWebView() != null) {
                bridge.getWebView().evaluateJavascript(
                    "window.dispatchEvent(new CustomEvent('"
                        + eventName
                        + "', { detail: { utteranceId: '"
                        + safeId
                        + "' } }));",
                    null
                );
            }
        });
    }

    public class AndroidTTSBridge {
        @JavascriptInterface
        public boolean isAvailable() {
            return ttsReady;
        }

        @JavascriptInterface
        public void speak(String text, String lang, float rate, float pitch) {
            speak(text, lang, rate, pitch, "opentalk_" + System.currentTimeMillis());
        }

        @JavascriptInterface
        public void speak(String text, String lang, float rate, float pitch, String utteranceId) {
            final String resolvedId = (utteranceId != null && !utteranceId.trim().isEmpty())
                ? utteranceId.trim()
                : "opentalk_" + System.currentTimeMillis();

            if (!ttsReady || textToSpeech == null || text == null || text.trim().isEmpty()) {
                // Immediately release JS TTS echo-guard for this utterance if native TTS is not ready
                dispatchTtsEvent("opentalk:tts-end", resolvedId);
                return;
            }

            activeUtteranceId = resolvedId;

            new Handler(Looper.getMainLooper()).post(() -> {
                if (!resolvedId.equals(activeUtteranceId)) {
                    // Superseded by a newer utterance or stop() before main-looper execution
                    return;
                }
                try {
                    if (lang != null && !lang.isEmpty()) {
                        Locale locale = Locale.forLanguageTag(lang);
                        textToSpeech.setLanguage(locale);
                    }
                    textToSpeech.setSpeechRate(rate > 0 ? rate : 1.0f);
                    textToSpeech.setPitch(pitch > 0 ? pitch : 1.0f);

                    Bundle params = new Bundle();
                    params.putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, resolvedId);
                    int result = textToSpeech.speak(text, TextToSpeech.QUEUE_FLUSH, params, resolvedId);
                    if (result == TextToSpeech.ERROR) {
                        dispatchTtsEvent("opentalk:tts-end", resolvedId);
                    }
                } catch (Exception ignored) {
                    dispatchTtsEvent("opentalk:tts-end", resolvedId);
                }
            });
        }

        @JavascriptInterface
        public void stop() {
            activeUtteranceId = null;
            if (textToSpeech != null) {
                new Handler(Looper.getMainLooper()).post(() -> {
                    try {
                        textToSpeech.stop();
                    } catch (Exception ignored) {
                    }
                });
            }
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        registerPlugin(SpeechRecognitionPlugin.class);
        registerPlugin(LocalWhisperPlugin.class);
        super.onCreate(savedInstanceState);

        // Register AndroidX physical/gesture Back handler so WebView SPA route
        // history is traversed cleanly before exiting from the Home screen.
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (bridge != null && bridge.getWebView() != null) {
                    bridge.getWebView().evaluateJavascript(
                        "(function(){ return typeof window.__opentalkHandleBack === 'function' ? Boolean(window.__opentalkHandleBack()) : false; })()",
                        value -> {
                            boolean handled = "true".equals(value);
                            if (!handled) {
                                setEnabled(false);
                                getOnBackPressedDispatcher().onBackPressed();
                                setEnabled(true);
                            }
                        }
                    );
                } else {
                    setEnabled(false);
                    getOnBackPressedDispatcher().onBackPressed();
                    setEnabled(true);
                }
            }
        });

        // Initialize Native Android TextToSpeech engine
        textToSpeech = new TextToSpeech(this, status -> {
            if (status == TextToSpeech.SUCCESS) {
                ttsReady = true;
                textToSpeech.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override
                    public void onStart(String utteranceId) {
                        dispatchTtsEvent("opentalk:tts-start", utteranceId);
                    }

                    @Override
                    public void onDone(String utteranceId) {
                        dispatchTtsEvent("opentalk:tts-end", utteranceId);
                    }

                    @Override
                    public void onError(String utteranceId) {
                        dispatchTtsEvent("opentalk:tts-end", utteranceId);
                    }

                    @Override
                    public void onStop(String utteranceId, boolean interrupted) {
                        dispatchTtsEvent("opentalk:tts-end", utteranceId);
                    }
                });
            }
        });

        // Register runtime permission launcher for microphone audio capture
        audioPermissionLauncher = registerForActivityResult(
            new ActivityResultContracts.RequestPermission(),
            isGranted -> {
                if (pendingAudioRequest != null) {
                    if (isGranted) {
                        pendingAudioRequest.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});
                    } else {
                        pendingAudioRequest.deny();
                    }
                    pendingAudioRequest = null;
                }
            }
        );

        // Configure WebView with native TTS interface and secure microphone WebChromeClient
        if (bridge != null && bridge.getWebView() != null) {
            bridge.getWebView().addJavascriptInterface(new AndroidTTSBridge(), "AndroidTTS");

            bridge.getWebView().setWebChromeClient(new BridgeWebChromeClient(bridge) {
                @Override
                public void onPermissionRequest(final PermissionRequest request) {
                    if (request == null || request.getResources() == null) {
                        return;
                    }

                    boolean requestsAudio = Arrays.asList(request.getResources())
                        .contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE);

                    if (requestsAudio) {
                        if (ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.RECORD_AUDIO)
                                == PackageManager.PERMISSION_GRANTED) {
                            request.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});
                        } else {
                            pendingAudioRequest = request;
                            audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO);
                        }
                    } else {
                        // Do not blindly grant non-audio permissions; deny by default
                        request.deny();
                    }
                }
            });
        }
    }

    @Override
    public void onPause() {
        activeUtteranceId = null;
        if (textToSpeech != null) {
            try {
                textToSpeech.stop();
            } catch (Exception ignored) {
            }
        }
        super.onPause();
    }

    @Override
    public void onDestroy() {
        activeUtteranceId = null;
        if (pendingAudioRequest != null) {
            try {
                pendingAudioRequest.deny();
            } catch (Exception ignored) {
            }
            pendingAudioRequest = null;
        }
        if (textToSpeech != null) {
            try {
                textToSpeech.stop();
                textToSpeech.shutdown();
            } catch (Exception ignored) {
            }
            textToSpeech = null;
            ttsReady = false;
        }
        super.onDestroy();
    }
}
