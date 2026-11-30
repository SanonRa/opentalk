// Copyright (c) 2026. All rights reserved.

import {
  describe,
  it,
  expect,
  vi,
  beforeEach,
  afterEach,
} from 'vitest';
import {
  BrowserSpeechAsrProvider,
} from '../BrowserSpeechAsrProvider';
import type { AsrProviderListeners } from '../../../types/asr';

/* -------------------------------------------------------------
   Mock SpeechRecognition – tracks all created instances
   ------------------------------------------------------------- */
interface MockRecognitionInstance {
  continuous: boolean;
  interimResults: boolean;
  lang: string;
  maxAlternatives: number;
  start: ReturnType<typeof vi.fn>;
  stop: ReturnType<typeof vi.fn>;
  abort: ReturnType<typeof vi.fn>;
  onstart: (() => void) | null;
  onresult: ((e: any) => void) | null;
  onerror: ((e: any) => void) | null;
  onend: (() => void) | null;
}

let mockRecognitionInstance: MockRecognitionInstance;
let createdInstances: MockRecognitionInstance[] = [];
let useInstancePerConstruct = false;

function createMockRecognition(): MockRecognitionInstance {
  return {
    continuous: false,
    interimResults: false,
    lang: '',
    maxAlternatives: 1,
    start: vi.fn(),
    stop: vi.fn(),
    abort: vi.fn(),
    onstart: null,
    onresult: null,
    onerror: null,
    onend: null,
  };
}

class MockSpeechRecognition {
  constructor() {
    const inst = useInstancePerConstruct ? createMockRecognition() : mockRecognitionInstance;
    createdInstances.push(inst);
    mockRecognitionInstance = inst;
    // @ts-ignore – return as the recognizer
    return inst as any;
  }
}

/* -------------------------------------------------------------
   Common test setup
   ------------------------------------------------------------- */
