# Web release architecture

## Production web application

The production website at https://dorset-studios.pages.dev/opentalk/ is a static React/Vite app. Speech recognition uses the browser-provided Web Speech Recognition API; replies use browser speechSynthesis. No OpenTalk speech backend, API credential, Whisper model, Transformers.js package, or ONNX runtime is required by this web application. Compose builds the client to static files and serves them from Nginx with SPA fallback. Its Vite base is set to / for the container. The Pages build uses /opentalk/.

The web app includes live captions, two-person presentation, typed replies, quick replies, TTS, opt-in saved conversations and History, and caption/accessibility controls. Browser Speech feature availability, language support, audio processing, and offline behavior are controlled by the browser and operating environment. The browser may send audio to a vendor service.

## Production archive comparison and source provenance

The production release archive contains the built runtime files and release manifest, not a complete source checkout. Its build metadata identifies source branch fix/p0-platform-speech-recognition at commit a02630b0cc7c92f32b8451fc6fc9bf9a1a6fcb45 and marks the source checkout dirty; the separate Browser Speech release worktree has no Git metadata. A clean build from that release source was compared against the archived runtime. The built index.html, JavaScript bundle, and CSS bundle each match the archived production file by SHA-256 when Vite uses the Pages base /opentalk/. Docker sets VITE_BASE=/, which changes the HTML asset base for root hosting; the application JavaScript and CSS remain the archived release assets. The build-output match is verified; exact source identity to a clean commit is not.

## Separate Android application

Android Stage 1.4.4 is a distinct native application project under platforms/android. It uses native whisper.cpp through JNI. It is not the recognition implementation served by the web Compose service and does not establish the web app's speech behavior.
