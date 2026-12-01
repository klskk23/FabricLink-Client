import { expect, test } from "@playwright/test";
import { callsOf, connectNow, launch, nav } from "./helpers";

test.describe("settings", () => {
  test("shows the account and about information", async ({ page }) => {
    await launch(page);
    await nav(page, "Settings").click();
    const account = page.getByRole("region", { name: "Account" });
    await expect(account).toContainText("Acme0001");
    await expect(account).toContainText("2 servers");
    await expect(account).toContainText("alice");
    await expect(page.getByTestId("version")).toHaveText("FabricLink 0.1.0");
    // The client API address is not shown (less help for brute-forcing codes).
    await expect(page.getByRole("region", { name: "About" })).not.toContainText("example.com");
    await expect(page.getByRole("region", { name: "Language" })).toContainText("English");
  });

  test("auto-connect switch", async ({ page }) => {
    await launch(page);
    await nav(page, "Settings").click();
    const sw = page.getByRole("switch", { name: "Connect automatically after login" });
    await expect(sw).not.toBeChecked();
    await sw.click();
    await expect(sw).toBeChecked();
    await expect(sw).toBeEnabled();
    expect(await callsOf(page, "set_auto_connect")).toEqual([{ enabled: true }]);
    await sw.click();
    await expect(sw).not.toBeChecked();
    expect(await callsOf(page, "set_auto_connect")).toEqual([{ enabled: true }, { enabled: false }]);
  });

  test("a failing auto-connect change is reported and not applied", async ({ page }) => {
    await launch(page, { errors: { set_auto_connect: { code: "autostart", message: "denied" } } });
    await nav(page, "Settings").click();
    const sw = page.getByRole("switch", { name: "Connect automatically after login" });
    await sw.click();
    await expect(page.getByRole("alert")).toHaveText("Couldn’t change the login item.");
    await expect(sw).not.toBeChecked();
  });

  test("sign out asks first, then returns to onboarding", async ({ page }) => {
    await launch(page);
    await nav(page, "Settings").click();
    await page.getByRole("button", { name: "Sign out of enterprise" }).click();
    const dialog = page.getByRole("alertdialog", { name: "Sign out of the enterprise?" });
    await expect(dialog).toBeVisible();
    await dialog.getByRole("button", { name: "Cancel" }).click();
    await expect(dialog).toHaveCount(0);
    expect(await callsOf(page, "logout")).toHaveLength(0);

    await page.getByRole("button", { name: "Sign out of enterprise" }).click();
    await page.getByRole("alertdialog").getByRole("button", { name: "Disconnect and sign out" }).click();
    await expect(page.getByRole("heading", { name: "Enter your enterprise code" })).toBeVisible();
    expect(await callsOf(page, "logout")).toHaveLength(1);
  });

  test("switch account keeps the enterprise", async ({ page }) => {
    await launch(page);
    await nav(page, "Settings").click();
    await page.getByRole("button", { name: "Switch account" }).click();
    const dialog = page.getByRole("alertdialog", { name: "Switch VPN account" });
    await expect(dialog.getByLabel("Username")).toHaveValue("alice");
    const save = dialog.getByRole("button", { name: "Save", exact: true });
    await expect(save).toBeDisabled();
    await dialog.getByLabel("Username").fill("bob");
    await dialog.getByLabel("Password", { exact: true }).fill("new-secret");
    await save.click();
    await expect(dialog).toBeHidden();
    const account = page.getByRole("region", { name: "Account" });
    await expect(account).toContainText("bob");
    await expect(account).toContainText("Acme0001");
    expect(await callsOf(page, "switch_account")).toEqual([{ username: "bob", password: "new-secret" }]);
    expect(await callsOf(page, "logout")).toEqual([]);
  });

  test("switching account while connected reconnects", async ({ page }) => {
    await launch(page);
    await connectNow(page);
    await nav(page, "Settings").click();
    await page.getByRole("button", { name: "Switch account" }).click();
    const dialog = page.getByRole("alertdialog", { name: "Switch VPN account" });
    await expect(dialog).toContainText("reconnected with the new account");
    await dialog.getByLabel("Username").fill("carol");
    await dialog.getByLabel("Password", { exact: true }).fill("secret");
    await dialog.getByRole("button", { name: "Save and reconnect" }).click();
    await expect(dialog).toBeHidden();
    await nav(page, "Connection").click();
    await expect(page.getByTestId("status-title")).toHaveText("Connected securely");
  });

  test("sign out is labelled as leaving the enterprise", async ({ page }) => {
    await launch(page);
    await nav(page, "Settings").click();
    await expect(page.getByRole("button", { name: "Sign out of enterprise" })).toBeVisible();
  });
});
