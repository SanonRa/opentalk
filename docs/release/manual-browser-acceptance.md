# Manual browser acceptance

Use a supported Chromium browser on `http://localhost:8080` or the production site. Automated tests mock the recognition and speech synthesis APIs; they do not prove real transcription or audible output.

1. Allow microphone access and start live captions. Speak a short phrase and confirm captions appear.
2. Switch the caption language and confirm the browser exposes that recognition language.
3. Submit a typed reply and a quick reply; confirm the configured browser voice speaks the reply aloud.
4. Save the conversation, open History, and confirm the saved conversation appears.
5. In browser settings, verify microphone/network processing behavior for the selected SpeechRecognition implementation. Browser Speech may process audio through the browser vendor’s service and is not guaranteed offline.
