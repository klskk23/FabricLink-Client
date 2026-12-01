import { expect, test } from "@playwright/test";
import { launch, nav } from "./helpers";

test.describe("English system language", () => {
  test.use({ locale: "en-GB" });
  test("uses English", async ({ page }) => {
    await launch(page);
    await expect(nav(page, "Connection")).toBeVisible();
    await expect(page.getByTestId("status-title")).toHaveText("Not connected");
    await expect(page.getByTestId("primary-action")).toHaveText("Connect");
    await expect(page.locator("html")).toHaveAttribute("lang", "en");
  });
});

test.describe("Chinese system language", () => {
  test.use({ locale: "zh-CN" });
  test("uses Chinese", async ({ page }) => {
    await launch(page, { errors: { vpn_connect: { code: "node_offline", message: "removed" } } });
    await expect(page.locator("html")).toHaveAttribute("lang", "zh-CN");
    await expect(nav(page, "连接")).toBeVisible();
    await expect(nav(page, "诊断")).toBeVisible();
    await expect(page.getByTestId("status-title")).toHaveText("未连接");
    await expect(page.getByText("将连接到 Singapore")).toBeVisible();
    await expect(page.getByText("2 个节点")).toBeVisible();
    await page.getByTestId("primary-action").click();
    await expect(page.getByRole("alert")).toHaveText("该节点已被管理员移除，请选择其他节点。");
    await nav(page, "设置").click();
    await expect(page.getByRole("region", { name: "语言" })).toContainText("简体中文");
  });

  test("onboarding in Chinese", async ({ page }) => {
    await launch(page, { onboarded: false });
    await expect(page.getByRole("heading", { name: "输入企业号" })).toBeVisible();
    await page.getByLabel("企业号").fill("Acme0001");
    await page.getByRole("button", { name: "下一步" }).click();
    await expect(page.getByTestId("enterprise-summary")).toHaveText("Acme0001 · 3 个节点");
  });
});

test.describe("Traditional Chinese falls back to simplified Chinese", () => {
  test.use({ locale: "zh-TW" });
  test("uses Chinese", async ({ page }) => {
    await launch(page);
    await expect(page.getByTestId("status-title")).toHaveText("未连接");
  });
});
