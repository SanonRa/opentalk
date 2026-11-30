// Copyright (c) 2026. All rights reserved.

import {
  AsrConnectionState,
  AsrErrorEvent,
  AsrProvider,
  AsrProviderAvailability,
  AsrProviderListeners,
  AsrStartConfig,
} from '../../types/asr';

interface BrowserSpeechRecognitionAlternative {
  transcript: string;
  confidence: number;
}

interface BrowserSpeechRecognitionResult {
  readonly isFinal: boolean;
  readonly length: number;
  [index: number]: BrowserSpeechRecognitionAlternative;
}

interface BrowserSpeechRecognitionEvent {
  readonly resultIndex: number;
  readonly results: {
    readonly length: number;
    [index: number]: BrowserSpeechRecognitionResult;
  };
}

interface BrowserSpeechRecognitionErrorEvent {
  readonly error: string;
  readonly message?: string;
}

interface BrowserSpeechRecognition {
  continuous: boolean;
  interimResults: boolean;
  lang: string;
  maxAlternatives: number;
  start(): void;
  stop(): void;
  abort(): void;
  onstart: (() => void) | null;
  onresult: ((event: BrowserSpeechRecognitionEvent) => void) | null;
  onerror: ((event: BrowserSpeechRecognitionErrorEvent) => void) | null;
  onend: (() => void) | null;
}

type SpeechRecognitionConstructor = new () => BrowserSpeechRecognition;

const BASE_RESTART_DELAY_MS = 250;
const MAX_RESTART_DELAY_MS = 4000;
const MAX_CONSECUTIVE_RESTARTS = 5;
const STABLE_SESSION_MS = 5000;

const BENIGN_ERRORS = new Set(['no-speech', 'aborted']);
const PERMISSION_ERRORS = new Set(['not-allowed', 'service-not-allowed']);
const FATAL_NON_PERMISSION_ERRORS = new Set(['audio-capture', 'language-not-supported']);

export function getSpeechRecognitionConstructor(): SpeechRecognitionConstructor | null {
  if (typeof window === 'undefined') return null;
  const win = window as unknown as {
    SpeechRecognition?: SpeechRecognitionConstructor;
    webkitSpeechRecognition?: SpeechRecognitionConstructor;
  };
  return win.SpeechRecognition ?? win.webkitSpeechRecognition ?? null;
}

/**
 * Browser-Provided SpeechRecognition Provider (Web Speech API).
 *
 * Characteristics & Disclosures:
 * - Preferred, instant web recognition engine across supported Chromium browsers.
 * - Relies on browser-provided speech recognition services (e.g. Google speech service in Chrome).
 * - Audio is processed by the browser's speech service; network processing may occur depending on
 *   the browser and its operating system configuration (NOT guaranteed offline).
 * - Manages its own microphone capture; does not require getUserMedia, AudioWorklet.
 */
export class BrowserSpeechAsrProvider implements AsrProvider {
  public readonly id = 'browser-speech' as const;
  public readonly displayName = 'Browser Speech (Web Speech API)';

  private recognition: BrowserSpeechRecognition | null = null;
  private state: AsrConnectionState = 'idle';
  private listeners: AsrProviderListeners | null = null;
  private lastConfig: AsrStartConfig | null = null;
  private intentionalStop = false;
  private isPaused = false;
  private fatalError = false;
  private restartTimer: number | null = null;
  private sessionToken = 0;
  private sessionStartedAt: number | null = null;
  private errorOccurredInAttempt = false;
  private consecutiveRestartAttempts = 0;
  private lastRecoverableErrorCode: AsrErrorEvent['code'] | null = null;

  public getConnectionState(): AsrConnectionState {
    return this.state;
  }

  public async checkAvailability(): Promise<AsrProviderAvailability> {
    const supported = getSpeechRecognitionConstructor() !== null;
    return {
      mode: this.id,
      available: supported,
      label: this.displayName,
      description:
        'Browser-provided speech recognition service. Network processing may occur depending on your browser and configuration.',
      reasonIfUnavailable: supported
        ? undefined
        : 'This browser does not support speech recognition. Use a compatible browser such as Google Chrome.',
    };
  }

  public async start(config: AsrStartConfig, listeners: AsrProviderListeners): Promise<void> {
    this.listeners = listeners;
    this.lastConfig = config;
    this.intentionalStop = false;
    this.isPaused = false;
    this.fatalError = false;
    this.consecutiveRestartAttempts = 0;
    this.lastRecoverableErrorCode = null;
    this.clearRestartTimer();

    const Ctor = getSpeechRecognitionConstructor();
    if (!Ctor) {
      this.sessionToken += 1;
      this.disposeRecognition('abort');
      this.fatalError = true;
      const message =
        'Speech recognition is not supported in this browser. Use a compatible browser such as Google Chrome.';
      this.setState('error', message);
      listeners.onError({
        code: 'UNSUPPORTED_BROWSER',
        message,
        recoverable: false,
      });
      return;
    }

    this.launchRecognition(Ctor, config.language, false);
  }

