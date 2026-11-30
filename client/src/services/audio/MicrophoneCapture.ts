// Copyright (c) 2026. All rights reserved.

export type PcmAudioCallback = (pcm16: ArrayBuffer, float32?: Float32Array) => void;

/**
 * MicrophoneCapture with AudioWorkletNode support and graceful ScriptProcessorNode fallback.
 * Captures 16 kHz mono linear audio for both local on-device inference (Float32Array)
 * and cloud WebSocket streaming (Int16 PCM).
 */
export class MicrophoneCapture {
  private mediaStream: MediaStream | null = null;
  private audioContext: AudioContext | null = null;
  private sourceNode: MediaStreamAudioSourceNode | null = null;
  private workletNode: AudioWorkletNode | null = null;
  private processorNode: ScriptProcessorNode | null = null;
  private muted = false;
  private running = false;
  private resamplePhase = 0;
  private lastResampleSample = 0;
  private hasLastResampleSample = false;

  constructor(private readonly targetSampleRate = 16000) {}

  public async start(onAudioChunk: PcmAudioCallback): Promise<void> {
    if (this.running) return;

    if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) {
      throw new Error('Browser does not support microphone capture (navigator.mediaDevices.getUserMedia).');
    }

    this.mediaStream = await navigator.mediaDevices.getUserMedia({
      audio: {
        channelCount: 1,
        echoCancellation: true,
        noiseSuppression: true,
        autoGainControl: true,
      },
      video: false,
    });

    const AudioCtx =
      window.AudioContext ||
      (window as unknown as { webkitAudioContext: typeof AudioContext }).webkitAudioContext;
    this.audioContext = new AudioCtx();

    if (this.audioContext.state === 'suspended') {
      await this.audioContext.resume();
    }

    this.sourceNode = this.audioContext.createMediaStreamSource(this.mediaStream);

    let workletInitialized = false;
    if (this.audioContext.audioWorklet && typeof this.audioContext.audioWorklet.addModule === 'function') {
      try {
        const baseUrl = (import.meta.env.BASE_URL || '/').replace(/\/+$/, '');
        await this.audioContext.audioWorklet.addModule(`${baseUrl}/worklets/pcm-capture-processor.js`);
        this.workletNode = new AudioWorkletNode(this.audioContext, 'pcm-capture-processor', {
          processorOptions: {
            targetSampleRate: this.targetSampleRate,
            bufferSize: 2048,
          },
        });
        this.workletNode.port.onmessage = (event) => {
          if (!this.running || this.muted) return;
          const { pcm16Chunk, float32Chunk } = event.data;
          if (pcm16Chunk) {
            const f32 = float32Chunk ? new Float32Array(float32Chunk) : undefined;
            onAudioChunk(pcm16Chunk, f32);
          }
        };
        this.sourceNode.connect(this.workletNode);
        this.workletNode.connect(this.audioContext.destination);
        workletInitialized = true;
      } catch {
        // Fallback to ScriptProcessorNode
        workletInitialized = false;
      }
    }

    if (!workletInitialized) {
      this.processorNode = this.audioContext.createScriptProcessor(4096, 1, 1);
      const inputSampleRate = this.audioContext.sampleRate;

      this.processorNode.onaudioprocess = (event: AudioProcessingEvent) => {
        if (!this.running || this.muted) return;
        const inputChannel = event.inputBuffer.getChannelData(0);
        const { pcm16, float32 } = this.downsampleAudio(
          inputChannel,
          inputSampleRate,
          this.targetSampleRate
        );
        if (pcm16.byteLength > 0) {
          onAudioChunk(pcm16, float32);
        }
      };

      this.sourceNode.connect(this.processorNode);
      this.processorNode.connect(this.audioContext.destination);
    }

    this.running = true;
    this.muted = false;
    this.resamplePhase = 0;
    this.lastResampleSample = 0;
    this.hasLastResampleSample = false;
  }

  public setMuted(muted: boolean): void {
    this.muted = muted;
    if (this.workletNode) {
      this.workletNode.port.postMessage({ muted });
    }
    if (this.mediaStream) {
      this.mediaStream.getAudioTracks().forEach((track) => {
        track.enabled = !muted;
      });
    }
  }

  public isMuted(): boolean {
    return this.muted;
  }

  public isRunning(): boolean {
    return this.running;
  }

  public async stop(): Promise<void> {
    this.running = false;
    this.muted = false;
    this.resamplePhase = 0;
    this.lastResampleSample = 0;
    this.hasLastResampleSample = false;

    if (this.workletNode) {
      try {
        this.workletNode.disconnect();
      } catch {
        // ignore
      }
      this.workletNode = null;
    }

    if (this.processorNode) {
      this.processorNode.onaudioprocess = null;
      try {
        this.processorNode.disconnect();
      } catch {
        // ignore
      }
      this.processorNode = null;
    }

    if (this.sourceNode) {
      try {
        this.sourceNode.disconnect();
      } catch {
        // ignore
      }
      this.sourceNode = null;
    }

    if (this.audioContext) {
      try {
        await this.audioContext.close();
      } catch {
        // ignore
      }
      this.audioContext = null;
    }

    if (this.mediaStream) {
      this.mediaStream.getTracks().forEach((track) => track.stop());
      this.mediaStream = null;
    }
  }

  private downsampleAudio(
    input: Float32Array,
    inputRate: number,
    outputRate: number
  ): { pcm16: ArrayBuffer; float32: Float32Array } {
    if (outputRate >= inputRate) {
      const pcm16 = new ArrayBuffer(input.length * 2);
      const view = new DataView(pcm16);
      const float32 = new Float32Array(input.length);
      for (let i = 0; i < input.length; i++) {
        const clamped = Math.max(-1, Math.min(1, input[i]));
        float32[i] = clamped;
        view.setInt16(i * 2, clamped < 0 ? clamped * 0x8000 : clamped * 0x7fff, true);
      }
      return { pcm16, float32 };
    }

    const inLen = input.length;
    const ratio = inputRate / outputRate;
    let t = this.resamplePhase;
    const prevSample = this.hasLastResampleSample ? this.lastResampleSample : input[0];

    // Estimate output length based on phase
    const outputSamples: number[] = [];

    while (t < inLen) {
      const i0 = Math.floor(t);
      const frac = t - i0;
      const s0 = i0 === 0 && this.hasLastResampleSample ? prevSample : input[Math.max(0, i0)];
      const s1 = i0 + 1 < inLen ? input[i0 + 1] : input[i0];
      const interpolated = s0 + frac * (s1 - s0);
      outputSamples.push(Math.max(-1, Math.min(1, interpolated)));
      t += ratio;
    }

    this.resamplePhase = t - inLen;
    this.lastResampleSample = input[inLen - 1];
    this.hasLastResampleSample = true;

    const outputLength = outputSamples.length;
    const pcm16 = new ArrayBuffer(outputLength * 2);
    const view = new DataView(pcm16);
    const float32 = new Float32Array(outputLength);

    for (let i = 0; i < outputLength; i++) {
      const s = outputSamples[i];
      float32[i] = s;
      view.setInt16(i * 2, s < 0 ? s * 0x8000 : s * 0x7fff, true);
    }

    return { pcm16, float32 };
  }
}
