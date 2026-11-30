// E2E tests for Browser Speech ASR recovery scenarios using Playwright
import { test, expect } from '@playwright/test';

// Path to the built app â€“ adjust if needed (e.g., dev server at http://localhost:5173)
// Use relative navigation; baseURL is configured in Playwright config
const APP_URL = '/opentalk/';

// Inject a deterministic mock SpeechRecognition implementation before any script runs.
async function injectMock(page) {
  await page.addInitScript(() => {
    // Simple mock class that records callbacks and allows test code to trigger events.
    // Mock SpeechRecognition class with active-state tracking and global counters
class MockSpeechRecognition {
  constructor() {
    this.continuous = false;
    this.interimResults = false;
    this.lang = '';
    this.maxAlternatives = 1;
    this.onstart = null;
    this.onresult = null;
    this.onerror = null;
    this.onend = null;
    // Internal state flags
    this._active = false;          // Currently active (started and not yet ended)
    this._stopRequested = false;   // stop() called
    this._abortRequested = false;  // abort() called
    // Register instance globally for test control.
    (window.__mockSpeechRecognitionInstances = window.__mockSpeechRecognitionInstances || []).push(this);
  }
  start() {
    this._started = true;
    this._active = true;
    // Update global active counters
    window.__mockSpeech._activeCount = (window.__mockSpeech._activeCount || 0) + 1;
    if ((window.__mockSpeech._activeCount || 0) > (window.__mockSpeech._maxActive || 0)) {
      window.__mockSpeech._maxActive = window.__mockSpeech._activeCount;
    }
    if (this.onstart) this.onstart();
  }
  stop() {
    this._stopped = true;
    this._stopRequested = true;
    // Do NOT trigger onend here; end will be simulated via emitEnd.
  }
  abort() {
    this._aborted = true;
    this._abortRequested = true;
    // Do NOT trigger onend here; end will be simulated via emitEnd.
  }
}

// Expose constructor under both names used by the provider.
window.SpeechRecognition = MockSpeechRecognition;
window.webkitSpeechRecognition = MockSpeechRecognition;

// Helper API for the test to drive the mock.
window.__mockSpeech = {
  // Emit a successful result to the most recent instance.
  emitResult(transcript) {
    const inst = (window.__mockSpeechRecognitionInstances || []).slice(-1)[0];
    if (!inst || !inst.onresult) return;
    const event = {
      resultIndex: 0,
      results: {
        length: 1,
        0: {
          isFinal: true,
          length: 1,
          0: { transcript, confidence: 0.9 },
        },
      },
    };
    inst.onresult(event);
  },
  // Emit an error event.
  emitError(error) {
    const inst = (window.__mockSpeechRecognitionInstances || []).slice(-1)[0];
    if (!inst || !inst.onerror) return;
    const ev = { error, message: '' };
    inst.onerror(ev);
  },
  // Emit end of session.
  emitEnd() {
    const inst = (window.__mockSpeechRecognitionInstances || []).slice(-1)[0];
    if (!inst) return;
    // Mark instance inactive and update counters
    if (inst._active) {
      inst._active = false;
      window.__mockSpeech._activeCount = Math.max(0, (window.__mockSpeech._activeCount || 1) - 1);
    }
    if (inst.onend) inst.onend();
  },
  // Query internal state for debugging.
  getInstances() { return window.__mockSpeechRecognitionInstances || []; },
  // Return only currently active instances.
  getActiveInstances() { return (window.__mockSpeechRecognitionInstances || []).filter(i => i._active); },
  // Return the maximum concurrent active instances observed.
  getMaxActiveInstances() { return window.__mockSpeech._maxActive || 0; },
};
  });
}

// Helper to locate UI buttons based on their accessible name.
async function clickButton(page, name) {
  const btn = page.getByRole('button', { name });
  await expect(btn).toBeVisible();
  await btn.click();
}