  public pause(): void {
    if (this.isPaused) return;
    this.isPaused = true;
    this.sessionToken += 1;
    this.clearRestartTimer();
    this.disposeRecognition('stop');
    this.setState('paused', 'Paused');
  }

  public resume(): void {
    if (!this.isPaused || this.intentionalStop || this.fatalError || !this.lastConfig) return;
    this.isPaused = false;
    this.consecutiveRestartAttempts = 0;
    this.lastRecoverableErrorCode = null;
    this.clearRestartTimer();
    const Ctor = getSpeechRecognitionConstructor();
    if (Ctor) {
      this.launchRecognition(Ctor, this.lastConfig.language, false);
    }
  }

  public async stop(): Promise<void> {
    this.intentionalStop = true;
    this.isPaused = false;
    this.fatalError = false;
    this.consecutiveRestartAttempts = 0;
    this.lastRecoverableErrorCode = null;
    this.sessionToken += 1;
    this.clearRestartTimer();
    this.disposeRecognition('abort');
    this.setState('idle', 'Stopped');
  }

  public async reconnect(): Promise<void> {
    // Manual reconnect is allowed even after a fatal error (e.g., permission or audio-capture).
    // Only block if the user explicitly stopped the session or there is no prior config.
    if (this.intentionalStop || !this.lastConfig) return;
    const Ctor = getSpeechRecognitionConstructor();
    if (!Ctor) return;
    // Clear fatal error flag so a fresh recognition can start.
    this.fatalError = false;
    this.isPaused = false;
    this.consecutiveRestartAttempts = 0;
    this.lastRecoverableErrorCode = null;
    this.clearRestartTimer();
    this.setState('reconnecting', 'Restarting browser speech recognition...');
    this.launchRecognition(Ctor, this.lastConfig.language, true);
  }

  private launchRecognition(
    Ctor: SpeechRecognitionConstructor,
    language: string,
    isReconnect: boolean
  ): void {
    this.clearRestartTimer();
    this.disposeRecognition('abort');

    const token = ++this.sessionToken;
    this.sessionStartedAt = null;
    this.errorOccurredInAttempt = false;

    const rec = new Ctor();
    rec.continuous = true;
    rec.interimResults = true;
    rec.lang = language || 'en-IN';
    rec.maxAlternatives = 1;

    const emittedFinalIndices = new Set<number>();

    rec.onstart = () => {
      if (
        token !== this.sessionToken ||
        this.recognition !== rec ||
        this.isPaused ||
        this.intentionalStop ||
        this.fatalError
      ) {
        return;
      }
      this.sessionStartedAt = Date.now();
      this.setState('connected', 'Listening via Browser Speech');
    };

    rec.onresult = (event) => {
      if (
        token !== this.sessionToken ||
        this.recognition !== rec ||
        this.isPaused ||
        this.intentionalStop ||
        this.fatalError
      ) {
        return;
      }

      let interim = '';
      let receivedTranscript = false;

      for (let i = event.resultIndex; i < event.results.length; i++) {
        const result = event.results[i];
        const alt = result?.[0];
        if (!alt) continue;
        const transcript = alt.transcript.trim();
        if (!transcript) continue;

        receivedTranscript = true;

        if (result.isFinal) {
          if (emittedFinalIndices.has(i)) {
            continue;
          }
          emittedFinalIndices.add(i);
          this.listeners?.onFinalResult({
            text: transcript,
            isFinal: true,
            confidence: alt.confidence,
            language: rec.lang,
            timestamp: Date.now(),
          });
        } else {
          interim = interim ? `${interim} ${transcript}` : transcript;
        }
      }

      if (receivedTranscript) {
        this.consecutiveRestartAttempts = 0;
        this.lastRecoverableErrorCode = null;
      }

      if (interim) {
        this.listeners?.onPartialResult({
          text: interim,
          isFinal: false,
          language: rec.lang,
          timestamp: Date.now(),
        });
      }
    };

    rec.onerror = (event) => {
      if (
        token !== this.sessionToken ||
        this.recognition !== rec ||
        this.intentionalStop ||
        this.isPaused ||
        this.fatalError
      ) {
        return;
      }
      if (BENIGN_ERRORS.has(event.error)) {
        return;
      }

      const isPermission = PERMISSION_ERRORS.has(event.error);
      const isFatalNonPermission = FATAL_NON_PERMISSION_ERRORS.has(event.error);
      const isFatal = isPermission || isFatalNonPermission;
      const isNetwork = event.error === 'network';

      const message = isPermission
        ? 'Microphone permission was denied for browser speech recognition.'
        : event.error === 'audio-capture'
          ? 'No microphone was detected or audio capture failed.'
          : event.error === 'language-not-supported'
            ? 'The selected language is not supported by browser speech recognition.'
            : isNetwork
              ? 'Browser speech recognition requires an active internet connection.'
              : `Browser speech recognition error: ${event.error}`;

      const code: AsrErrorEvent['code'] = isPermission
        ? 'PERMISSION_DENIED'
        : isNetwork
          ? 'NETWORK_ERROR'
          : 'UNKNOWN';

      this.errorOccurredInAttempt = true;

      if (isFatal) {
        this.fatalError = true;
        this.sessionToken += 1;
        this.clearRestartTimer();
        this.disposeRecognition('abort');
      } else {
        this.lastRecoverableErrorCode = code;
      }

      this.setState('error', message);
      this.listeners?.onError({
        code,
        message,
        recoverable: !isFatal || isPermission || event.error === 'audio-capture',
      });
    };

    rec.onend = () => {
      if (
        token !== this.sessionToken ||
        this.recognition !== rec ||
        this.intentionalStop ||
        this.isPaused ||
        this.fatalError
      ) {
        return;
      }
      this.recognition = null;
      this.scheduleRestart(Ctor, language, this.errorOccurredInAttempt);
    };

    this.recognition = rec;
    if (isReconnect) {
      this.setState('reconnecting', 'Reconnecting browser speech recognition...');
    } else {
      this.setState('connecting', 'Starting browser speech recognition...');
    }

    try {
      rec.start();
    } catch {
      // Handle rapid restart InvalidStateError or transient start failure via bounded retry
      if (
        token !== this.sessionToken ||
        this.intentionalStop ||
        this.isPaused ||
        this.fatalError
      ) {
        return;
      }
      this.disposeRecognition('abort');
      this.scheduleRestart(Ctor, language, true);
    }
  }

