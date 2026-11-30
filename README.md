# OpenTalk — Round 2 submission

**OpenTalk** helps Deaf and hard-of-hearing people communicate face to face with people who do not know sign language. Large live captions show the other person’s speech; the user can reply by typing or choosing a quick reply, which OpenTalk can speak aloud.

## Try it

- **Live web app:** https://dorset-studios.pages.dev/opentalk/
- **Demo video:** https://youtu.be/gP7vd2X_fVk
- **Repository:** https://github.com/SanonRa/opentalk

The live website is a static **Browser Speech** web app. The Android release is a separate native implementation; it does not use the production web app’s recognition path.

## Run locally with Docker

Requirements: Docker with Compose. From a fresh clone, no .env, API key, speech backend, or external credential is needed:

~~~bash
git clone https://github.com/SanonRa/opentalk.git
cd opentalk
docker compose up --build
~~~

Open **http://localhost:8080**. Compose builds the React/Vite client and serves it with Nginx, including SPA fallback. To stop it, press Ctrl+C, then run docker compose down.

The .env.example file documents the optional OPENTALK_WEB_PORT host-port override (default 8080). No speech-provider keys are used by this web release.

## How it works

The web client uses the browser’s Web Speech SpeechRecognition API for speech-to-text and speechSynthesis for spoken replies. It is a static app: Compose starts only the web service, with no OpenTalk speech backend. Features include live captions, a two-person view, typed and quick replies, saved conversations and History, and caption/accessibility settings. The archived production build is recorded separately in [docs/release/web.md](docs/release/web.md).

Browser support depends on the browser exposing SpeechRecognition (best supported in Chromium browsers; Firefox does not currently expose the same API). Recognition behavior and language coverage vary. Browser Speech may send audio to the browser vendor’s service; it is not guaranteed to work offline. Microphone access requires browser permission and a secure context; localhost is treated as secure by supported browsers.

## Android release

The distinct Android Stage 1.4.4 project is under [platforms/android/](platforms/android/), and the frozen APK is [releases/android/OpenTalk-Phase2-debug-frozen.apk](releases/android/OpenTalk-Phase2-debug-frozen.apk). Android uses native whisper.cpp through JNI. Physical-device installation and UI captures for the main interface, quick replies, History, and Settings were recorded. Those checks do not establish successful live Whisper transcription, phone latency, or demonstrated fully offline inference. See the [Android release record](docs/release/android-stage1.4.4.md), [selected screenshots](docs/release/screenshots.md), [code-count method](docs/release/code-count.md), and [checksums](releases/android/SHA256SUMS.txt).

## Stack

- Web: React, TypeScript, Vite, Web Speech API, browser speechSynthesis, Nginx, Docker Compose.
- Android: native Android/Capacitor project with C++ whisper.cpp integration through JNI.

## Copyright

Copyright (c) 2026 Dorset Studios. All rights reserved. Proprietary source code. No open-source licence is granted.
