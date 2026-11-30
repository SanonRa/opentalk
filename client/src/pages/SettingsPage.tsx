import React from 'react';
import { Sun, Moon, Contrast, Volume2, Shield } from 'lucide-react';
import { CAPTION_COLOR_PRESETS, SUPPORTED_LANGUAGES } from '../data/defaults';
import { useOpenTalk } from '../engine/ConversationContext';
import { CaptionSize, UiTextSize } from '../types/settings';

export const SettingsPage: React.FC = () => {
  const {
    settings,
    updateSettings,
    availableVoices,
    speakMessageAloud,
    clearAllHistory,
    history,
  } = useOpenTalk();
  return (
    <div className="space-y-6">
      <div>
        <h1 className="text-2xl font-extrabold tracking-tight">Settings & Accessibility</h1>
        <p className="mt-1 text-sm text-slate-600 dark:text-slate-400">
          Tailor caption readability, colour contrast, speech recognition, voice playback, and
          privacy controls.
        </p>
      </div>

      {/* 1. Theme & Contrast */}
      <section className="hc-card space-y-4 rounded-2xl border border-slate-200 bg-white p-5 shadow-sm dark:border-slate-800 dark:bg-slate-900">
        <h2 className="text-lg font-bold">Appearance & Accessibility</h2>

        {/* Theme */}
        <div className="grid grid-cols-2 gap-3">
          <button
            type="button"
            onClick={() => updateSettings((prev) => ({ ...prev, theme: 'light' }))}
            className={`flex min-h-[48px] items-center justify-center gap-2 rounded-xl border text-sm font-bold ${
              settings.theme === 'light'
                ? 'hc-accent-btn border-sky-600 bg-sky-600 text-white'
                : 'border-slate-300 dark:border-slate-700'
            }`}
          >
            <Sun className="h-4 w-4" aria-hidden="true" />
            <span>Light Theme</span>
          </button>
          <button
            type="button"
            onClick={() => updateSettings((prev) => ({ ...prev, theme: 'dark' }))}
            className={`flex min-h-[48px] items-center justify-center gap-2 rounded-xl border text-sm font-bold ${
              settings.theme === 'dark'
                ? 'hc-accent-btn border-sky-600 bg-sky-600 text-white'
                : 'border-slate-300 dark:border-slate-700'
            }`}
          >
            <Moon className="h-4 w-4" aria-hidden="true" />
            <span>Dark Theme</span>
          </button>
        </div>

        {/* High Contrast */}
        <div className="flex items-center justify-between gap-4 rounded-xl bg-slate-50 p-3.5 dark:bg-slate-950">
          <div className="flex items-center gap-2.5">
            <Contrast className="h-5 w-5 text-amber-500" aria-hidden="true" />
            <div>
              <div className="text-sm font-bold">High-Contrast Mode</div>
              <div className="text-xs text-slate-500 dark:text-slate-400">
                Pure black surfaces, white text, and high-visibility yellow focus & action highlights.
              </div>
            </div>
          </div>
          <button
            type="button"
            role="switch"
            aria-checked={settings.highContrast}
            onClick={() =>
              updateSettings((prev) => ({ ...prev, highContrast: !prev.highContrast }))
            }
            className={`min-h-[42px] min-w-[72px] rounded-xl px-4 text-sm font-bold ${
              settings.highContrast
                ? 'bg-yellow-400 text-black'
                : 'bg-slate-200 text-slate-800 dark:bg-slate-800 dark:text-slate-200'
            }`}
          >
            {settings.highContrast ? 'ON' : 'OFF'}
          </button>
        </div>

        {/* Caption Text Size */}
        <div>
          <span className="mb-2 block text-sm font-bold">Caption Text Size</span>
          <div className="grid grid-cols-4 gap-2">
            {(['md', 'lg', 'xl', '2xl'] as CaptionSize[]).map((sz) => (
              <button
                key={sz}
                type="button"
                onClick={() => updateSettings((prev) => ({ ...prev, captionSize: sz }))}
                className={`min-h-[46px] rounded-xl border text-sm font-bold uppercase ${
                  settings.captionSize === sz
                    ? 'hc-accent-btn border-sky-600 bg-sky-600 text-white'
                    : 'border-slate-300 dark:border-slate-700'
                }`}
              >
                {sz}
              </button>
            ))}
          </div>
        </div>

        {/* Interface Text Size */}
        <div>
          <span className="mb-2 block text-sm font-bold">Interface Text Size</span>
          <div className="grid grid-cols-3 gap-2">
            {(
              [
                { value: 'normal', label: 'Standard' },
                { value: 'large', label: 'Large' },
                { value: 'xlarge', label: 'Extra Large' },
              ] as Array<{ value: UiTextSize; label: string }>
            ).map((opt) => (
              <button
                key={opt.value}
                type="button"
                onClick={() =>
                  updateSettings((prev) => ({ ...prev, uiTextSize: opt.value }))
                }
                className={`min-h-[46px] rounded-xl border text-sm font-bold ${
                  settings.uiTextSize === opt.value
                    ? 'hc-accent-btn border-sky-600 bg-sky-600 text-white'
                    : 'border-slate-300 dark:border-slate-700'
                }`}
              >
                {opt.label}
              </button>
            ))}
          </div>
        </div>

        {/* Custom Caption Text & Background Colours */}
        <div className="space-y-3 border-t border-slate-200 pt-4 dark:border-slate-800">
          <div className="flex items-center justify-between">
            <span className="text-sm font-bold">Custom Caption Colours</span>
            <button
              type="button"
              role="switch"
              aria-checked={settings.useCustomCaptionColors}
              onClick={() =>
                updateSettings((prev) => ({
                  ...prev,
                  useCustomCaptionColors: !prev.useCustomCaptionColors,
                }))
              }
              className={`min-h-[38px] rounded-xl px-3.5 text-xs font-bold ${
                settings.useCustomCaptionColors
                  ? 'bg-sky-600 text-white'
                  : 'bg-slate-200 text-slate-800 dark:bg-slate-800 dark:text-slate-200'
              }`}
            >
              {settings.useCustomCaptionColors ? 'Enabled' : 'Theme Default'}
            </button>
          </div>

          <div className="grid gap-3 sm:grid-cols-2">
            <label className="flex items-center justify-between rounded-xl border border-slate-300 p-3 text-sm font-semibold dark:border-slate-700">
              <span>Caption Text Colour</span>
              <input
                type="color"
                value={settings.captionTextColor}
                onChange={(e) =>
                  updateSettings((prev) => ({
                    ...prev,
                    useCustomCaptionColors: true,
                    captionTextColor: e.target.value,
                  }))
                }
                className="h-9 w-14 cursor-pointer rounded border-0 bg-transparent"
              />
            </label>
            <label className="flex items-center justify-between rounded-xl border border-slate-300 p-3 text-sm font-semibold dark:border-slate-700">
              <span>Caption Background</span>
              <input
                type="color"
                value={settings.captionBgColor}
                onChange={(e) =>
                  updateSettings((prev) => ({
                    ...prev,
                    useCustomCaptionColors: true,
                    captionBgColor: e.target.value,
                  }))
                }
                className="h-9 w-14 cursor-pointer rounded border-0 bg-transparent"
              />
            </label>
          </div>

          <div className="flex flex-wrap gap-2">
            {CAPTION_COLOR_PRESETS.map((preset) => (
              <button
                key={preset.label}
                type="button"
                onClick={() =>
                  updateSettings((prev) => ({
                    ...prev,
                    highContrast: false,
                    useCustomCaptionColors: true,
                    captionBgColor: preset.bg,
                    captionTextColor: preset.text,
                  }))
                }
                style={{ backgroundColor: preset.bg, color: preset.text }}
                className="min-h-[38px] rounded-lg border border-slate-400/60 px-3 py-1.5 text-xs font-bold"
              >
                {preset.label}
              </button>
            ))}
          </div>
        </div>
      </section>

      {/* 2. Language & Speech Recognition Provider */}
      <section className="hc-card space-y-4 rounded-2xl border border-slate-200 bg-white p-5 shadow-sm dark:border-slate-800 dark:bg-slate-900">
        <h2 className="text-lg font-bold">Language &amp; Speech Recognition</h2>

        <div>
          <label htmlFor="settings-language" className="mb-1.5 block text-sm font-bold">
            Primary Spoken & Caption Language
          </label>
          <select
            id="settings-language"
            value={settings.language}
            onChange={(e) =>
              updateSettings((prev) => ({ ...prev, language: e.target.value }))
            }
            className="hc-surface min-h-[48px] w-full rounded-xl border border-slate-300 bg-slate-50 px-3.5 text-base font-semibold dark:border-slate-700 dark:bg-slate-950"
          >
            {SUPPORTED_LANGUAGES.map((lang) => (
              <option key={lang.code} value={lang.code}>
                {lang.nativeLabel} ({lang.code})
              </option>
            ))}
          </select>
        </div>

        <div className="rounded-xl border border-sky-200 bg-sky-50/70 p-4 text-sm dark:border-sky-900 dark:bg-sky-950/30">
          <div className="font-bold">Browser Speech (Web Speech API)</div>
          <p className="mt-1 text-xs leading-relaxed text-slate-600 dark:text-slate-300">
            OpenTalk uses your browser&apos;s built-in speech recognition. Browser support and any network processing depend on the browser and its configuration. Chrome is recommended.
          </p>
        </div>      </section>

      {/* 3. Text-to-Speech (TTS) Preferences */}
      <section className="hc-card space-y-4 rounded-2xl border border-slate-200 bg-white p-5 shadow-sm dark:border-slate-800 dark:bg-slate-900">
        <div className="flex items-center justify-between">
          <h2 className="text-lg font-bold">Text-to-Speech (TTS)</h2>
          <button
            type="button"
            onClick={() => speakMessageAloud('Hello, this is OpenTalk speaking aloud.')}
            className="inline-flex min-h-[40px] items-center gap-1.5 rounded-xl bg-sky-600 px-3.5 text-xs font-bold text-white hover:bg-sky-700"
          >
            <Volume2 className="h-4 w-4" aria-hidden="true" />
            <span>Test Voice</span>
          </button>
        </div>

        <div className="flex items-center justify-between rounded-xl bg-slate-50 p-3.5 dark:bg-slate-950">
          <div>
            <div className="text-sm font-bold">Speak Typed Replies Automatically</div>
            <div className="text-xs text-slate-500 dark:text-slate-400">
              Microphone is automatically paused while OpenTalk speaks to prevent echo.
            </div>
          </div>
          <button
            type="button"
            role="switch"
            aria-checked={settings.tts.enabled}
            onClick={() =>
              updateSettings((prev) => ({
                ...prev,
                tts: { ...prev.tts, enabled: !prev.tts.enabled },
              }))
            }
            className={`min-h-[40px] min-w-[68px] rounded-xl px-3.5 text-xs font-bold ${
              settings.tts.enabled
                ? 'bg-sky-600 text-white'
                : 'bg-slate-200 text-slate-800 dark:bg-slate-800 dark:text-slate-200'
            }`}
          >
            {settings.tts.enabled ? 'ON' : 'OFF'}
          </button>
        </div>

        <div>
          <label htmlFor="tts-voice-select" className="mb-1.5 block text-sm font-bold">
            Device Voice ({availableVoices.length} detected)
          </label>
          <select
            id="tts-voice-select"
            value={settings.tts.voiceURI}
            onChange={(e) =>
              updateSettings((prev) => ({
                ...prev,
                tts: { ...prev.tts, voiceURI: e.target.value },
              }))
            }
            className="hc-surface min-h-[48px] w-full rounded-xl border border-slate-300 bg-slate-50 px-3.5 text-sm font-semibold dark:border-slate-700 dark:bg-slate-950"
          >
            <option value="">Automatic (match selected language)</option>
            {availableVoices.map((voice) => (
              <option key={voice.voiceURI} value={voice.voiceURI}>
                {voice.name} ({voice.lang})
              </option>
            ))}
          </select>
        </div>

        <div className="grid gap-4 sm:grid-cols-2">
          <label className="space-y-1.5 text-sm font-bold">
            <div className="flex justify-between">
              <span>Speech Rate</span>
              <span>{settings.tts.rate.toFixed(1)}x</span>
            </div>
            <input
              type="range"
              min="0.6"
              max="1.6"
              step="0.1"
              value={settings.tts.rate}
              onChange={(e) =>
                updateSettings((prev) => ({
                  ...prev,
                  tts: { ...prev.tts, rate: Number(e.target.value) },
                }))
              }
              className="w-full accent-sky-600"
            />
          </label>

          <label className="space-y-1.5 text-sm font-bold">
            <div className="flex justify-between">
              <span>Voice Pitch</span>
              <span>{settings.tts.pitch.toFixed(1)}</span>
            </div>
            <input
              type="range"
              min="0.6"
              max="1.5"
              step="0.1"
              value={settings.tts.pitch}
              onChange={(e) =>
                updateSettings((prev) => ({
                  ...prev,
                  tts: { ...prev.tts, pitch: Number(e.target.value) },
                }))
              }
              className="w-full accent-sky-600"
            />
          </label>
        </div>
      </section>

      {/* 4. Privacy & Data Handling */}
      <section className="hc-card space-y-4 rounded-2xl border border-slate-200 bg-white p-5 shadow-sm dark:border-slate-800 dark:bg-slate-900">
        <div className="flex items-center gap-2">
          <Shield className="h-5 w-5 text-emerald-600 dark:text-emerald-400" aria-hidden="true" />
          <h2 className="text-lg font-bold">Privacy Controls</h2>
        </div>

        <p className="rounded-xl bg-slate-50 p-3.5 text-xs leading-relaxed text-slate-600 dark:bg-slate-950 dark:text-slate-300">
          Browser Speech is provided by your browser. Depending on browser settings, recognition may use an external speech service. OpenTalk stores only conversation text when you opt in to history.
        </p>

        <div className="flex items-center justify-between gap-4">
          <div>
            <div className="text-sm font-bold">Allow Local Conversation History</div>
            <div className="text-xs text-slate-500 dark:text-slate-400">
              Opt-in only. Stores text transcripts solely in this browser&apos;s localStorage.
            </div>
          </div>
          <button
            type="button"
            role="switch"
            aria-checked={settings.privacy.allowHistorySaving}
            onClick={() =>
              updateSettings((prev) => ({
                ...prev,
                privacy: {
                  ...prev.privacy,
                  allowHistorySaving: !prev.privacy.allowHistorySaving,
                  autoSaveOnEnd: !prev.privacy.allowHistorySaving
                    ? prev.privacy.autoSaveOnEnd
                    : false,
                },
              }))
            }
            className={`min-h-[40px] min-w-[68px] rounded-xl px-3.5 text-xs font-bold ${
              settings.privacy.allowHistorySaving
                ? 'bg-emerald-600 text-white'
                : 'bg-slate-200 text-slate-800 dark:bg-slate-800 dark:text-slate-200'
            }`}
          >
            {settings.privacy.allowHistorySaving ? 'ON' : 'OFF'}
          </button>
        </div>

        {settings.privacy.allowHistorySaving && (
          <div className="flex items-center justify-between gap-4 border-t border-slate-200 pt-3 dark:border-slate-800">
            <div>
              <div className="text-sm font-bold">Auto-Save Transcript When Stopping</div>
              <div className="text-xs text-slate-500 dark:text-slate-400">
                Automatically save text transcript to local history when you tap Stop.
              </div>
            </div>
            <button
              type="button"
              role="switch"
              aria-checked={settings.privacy.autoSaveOnEnd}
              onClick={() =>
                updateSettings((prev) => ({
                  ...prev,
                  privacy: {
                    ...prev.privacy,
                    autoSaveOnEnd: !prev.privacy.autoSaveOnEnd,
                  },
                }))
              }
              className={`min-h-[40px] min-w-[68px] rounded-xl px-3.5 text-xs font-bold ${
                settings.privacy.autoSaveOnEnd
                  ? 'bg-emerald-600 text-white'
                  : 'bg-slate-200 text-slate-800 dark:bg-slate-800 dark:text-slate-200'
              }`}
            >
              {settings.privacy.autoSaveOnEnd ? 'ON' : 'OFF'}
            </button>
          </div>
        )}

        <div className="flex items-center justify-between gap-4 border-t border-slate-200 pt-3 dark:border-slate-800">
          <div>
            <div className="text-sm font-bold">Always Show Microphone Status Banner</div>
            <div className="text-xs text-slate-500 dark:text-slate-400">
              Keeps the top status bar visible even when the microphone is off.
            </div>
          </div>
          <button
            type="button"
            role="switch"
            aria-checked={settings.privacy.showMicBannerAlways}
            onClick={() =>
              updateSettings((prev) => ({
                ...prev,
                privacy: {
                  ...prev.privacy,
                  showMicBannerAlways: !prev.privacy.showMicBannerAlways,
                },
              }))
            }
            className={`min-h-[40px] min-w-[68px] rounded-xl px-3.5 text-xs font-bold ${
              settings.privacy.showMicBannerAlways
                ? 'bg-sky-600 text-white'
                : 'bg-slate-200 text-slate-800 dark:bg-slate-800 dark:text-slate-200'
            }`}
          >
            {settings.privacy.showMicBannerAlways ? 'ON' : 'OFF'}
          </button>
        </div>

        {history.length > 0 && (
          <div className="border-t border-slate-200 pt-3 dark:border-slate-800">
            <button
              type="button"
              onClick={clearAllHistory}
              className="min-h-[44px] rounded-xl border border-rose-400 px-4 py-2 text-xs font-bold text-rose-700 hover:bg-rose-50 dark:border-rose-800 dark:text-rose-300 dark:hover:bg-rose-950"
            >
              Delete All Saved Conversations ({history.length})
            </button>
          </div>
        )}
      </section>
    </div>
  );
};
