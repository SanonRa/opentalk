# Web release architecture

## Production web application

The production website at https://dorset-studios.pages.dev/opentalk/ is a static React/Vite app. Speech recognition uses the browser-provided Web Speech Recognition API; replies use browser speechSynthesis. No OpenTalk speech backend, API credential, Whisper model, Transformers.js package, or ONNX runtime is required by this web application. Compose builds the client to static files and serves them from Nginx with SPA fallback. Its Vite base is set to / for the container. The Pages build uses /opentalk/.

The web app includes live captions, two-person presentation, typed replies, quick replies, TTS, opt-in saved conversations and History, and caption/accessibility controls. Browser Speech feature availability, language support, audio processing, and offline behavior are controlled by the browser and operating environment. The browser may send audio to a vendor service.

## Production archive comparison and source provenance

The production release archive contains the built runtime files and release manifest, not a complete source checkout. Its build metadata identifies source branch fix/p0-platform-speech-recognition at commit a02630b0cc7c92f32b8451fc6fc9bf9a1a6fcb45 and marks the source checkout dirty; the separate Browser Speech release worktree has no Git metadata. A clean build from that release source was compared against the archived runtime. The built index.html, JavaScript bundle, and CSS bundle each match the archived production file by SHA-256 when Vite uses the Pages base /opentalk/. Docker sets VITE_BASE=/, which changes the HTML asset base for root hosting; the application JavaScript and CSS remain the archived release assets. The build-output match is verified; exact source identity to a clean commit is not.

## Separate Android application

Android Stage 1.4.4 is a distinct native application project under platforms/android. It uses native whisper.cpp through JNI. It is not the recognition implementation served by the web Compose service and does not establish the web app's speech behavior.

## Audit verification (30 November 2026)

In the isolated audit checkout based on release commit 20f7ec111ecc2bfdedd2332f46b9f901fa4aac26, the final verification used Node v24.22.3 with npm 10.9.3. npm ci, npm run typecheck, npm test (13/13), npm run build (Vite 6.4.6), and npm run test:e2e (10/10) passed under Node 24. The workstation default Node v22.20.0 also satisfies Vitest 5.1.2 engines and passed the same checks earlier. The Playwright speech-recognition and speech-synthesis cases use browser API mocks. A local static preview returned HTTP 200 for the app shell and its referenced JavaScript bundle. npm audit --omit=dev reported zero production dependency findings; the full development-tree audit reported five findings including critical tar@6.2.1. See third-party-notices.md for the tested but rejected override and remaining risk.

Docker Compose runtime acceptance was not run locally because Docker/Podman are unavailable and WSL reports access denied. The YAML file parsed, but this is not equivalent to docker compose config or a container test. The public Compose acceptance run for the baseline release commit 20f7ec1 succeeded on main (https://github.com/SanonRa/opentalk/actions/runs/46414671522) before these audit-branch changes. This audit branch has not been pushed, so its updated workflow has not run in CI. The local HTTP preview is not Compose acceptance.
