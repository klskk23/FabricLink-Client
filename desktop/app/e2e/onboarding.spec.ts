import { expect, test } from "@playwright/test";
import { callsOf, launch } from "./helpers";

test.describe("onboarding", () => {
  test("enterprise code, then username and password, opens the main window", async ({ page }) => {
    await launch(page, { onboarded: false });
    await expect(page.getByRole("heading", { name: "Enter your enterprise code" })).toBeVisible();
    await expect(page.getByText("Step 1 of 2")).toBeVisible();

    await page.getByLabel("Enterprise code").fill("Acme0001");
    await page.getByRole("button", { name: "Next" }).click();

    await expect(page.getByRole("heading", { name: "Sign in" })).toBeVisible();
    await expect(page.getByTestId("enterprise-summary")).toHaveText("Acme0001 · 3 servers");

    // Back keeps the code.
    await page.getByRole("button", { name: "Back" }).click();
    await expect(page.getByLabel("Enterprise code")).toHaveValue("Acme0001");
    await page.getByRole("button", { name: "Next" }).click();

    await page.getByLabel("Username").fill("alice");
    const password = page.getByLabel("Password", { exact: true });
    await password.fill("secret");
    await expect(password).toHaveAttribute("type", "password");
    await page.getByRole("button", { name: "Show password" }).click();
    await expect(password).toHaveAttribute("type", "text");
    await page.getByRole("button", { name: "Hide password" }).click();
    await expect(password).toHaveAttribute("type", "password");

    await page.getByRole("button", { name: "Done" }).click();
    await expect(page.getByRole("heading", { name: "Connection", level: 1 })).toBeVisible();
    await expect(page.getByRole("radio", { name: "Singapore" })).toBeChecked();

    expect(await callsOf(page, "onboard_enterprise")).toEqual([{ code: "Acme0001" }, { code: "Acme0001" }]);
    expect(await callsOf(page, "onboard_credentials")).toEqual([{ username: "alice", password: "secret" }]);
  });

  test("unknown enterprise code shows a localised error", async ({ page }) => {
    await launch(page, { onboarded: false });
    const field = page.getByLabel("Enterprise code");
    await field.fill("Nope0000");
    await page.getByRole("button", { name: "Next" }).click();
    await expect(page.getByRole("alert")).toHaveText("No enterprise with this code. Check the code and try again.");
    await expect(field).toHaveAttribute("aria-invalid", "true");
    await expect(page.getByRole("heading", { name: "Enter your enterprise code" })).toBeVisible();
  });

  test("error details reveal the technical message", async ({ page }) => {
    await launch(page, { onboarded: false });
    await page.getByLabel("Enterprise code").fill("Nope0000");
    await page.getByRole("button", { name: "Next" }).click();
    await expect(page.getByTestId("error-details")).toHaveCount(0);
    await page.getByRole("button", { name: "Details" }).click();
    const details = page.getByTestId("error-details");
    await expect(details).toBeVisible();
    await expect(details).toContainText("enterprise not found");
    await page.getByRole("button", { name: "Hide details" }).click();
    await expect(details).toHaveCount(0);
  });

  test("an untrusted certificate is explained", async ({ page }) => {
    await launch(page, {
      onboarded: false,
      enterprises: { Acme0001: { code: "tls_untrusted", message: "invalid peer certificate: UnknownIssuer" } },
    });
    await page.getByLabel("Enterprise code").fill("Acme0001");
    await page.getByRole("button", { name: "Next" }).click();
    await expect(page.getByRole("alert")).toContainText("certificate isn’t trusted");
  });

  test("a blocked source shows the minutes to wait", async ({ page }) => {
    await launch(page, {
      onboarded: false,
      enterprises: { Acme0001: { code: "source_blocked", message: "blocked", retry_after: 1800 } },
    });
    await page.getByLabel("Enterprise code").fill("Acme0001");
    await page.getByRole("button", { name: "Next" }).click();
    await expect(page.getByRole("alert")).toHaveText("Too many attempts from this network. Try again in 30 min.");
  });
});
