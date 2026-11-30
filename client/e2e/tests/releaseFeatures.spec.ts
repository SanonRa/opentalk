import { expect, test } from '@playwright/test';

const APP_URL = '/opentalk/';

test('navigation, custom quick replies, browser TTS, and saved History work together', async ({ page }) => {
  await page.addInitScript(() => {
    (window as any).__spokenTexts = [];
    Object.defineProperty(window, 'speechSynthesis', {
      configurable: true,
      value: {
        speak(utterance: SpeechSynthesisUtterance) {
          (window as any).__spokenTexts.push(utterance.text);
          queueMicrotask(() => utterance.onstart?.(new Event('start')));
          setTimeout(() => utterance.onend?.(new Event('end')), 0);
        },
        cancel() {},
        getVoices() { return []; },
        addEventListener() {},
        removeEventListener() {},
      },
    });
    (window as any).SpeechSynthesisUtterance = class {
      text: string;
      lang = 'en-IN';
      rate = 1;
      pitch = 1;
      volume = 1;
      onstart: ((event: Event) => void) | null = null;
      onend: ((event: Event) => void) | null = null;
      onerror: ((event: Event) => void) | null = null;
      constructor(text: string) { this.text = text; }
    };
  });

  await page.goto(APP_URL);
  const nav = page.getByRole('navigation', { name: 'Primary navigation' });

  await nav.getByRole('button', { name: 'Replies' }).click();
  await expect(page.getByRole('heading', { name: 'Quick-Reply Templates' })).toBeVisible();

  const phrase = 'I need a moment to write my reply.';
  await page.getByLabel('Create a Quick Reply').fill(phrase);
  await page.getByRole('button', { name: 'Add', exact: true }).click();
  await expect(page.getByText(phrase, { exact: true })).toBeVisible();

  await nav.getByRole('button', { name: 'Talk' }).click();
  await page.getByRole('button', { name: phrase }).click();
  await expect(page.getByText(phrase, { exact: true }).first()).toBeVisible();
  await expect.poll(() => page.evaluate(() => (window as any).__spokenTexts)).toContain(phrase);

  await page.getByRole('button', { name: 'Save', exact: true }).click();
  await nav.getByRole('button', { name: 'History' }).click();
  await expect(page.getByRole('heading', { name: 'Saved Conversations' })).toBeVisible();
  await expect(page.getByText(phrase, { exact: true }).first()).toBeVisible();

  await page.reload();
  await page.getByRole('navigation', { name: 'Primary navigation' }).getByRole('button', { name: 'History' }).click();
  await expect(page.getByText(phrase, { exact: true }).first()).toBeVisible();
});
