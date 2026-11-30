# OpenTalk architecture

The Round 2 submission contains two separate applications.

## Web

The production website and the Compose web service are a static React/Vite application. Speech recognition uses the browser Web Speech Recognition API and spoken replies use browser speechSynthesis. The app does not require an OpenTalk speech backend or provider credentials. Nginx serves the built client with SPA fallback.

See [web release architecture](release/web.md) for the production archive comparison and browser limitations.

## Android

Stage 1.4.4 is a separate Android application. Its native recognition implementation uses whisper.cpp through JNI. Its source and frozen release artifacts are under platforms/android and releases/android. The Android UI and installation checks do not establish successful live transcription or inference performance.

See [Android Stage 1.4.4 release record](release/android-stage1.4.4.md).