test.describe('Browser Speech ASR recovery', () => {

  test.beforeEach(async ({ page }) => {
    await injectMock(page);
    await page.goto(APP_URL);

    await page.getByRole('button', { name: /Start Conversation/i }).click();

    await expect(
      page.getByRole('button', { name: /Start Listening/i })
    ).toBeVisible();
  });

  test('Normal transcription', async ({ page }) => {
    await clickButton(page, 'Start Listening');
    // Simulate a result.
    await page.evaluate(() => window.__mockSpeech.emitResult('hello world'));
    // The UI should display the transcribed text somewhere â€“ look for the text in the transcript area.
    await expect(page.locator('text=hello world').first()).toBeVisible();
  });

  // Permission denied shows retry and manual retry works
  test('Permission denied shows retry and manual retry works', async ({ page }) => {
    await clickButton(page, 'Start Listening');
    await page.evaluate(() => window.__mockSpeech.emitError('not-allowed'));
    // Simulate the end of the recognition session after error
    await page.evaluate(() => window.__mockSpeech.emitEnd());
    // Retry button should appear.
    await expect(page.getByRole('button', { name: /Reconnect/i })).toBeVisible();
    await clickButton(page, 'Reconnect');
    // After reconnect, a new recognition instance should start; simulate a result.
    await page.evaluate(() => window.__mockSpeech.emitResult('after retry'));
    await expect(page.locator('text=after retry').first()).toBeVisible();
  });

  // Audio-capture error shows retry and manual retry works
  test('Audio-capture error shows retry and manual retry works', async ({ page }) => {
    await clickButton(page, 'Start Listening');
    await page.evaluate(() => window.__mockSpeech.emitError('audio-capture'));
    // Simulate end of session after error
    await page.evaluate(() => window.__mockSpeech.emitEnd());
    await expect(page.getByRole('button', { name: /Reconnect/i })).toBeVisible();
    await clickButton(page, 'Reconnect');
    await page.evaluate(() => window.__mockSpeech.emitResult('audio retry'));
    await expect(page.locator('text=audio retry').first()).toBeVisible();
    // Verify max active instances never exceeded one
    const maxActive = await page.evaluate(() => window.__mockSpeech.getMaxActiveInstances());
    expect(maxActive).toBeLessThanOrEqual(1);
  });

  test('Unsupported language error does not show retry', async ({ page }) => {
    await clickButton(page, 'Start Listening');
    await page.evaluate(() => window.__mockSpeech.emitError('language-not-supported'));
    // No reconnect button should be present.
    await expect(page.getByRole('button', { name: /Reconnect/i })).toBeHidden();
  });

  test('Automatic onend recovery restarts recognition', async ({ page }) => {
    await clickButton(page, 'Start Listening');
    // Emit end without error; provider should autoâ€‘restart.
    await page.evaluate(() => window.__mockSpeech.emitEnd());
    // Wait for the restart delay (BASE_RESTART_DELAY_MS is 250ms) and for the new instance to be created
    await page.waitForFunction(() => (window.__mockSpeech.getInstances() || []).length >= 2);
    // A new instance should have been created; verify by sending a result.
    await page.evaluate(() => window.__mockSpeech.emitResult('recovered after end'));
    await expect(page.locator('text=recovered after end').first()).toBeVisible();
  });

  test('Pause, resume, and repeated start/stop', async ({ page }) => {
    await clickButton(page, 'Start Listening');
    await clickButton(page, 'Pause');
    // While paused, emitting a result should have no effect.
    await page.evaluate(() => window.__mockSpeech.emitResult('while paused'));
    await expect(page.locator('text=while paused')).toBeHidden();
    await clickButton(page, 'Resume');
    await page.evaluate(() => window.__mockSpeech.emitResult('after resume'));
    await expect(page.locator('text=after resume').first()).toBeVisible();
    // Stop then start again.
    await clickButton(page, 'Stop');
    await clickButton(page, 'Start Listening');
    await page.evaluate(() => window.__mockSpeech.emitResult('new session'));
    await expect(page.locator('text=new session').first()).toBeVisible();
  });

  test('Stale callbacks are ignored after reconnect', async ({ page }) => {
    await clickButton(page, 'Start Listening');
    // Capture the current instance ID via a helper.
    const firstId = await page.evaluate(() => window.__mockSpeech.getInstances().length);
    // Trigger error that shows retry.
    await page.evaluate(() => window.__mockSpeech.emitError('not-allowed'));
    await clickButton(page, 'Reconnect');
    // After reconnect a new instance exists.
    const secondId = await page.evaluate(() => window.__mockSpeech.getInstances().length);
    // Emit a result on the *first* (stale) instance manually.
    await page.evaluate(() => {
      const firstInst = window.__mockSpeech.getInstances()[0];
      if (firstInst && firstInst.onresult) {
        const ev = {
          resultIndex: 0,
          results: { length: 1, 0: { isFinal: true, length: 1, 0: { transcript: 'stale', confidence: 0.9 } } },
        } as any;
        firstInst.onresult(ev);
      }
    });
    // The UI should NOT show the stale transcript.
    await expect(page.locator('text=stale')).toBeHidden();
    // Emit a result on the fresh instance.
    await page.evaluate(() => window.__mockSpeech.emitResult('fresh'));
    await expect(page.locator('text=fresh').first()).toBeVisible();
  });

  test('Only one active recognition session at a time', async ({ page }) => {
    await clickButton(page, 'Start Listening');
    // Capture the count of instances after start.
    const activeCount1 = await page.evaluate(() => window.__mockSpeech.getActiveInstances().length);
    expect(activeCount1).toBe(1);
    // Trigger a reconnect (which internally stops the old instance and starts a new one).
    await page.evaluate(() => window.__mockSpeech.emitError('not-allowed'));
    await clickButton(page, 'Reconnect');
    const count2 = await page.evaluate(() => window.__mockSpeech.getInstances().length);
    // There should still be only one *active* instance; the mock keeps past instances, so we check that the latest is the only one receiving callbacks.
    // Verify that the previous instance's onresult is no longer called.
    await page.evaluate(() => {
      const prev = window.__mockSpeech.getInstances()[0];
      if (prev && prev.onresult) {
        const ev = { resultIndex: 0, results: { length: 1, 0: { isFinal: true, length: 1, 0: { transcript: 'old', confidence: 0.9 } } } } as any;
        prev.onresult(ev);
      }
    });
    await expect(page.locator('text=old')).toBeHidden();
    // New instance works.
    await page.evaluate(() => window.__mockSpeech.emitResult('new'));
    await expect(page.locator('text=new').first()).toBeVisible();
  });
});
