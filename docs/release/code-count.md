# Code count and provenance

## Current source size

At release base 20f7ec111ecc2bfdedd2332f46b9f901fa4aac26, a reproducible physical-line count gives **8,357 tracked application-layer source lines**:

- Web: 4,016 lines in 29 tracked TypeScript, TSX, and CSS files under client/src, excluding unit-test files and the generated vite-env.d.ts declaration.
- Android: 3,330 lines in 11 tracked OpenTalk Java/Kotlin files, plus 1,011 lines in the three OpenTalk JNI bridge files (whisper_jni.cpp, whisper_jni.h, jni_compat.h).

These physical-line totals include comments and blank lines. They exclude tests, lockfiles, generated/build output, binaries, Gradle wrapper files, and vendored whisper.cpp/ggml implementation files. The JNI bridge is counted as present source, but its LiveBard provenance is unresolved; the count does not imply exclusive ownership. The audit branch narrows five derived-file copyright headers and adds one explanatory comment line to each; the candidate therefore has 8,362 physical application-source lines, with no additional implementation lines.

## Conservative added-code count against Phase 1

The comparison uses Phase 1 commit `21e46c1e55d71f702b6fe5b357989d2932ae5f8b` against the consolidated Round 2 release tree. A `git diff --unified=0` count excludes test files, blank/comment-only lines, generated output, vendored native dependencies, and the Browser Speech provider file that duplicates an earlier provider implementation.

- Web application changes: 336 added and 426 deleted diff lines across production source files after excluding tests, the generated Vite declaration, duplicate Browser Speech provider code, and removed legacy cloud/web speech providers. These 336 web additions are changes to existing app source files; 297 are nonblank, noncomment application-code lines. The native SpeechRecognitionPlugin below is a new file.
- Separate native Android SpeechRecognizer plugin: `SpeechRecognitionPlugin.java` adds 456 diff lines, of which 402 are nonblank, noncomment code. This file is not marked as derived from LiveBard and implements the Android SpeechRecognizer bridge.
- Conservative counted additions: **699 noncomment application-code lines** (297 web + 402 native SpeechRecognizer). This clears the approximate 300-line threshold without counting the LiveBard-derived Whisper integration, tests, or vendored code.

The preserved local Phase 2 history records `SpeechRecognitionPlugin.java` in commit `a02630b` dated 2026-11-28 14:04 +0530. The broader Android integration was committed in `d5a7337` dated 2026-11-28 09:20 +0530. The public release consolidates changes into a later commit. Git timestamps and authorship metadata are evidence of recorded history, not independent proof of when each line was authored or by whom.

## Reproduction methodology

The current source totals use tracked files at the stated release base and count physical lines. Added-code counts use zero-context Git diff hunks against the Phase 1 commit; blank and comment-only additions are excluded. The two included groups are enumerated above so reviewers can reproduce the count with `git diff --unified=0 21e46c1e55d71f702b6fe5b357989d2932ae5f8b <release-sha> -- client/src platforms/android/app/src/main/java/com/dorsetstudios/opentalk/SpeechRecognitionPlugin.java` and apply the stated path/comment exclusions.