describe('BrowserSpeechAsrProvider – edge‑case recovery', () => {
  beforeEach(() => {
    // provide a window object like in a browser
    (globalThis as any).window = globalThis;
    useInstancePerConstruct = false;
    createdInstances = [];
    mockRecognitionInstance = createMockRecognition();
    (globalThis as any).window.SpeechRecognition = MockSpeechRecognition;
    delete (globalThis as any).window.webkitSpeechRecognition;
  });

  afterEach(() => {
    vi.useRealTimers();
    delete (globalThis as any).window.SpeechRecognition;
    delete (globalThis as any).window.webkitSpeechRecognition;
    vi.restoreAllMocks();
  });

  /* ---------------------------------------------------------
     1️⃣ Permission denial – recoverable, no auto‑restart
        Manual reconnect must spin up a fresh instance.
     --------------------------------------------------------- */
  it('does not auto‑restart after permission denial but allows manual reconnect', async () => {
    vi.useFakeTimers();
    const provider = new BrowserSpeechAsrProvider();
    const listeners: AsrProviderListeners = {
      onPartialResult: vi.fn(),
      onFinalResult: vi.fn(),
      onConnectionStateChange: vi.fn(),
      onError: vi.fn(),
    };

    await provider.start({ language: 'en-IN' }, listeners);
    expect(createdInstances).toHaveLength(1);
    const first = createdInstances[0];

    // trigger permission error – implementation marks it recoverable
    first.onerror?.({ error: 'not-allowed', message: 'denied' });
    expect(provider.getConnectionState()).toBe('error');
    expect(listeners.onError).toHaveBeenCalledWith(
      expect.objectContaining({
        code: 'PERMISSION_DENIED',
        recoverable: true,
      })
    );

    // no restart should be scheduled
    vi.advanceTimersByTime(5000);
    expect(createdInstances).toHaveLength(1);

    // manual reconnect creates a fresh recognizer
    await provider.reconnect();
    expect(createdInstances).toHaveLength(2);
    const second = createdInstances[1];
    second.onstart?.();
    expect(listeners.onConnectionStateChange).toHaveBeenCalledWith(
      'connected',
      expect.any(String)
    );
    expect(provider.getConnectionState()).toBe('connected');
  });

  /* ---------------------------------------------------------
     2️⃣ Audio‑capture failure – recoverable, no auto‑restart
     --------------------------------------------------------- */
  it('does not auto‑restart after audio‑capture failure but allows manual reconnect', async () => {
    vi.useFakeTimers();
    const provider = new BrowserSpeechAsrProvider();
    const listeners: AsrProviderListeners = {
      onPartialResult: vi.fn(),
      onFinalResult: vi.fn(),
      onConnectionStateChange: vi.fn(),
      onError: vi.fn(),
    };

    await provider.start({ language: 'en-IN' }, listeners);
    const first = createdInstances[0];
    expect(createdInstances).toHaveLength(1);

    // audio‑capture error is also marked recoverable in the current code
    first.onerror?.({ error: 'audio-capture', message: 'mic missing' });
    expect(provider.getConnectionState()).toBe('error');
    expect(listeners.onError).toHaveBeenCalledWith(
      expect.objectContaining({
        code: 'UNKNOWN',
        recoverable: true,
      })
    );

    vi.advanceTimersByTime(5000);
    expect(createdInstances).toHaveLength(1);

    await provider.reconnect();
    expect(createdInstances).toHaveLength(2);
    const second = createdInstances[1];
    second.onstart?.();
    expect(provider.getConnectionState()).toBe('connected');
  });

  /* ---------------------------------------------------------
     3️⃣ Unsupported language – fatal, not recoverable
     --------------------------------------------------------- */
  it('handles unsupported‑language error as fatal and non‑recoverable', async () => {
    vi.useFakeTimers();
    const provider = new BrowserSpeechAsrProvider();
    const listeners: AsrProviderListeners = {
      onPartialResult: vi.fn(),
      onFinalResult: vi.fn(),
      onConnectionStateChange: vi.fn(),
      onError: vi.fn(),
    };

    await provider.start({ language: 'xx-XX' }, listeners);
    const first = createdInstances[0];
    expect(createdInstances).toHaveLength(1);

    first.onerror?.({ error: 'language-not-supported', message: '' });
    expect(provider.getConnectionState()).toBe('error');
    expect(listeners.onError).toHaveBeenCalledWith(
      expect.objectContaining({
        recoverable: false,
      })
    );

    vi.advanceTimersByTime(5000);
    expect(createdInstances).toHaveLength(1);

    // reconnect still works – UI allows user‑initiated retry
    await provider.reconnect();
    expect(createdInstances).toHaveLength(2);
  });

  /* ---------------------------------------------------------
     4️⃣ Pending restart cancellation (pause / stop)
     --------------------------------------------------------- */
  it('cancels a pending restart when paused', async () => {
    vi.useFakeTimers();
    const provider = new BrowserSpeechAsrProvider();
    const listeners: AsrProviderListeners = {
      onPartialResult: vi.fn(),
      onFinalResult: vi.fn(),
      onConnectionStateChange: vi.fn(),
      onError: vi.fn(),
    };

    await provider.start({ language: 'en-IN' }, listeners);
    const first = createdInstances[0];
    first.onend?.(); // schedule restart
    expect(provider.getConnectionState()).toBe('reconnecting');
    provider.pause();
    expect(provider.getConnectionState()).toBe('paused');
    vi.advanceTimersByTime(5000);
    expect(createdInstances).toHaveLength(1);
  });

  it('cancels a pending restart when stopped', async () => {
    vi.useFakeTimers();
    const provider = new BrowserSpeechAsrProvider();
    const listeners: AsrProviderListeners = {
      onPartialResult: vi.fn(),
      onFinalResult: vi.fn(),
      onConnectionStateChange: vi.fn(),
      onError: vi.fn(),
    };

    await provider.start({ language: 'en-IN' }, listeners);
    const first = createdInstances[0];
    first.onend?.(); // schedule restart
    provider.stop();
    expect(provider.getConnectionState()).toBe('idle');
    vi.advanceTimersByTime(5000);
    expect(createdInstances).toHaveLength(1);
  });

  /* ---------------------------------------------------------
     5️⃣ Duplicate restart prevention
     --------------------------------------------------------- */
  it('schedules only one restart timer despite rapid onend events', async () => {
    vi.useFakeTimers();
    const provider = new BrowserSpeechAsrProvider();
    const listeners: AsrProviderListeners = {
      onPartialResult: vi.fn(),
      onFinalResult: vi.fn(),
      onConnectionStateChange: vi.fn(),
      onError: vi.fn(),
    };

    await provider.start({ language: 'en-IN' }, listeners);
    const first = createdInstances[0];
    // fire onend twice quickly
    first.onend?.();
    first.onend?.();
    // fast‑forward to the first scheduled delay (250 ms)
    vi.advanceTimersByTime(250);
    expect(createdInstances).toHaveLength(2);
  });

  /* ---------------------------------------------------------
     6️⃣ Stale callback protection – old callbacks must not affect new session
     --------------------------------------------------------- */
  it('ignores callbacks from a disposed recognizer after a reconnect', async () => {
    vi.useFakeTimers();
    const provider = new BrowserSpeechAsrProvider();
    const listeners: AsrProviderListeners = {
      onPartialResult: vi.fn(),
      onFinalResult: vi.fn(),
      onConnectionStateChange: vi.fn(),
      onError: vi.fn(),
    };

    await provider.start({ language: 'en-IN' }, listeners);
    const instanceA = createdInstances[0];
    const staleResult = instanceA.onresult;
    const staleError = instanceA.onerror;

    // schedule a restart via onend (non‑fatal)
    instanceA.onend?.();
    vi.advanceTimersByTime(250);
    expect(createdInstances).toHaveLength(2);
    const instanceB = createdInstances[1];
    // bring new instance online
    instanceB.onstart?.();
    expect(provider.getConnectionState()).toBe('connected');

    // invoke stale callbacks – they should be ignored
    staleResult?.({
      resultIndex: 0,
      results: {
        length: 1,
        0: {
          isFinal: true,
          length: 1,
          0: { transcript: 'stale', confidence: 0.9 },
        },
      },
    });
    staleError?.({ error: 'network', message: 'lost' });

    // Neither partial nor final result should be emitted, and no error
    expect(listeners.onPartialResult).not.toHaveBeenCalled();
    expect(listeners.onFinalResult).not.toHaveBeenCalled();
    expect(listeners.onError).not.toHaveBeenCalled();
    expect(provider.getConnectionState()).toBe('connected');
  });
});
