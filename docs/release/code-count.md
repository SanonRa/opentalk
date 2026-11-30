# Code count and provenance

The submitted application contains 7,532 lines of application source by the counting rules below:

- Web client: 3,643 lines across 30 TypeScript, TSX, and CSS files under client/src.
- Native Android integration: 3,889 lines across 14 Java/Kotlin and JNI bridge files under platforms/android/app/src/main. Vendored whisper.cpp and ggml sources are excluded.

The source count excludes tests, lockfiles, generated code, build output, Gradle wrapper files, binaries, and third-party libraries. The Android count includes OpenTalk Java and JNI integration files only; it excludes the vendored whisper.cpp/ggml implementation.

For development provenance, the local Phase 2 Git history was compared with the public Phase 1 main commit (21e46c1). The diff contains 1,705 added lines across 16 application files that are present in this submission, after excluding tests and cloud/local-Whisper web providers not used by the submitted web app, plus vendored C++ dependencies. This includes substantial provider, accessibility/settings, conversation, TTS, and Android integration changes. The count measures added diff lines, not wholly new files; modified existing code is included, and unchanged starter/product code is not claimed as newly written.
