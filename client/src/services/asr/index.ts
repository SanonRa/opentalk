import { AsrProviderMode } from '../../types/asr';
import { BrowserSpeechAsrProvider, getSpeechRecognitionConstructor } from './BrowserSpeechAsrProvider';

export { BrowserSpeechAsrProvider, getSpeechRecognitionConstructor };

export function isBrowserSpeechSupported(): boolean {
  return getSpeechRecognitionConstructor() !== null;
}

export function getDefaultAsrProviderMode(): AsrProviderMode {
  return 'browser-speech';
}

export function createAsrProvider(): BrowserSpeechAsrProvider {
  return new BrowserSpeechAsrProvider();
}

export async function checkAllProvidersAvailability() {
  return [await createAsrProvider().checkAvailability()];
}
