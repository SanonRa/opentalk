// Copyright (c) 2026. All rights reserved.

export interface TtsSpeakOptions {
  text: string;
  lang: string;
  voiceURI?: string;
  rate?: number;
  pitch?: number;
  volume?: number;
  onStart?: () => void;
  onEnd?: () => void;
  onError?: (reason: string) => void;
}

interface AndroidTTSInterface {
  isAvailable: () => boolean;
  speak: (text: string, lang: string, rate: number, pitch: number) => void;
  stop: () => void;
}

/**
 * SpeechSynthesis wrapper with support for native Android TextToSpeech
 * via Capacitor WebView JavascriptInterface, and browser-native SpeechSynthesis.
 * Provides deterministic start/end lifecycle hooks so the Conversation Engine
 * can suspend microphone capture during speech playback and prevent acoustic feedback.
 */
class SpeechSynthesisService {
  private getAndroidTTS(): AndroidTTSInterface | null {
    if (typeof window !== 'undefined') {
      const androidTts = (window as unknown as { AndroidTTS?: AndroidTTSInterface }).AndroidTTS;
      if (androidTts && typeof androidTts.speak === 'function') {
        return androidTts;
      }
    }
    return null;
  }

  public isSupported(): boolean {
    const androidTts = this.getAndroidTTS();
    if (androidTts) return true;
    return typeof window !== 'undefined' && 'speechSynthesis' in window;
  }

  public getVoices(): SpeechSynthesisVoice[] {
    if (typeof window === 'undefined' || !('speechSynthesis' in window)) return [];
    try {
      return window.speechSynthesis.getVoices();
    } catch {
      return [];
    }
  }

  public onVoicesChanged(callback: () => void): () => void {
    if (typeof window === 'undefined' || !('speechSynthesis' in window)) return () => undefined;
    try {
      window.speechSynthesis.addEventListener('voiceschanged', callback);
      return () => {
        window.speechSynthesis.removeEventListener('voiceschanged', callback);
      };
    } catch {
      return () => undefined;
    }
  }

  public cancel(): void {
    const androidTts = this.getAndroidTTS();
    if (androidTts) {
      try {
        androidTts.stop();
      } catch {
        // ignore
      }
    }
    if (typeof window !== 'undefined' && 'speechSynthesis' in window) {
      try {
        window.speechSynthesis.cancel();
      } catch {
        // ignore
      }
    }
  }

  public speak(options: TtsSpeakOptions): void {
    const trimmed = options.text.trim();
    if (!trimmed) return;

    const androidTts = this.getAndroidTTS();
    if (androidTts) {
      this.cancel();
      options.onStart?.();

      let settled = false;
      const finish = () => {
        if (settled) return;
        settled = true;
        window.removeEventListener('opentalk:tts-start', onStartHandler);
        window.removeEventListener('opentalk:tts-end', onEndHandler);
        options.onEnd?.();
      };

      const onStartHandler = () => {
        options.onStart?.();
      };
      const onEndHandler = () => {
        finish();
      };

      window.addEventListener('opentalk:tts-start', onStartHandler);
      window.addEventListener('opentalk:tts-end', onEndHandler);

      // Fallback timeout in case TTS engine does not fire onDone (e.g. backgrounded)
      const approxDurationMs = Math.max(2000, (trimmed.length / 10) * 1000);
      setTimeout(() => finish(), approxDurationMs + 2000);

      try {
        androidTts.speak(
          trimmed,
          options.lang || 'en-IN',
          options.rate ?? 1.0,
          options.pitch ?? 1.0
        );
      } catch (err: any) {
        options.onError?.(`Native TTS error: ${err?.message || err}`);
        finish();
      }
      return;
    }

    if (!('speechSynthesis' in window)) {
      options.onError?.('Text-to-speech is not supported in this browser.');
      return;
    }

    try {
      window.speechSynthesis.cancel();

      const utterance = new SpeechSynthesisUtterance(trimmed);
      utterance.lang = options.lang || 'en-IN';
      utterance.rate = options.rate ?? 1.0;
      utterance.pitch = options.pitch ?? 1.0;
      utterance.volume = options.volume ?? 1.0;

      const voices = this.getVoices();
      if (options.voiceURI) {
        const exact = voices.find((v) => v.voiceURI === options.voiceURI);
        if (exact) utterance.voice = exact;
      } else if (voices.length > 0) {
        const exactLang = voices.find((v) => v.lang.toLowerCase() === utterance.lang.toLowerCase());
        const prefixLang = voices.find((v) =>
          v.lang.toLowerCase().startsWith(utterance.lang.split('-')[0].toLowerCase())
        );
        if (exactLang) utterance.voice = exactLang;
        else if (prefixLang) utterance.voice = prefixLang;
      }

      let settled = false;
      const finish = () => {
        if (settled) return;
        settled = true;
        options.onEnd?.();
      };

      utterance.onstart = () => {
        options.onStart?.();
      };
      utterance.onend = () => {
        finish();
      };
      utterance.onerror = (event) => {
        if (!settled) {
          settled = true;
          if (event.error !== 'interrupted' && event.error !== 'canceled') {
            options.onError?.(`Speech playback error: ${event.error}`);
          }
          options.onEnd?.();
        }
      };

      options.onStart?.();
      window.speechSynthesis.speak(utterance);
    } catch (err: any) {
      options.onError?.(`TTS speak error: ${err?.message || err}`);
      options.onEnd?.();
    }
  }
}

export const ttsService = new SpeechSynthesisService();