  private scheduleRestart(
    Ctor: SpeechRecognitionConstructor,
    language: string,
    hadError: boolean
  ): void {
    if (this.intentionalStop || this.isPaused || this.fatalError) {
      return;
    }

    // Deduplicate: never stack multiple restart timers
    if (this.restartTimer !== null) {
      return;
    }

    const sessionDurationMs =
      this.sessionStartedAt !== null ? Date.now() - this.sessionStartedAt : 0;
    if (!hadError && this.sessionStartedAt !== null && sessionDurationMs >= STABLE_SESSION_MS) {
      this.consecutiveRestartAttempts = 0;
      this.lastRecoverableErrorCode = null;
    }

    if (this.consecutiveRestartAttempts >= MAX_CONSECUTIVE_RESTARTS) {
      const code = this.lastRecoverableErrorCode ?? 'SESSION_LIMIT';
      const message =
        code === 'NETWORK_ERROR'
          ? 'Browser speech recognition could not reconnect due to network errors. Check your connection and click Reconnect.'
          : 'Browser speech recognition stopped after repeated restart attempts. Click Reconnect to try again.';
      this.setState('error', message);
      this.listeners?.onError({
        code,
        message,
        recoverable: true,
      });
      return;
    }

    const attemptIndex = this.consecutiveRestartAttempts;
    this.consecutiveRestartAttempts += 1;

    const delayMs = Math.min(
      BASE_RESTART_DELAY_MS * Math.pow(2, attemptIndex),
      MAX_RESTART_DELAY_MS
    );

    const scheduledToken = this.sessionToken;
    this.setState('reconnecting', 'Reconnecting browser speech recognition...');

    this.restartTimer = window.setTimeout(() => {
      this.restartTimer = null;
      if (
        scheduledToken !== this.sessionToken ||
        this.intentionalStop ||
        this.isPaused ||
        this.fatalError
      ) {
        return;
      }
      this.launchRecognition(Ctor, language, true);
    }, delayMs);
  }

  private disposeRecognition(method: 'stop' | 'abort'): void {
    const current = this.recognition;
    if (!current) return;
    this.recognition = null;
    current.onstart = null;
    current.onresult = null;
    current.onerror = null;
    current.onend = null;
    try {
      current[method]();
    } catch {
      // ignore errors when recognition is already stopped/aborted
    }
  }

  private clearRestartTimer(): void {
    if (this.restartTimer !== null) {
      window.clearTimeout(this.restartTimer);
      this.restartTimer = null;
    }
  }

  private setState(next: AsrConnectionState, detail?: string): void {
    this.state = next;
    this.listeners?.onConnectionStateChange(next, detail);
  }
}
