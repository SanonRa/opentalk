# Android Stage 1.4.4 release record

## Artifacts

- Frozen APK: releases/android/OpenTalk-Phase2-debug-frozen.apk
- Frozen source archive: releases/android/opentalk-phase2-stage1.4.4-frozen-source.zip
- Android project source: platforms/android/

SHA-256 values in SHA256SUMS.txt were checked against the frozen files before staging. The included APK is the supplied frozen binary and was not rebuilt or replaced.

## Implementation and validation

Stage 1.4.4 is a separate native Android implementation using whisper.cpp through JNI. Physical-device installation was verified. UI evidence covers the main interface, conversation screen, quick replies/TTS, History, and Settings. The evidence documents those UI states only; successful live Whisper transcription, phone latency benchmarks, and fully offline inference have not been independently demonstrated.

The web app and Android app have separate release paths. The static Browser Speech web app and its Docker Compose service do not use this Android native recognition implementation.

Copyright (c) 2026 Dorset Studios. All rights reserved. Proprietary source code.
