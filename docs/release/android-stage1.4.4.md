# Android Stage 1.4.4 release record

## Artifacts

- Frozen APK: releases/android/OpenTalk-Phase2-debug-frozen.apk
- Frozen source archive: releases/android/opentalk-phase2-stage1.4.4-frozen-source.zip
- Android project source: platforms/android/

SHA-256 values in SHA256SUMS.txt were checked against the frozen files before staging. The included APK is the supplied frozen binary and was not rebuilt or replaced.

## Implementation and validation

Stage 1.4.4 is a separate native Android implementation using whisper.cpp through JNI. Physical-device installation was verified. UI evidence covers the main interface, conversation screen, quick replies/TTS, History, and Settings. The evidence documents those UI states only; successful live Whisper transcription, phone latency benchmarks, and fully offline inference have not been independently demonstrated.

The web app and Android app have separate release paths. The static Browser Speech web app and its Docker Compose service do not use this Android native recognition implementation.

The Stage 1.4.4 label is the internal release-stage identifier. The frozen APK manifest reports Gradle `versionName` 1.0 and `versionCode` 1; these are distinct version fields and the APK has not been changed to align them.

### Reproduction status

The committed Gradle settings refer to `capacitor-cordova-android-plugins`, which Capacitor generates during sync. The Android project is separate from the client directory, so `client/capacitor.config.ts` explicitly points to `../platforms/android`. From a clean checkout, install dependencies in `client/`, run `npm run cap-sync:android` there, then run `gradlew.bat :app:assembleDebug` from `platforms/android/`. This sequence succeeded in the audit clone. Its build output is under `platforms/android/app/build/` and is not the frozen release artifact.

### Third-party source provenance

Several native integration files explicitly state that they derive from LiveBard source. The available local LiveBard source archives contain matching project components and a separate `LICENSE-whisper.cpp`, but no exact upstream repository URL, commit ID, or licence for the derived JNI/Kotlin/Java glue was established. The upstream `whisper.cpp` component retains its own licence; that does not establish the licence for LiveBard’s wrapper code. Until the exact upstream source and terms are identified and required notices are added, exclusive proprietary ownership claims over the derived files are not established, and this release should not be merged as a compliance-cleared release. See [third-party provenance and security](third-party-notices.md).

Copyright (c) 2026 Dorset Studios for OpenTalk-owned portions only. This notice does not override third-party terms or claim exclusive ownership of LiveBard-derived portions. See third-party-notices.md.
