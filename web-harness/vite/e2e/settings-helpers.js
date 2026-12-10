import { expect } from '@playwright/test';

export const settingsPanel = page => page.locator('#settings-drawer');
export async function openSettings(page) {
  if (!await settingsPanel(page).isVisible()) await page.locator('#open-settings').click();
  await expect(settingsPanel(page)).toBeVisible();
}
export async function closeSettings(page) {
  const close = page.getByRole('button', { name: 'Close settings', exact: true });
  if (await close.isVisible()) {
    await close.click();
    await expect(settingsPanel(page)).toBeHidden();
  } else await expect(settingsPanel(page)).toBeVisible();
}
export async function selectAgent(page, agent) {
  await openSettings(page);
  await page.locator('#configured-agent').selectOption(agent);
  await closeSettings(page);
}
