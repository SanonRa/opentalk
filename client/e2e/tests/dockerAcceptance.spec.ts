import { expect, test } from '@playwright/test';

test('the Docker-served React app mounts and exposes primary navigation', async ({ page }) => {
  await page.goto('/');
  await expect(page).toHaveTitle(/OpenTalk/i);
  await expect(page.locator('#root')).not.toBeEmpty();
  await expect(page.getByRole('navigation', { name: 'Primary navigation' })).toBeVisible();
});
