import { expect, type Page } from "@playwright/test";
import { installMock, type MockConfig } from "./mock";

/** Opens the app with the mock backend. */
export async function launch(page: Page, config: MockConfig = {}): Promise<void> {
  await page.addInitScript(installMock, config);
  await page.goto("/");
}

/** Arguments of every call of a command so far. */
export async function callsOf(page: Page, cmd: string): Promise<Record<string, unknown>[]> {
  return page.evaluate((c) => window.__mock.calls.filter((x) => x.cmd === c).map((x) => x.args), cmd);
}

export async function clipboard(page: Page): Promise<string[]> {
  return page.evaluate(() => window.__mock.clipboard);
}

export async function setStatus(page: Page, patch: Record<string, unknown>): Promise<void> {
  await page.evaluate((p) => window.__mock.setStatus(p), patch);
}

export async function setView(page: Page, patch: Record<string, unknown>): Promise<void> {
  await page.evaluate((p) => window.__mock.setView(p), patch);
}

export function nav(page: Page, name: string | RegExp) {
  return page.getByRole("navigation").getByRole("button", { name });
}

/** Connects with the primary button and waits for "connected". */
export async function connectNow(page: Page): Promise<void> {
  await page.getByTestId("primary-action").click();
  await expect(page.getByTestId("status-title")).toHaveText("Connected securely");
}
