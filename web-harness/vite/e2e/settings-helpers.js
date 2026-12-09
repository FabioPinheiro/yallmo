import { expect } from '@playwright/test';

export const settingsPanel = page => page.getByRole('dialog', { name: 'Controls & settings', exact: true });
export async function openSettings(page) {
  if (!await settingsPanel(page).isVisible()) await page.locator('#open-settings').click();
  await expect(settingsPanel(page)).toBeVisible();
}
export async function closeSettings(page) {
  await page.getByRole('button', { name: 'Close settings', exact: true }).click();
  await expect(settingsPanel(page)).toBeHidden();
}
export async function selectAgent(page, agent) {
  await openSettings(page);
  await page.locator('#configured-agent').selectOption(agent);
  await closeSettings(page);
}
