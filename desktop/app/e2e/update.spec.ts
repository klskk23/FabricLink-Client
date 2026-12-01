import { expect, test } from "@playwright/test";
import { callsOf, launch, nav, setView } from "./helpers";

const UPDATE = { version: "0.2.0", notes: "Faster reconnects." };

test.describe("self-update", () => {
  test("banner, confirmation, download progress, then the installer starts", async ({ page }) => {
    await launch(page, { update: UPDATE, updateStepMs: 400 });
    const banner = page.getByTestId("update-banner");
    await expect(banner).toContainText("FabricLink 0.2.0 is available.");
    await banner.getByRole("button", { name: "Update" }).click();

    const dialog = page.getByRole("alertdialog", { name: "Update to FabricLink 0.2.0?" });
    await expect(dialog.getByTestId("update-notes")).toHaveText("Faster reconnects.");
    expect(await callsOf(page, "install_update")).toHaveLength(0);

    await dialog.getByRole("button", { name: "Download and install" }).click();
    const bar = dialog.getByRole("progressbar", { name: "Download progress" });
    await expect(bar).toBeVisible();
    await expect(dialog.getByTestId("update-progress")).toHaveText(/^\d.* of 3\.00 MB \(\d+%\)$/);
    await expect(bar).toHaveAttribute("aria-valuenow", /^(25|50|75)$/);
    await expect(dialog.getByRole("button", { name: "Cancel" })).toBeDisabled();

    await expect(dialog.getByRole("status")).toHaveText("Starting the installer…");
    await expect(dialog.getByRole("button", { name: "Starting the installer…" })).toBeDisabled();
    expect(await callsOf(page, "install_update")).toHaveLength(1);
  });

  test("a download that fails verification is reported and can be retried", async ({ page }) => {
    await launch(page, {
      update: UPDATE,
      installError: { code: "update_signature", message: "the update's signature is not valid" },
    });
    await page.getByTestId("update-banner").getByRole("button", { name: "Update" }).click();
    const dialog = page.getByRole("alertdialog");
    await dialog.getByRole("button", { name: "Download and install" }).click();
    await expect(dialog.getByRole("alert")).toHaveText(
      "The download failed verification and was discarded. Nothing was installed. Try again later; if this keeps happening, contact your administrator.",
    );
    await expect(dialog.getByRole("progressbar")).toHaveCount(0);
    await dialog.getByRole("button", { name: "Try again" }).click();
    await expect(dialog.getByRole("alert")).toBeVisible();
    expect(await callsOf(page, "install_update")).toHaveLength(2);
    await dialog.getByRole("button", { name: "Cancel" }).click();
    await expect(dialog).toHaveCount(0);
  });

  test("unknown download size shows the bytes received", async ({ page }) => {
    await launch(page, { update: UPDATE, updateSize: null, updateStepMs: 400 });
    await page.getByTestId("update-banner").getByRole("button", { name: "Update" }).click();
    await page.getByRole("alertdialog").getByRole("button", { name: "Download and install" }).click();
    await expect(page.getByTestId("update-progress")).toHaveText(/^[\d.]+ (KB|MB) downloaded$/);
  });

  test("the banner follows the state pushed by the periodic check", async ({ page }) => {
    await launch(page);
    await expect(page.getByTestId("update-banner")).toHaveCount(0);
    await setView(page, { update: { version: "0.3.0" } });
    await expect(page.getByTestId("update-banner")).toContainText("FabricLink 0.3.0 is available.");
  });
});

test.describe("check for updates", () => {
  test("up to date", async ({ page }) => {
    await launch(page);
    await nav(page, "Settings").click();
    const about = page.getByRole("region", { name: "About" });
    await expect(about.getByTestId("update-status")).toHaveText("");
    await about.getByRole("button", { name: "Check for updates" }).click();
    await expect(about.getByTestId("update-status")).toHaveText("FabricLink is up to date.");
    await expect(page.getByTestId("update-banner")).toHaveCount(0);
    expect(await callsOf(page, "check_update")).toHaveLength(1);
  });

  test("finds a new version and offers to install it", async ({ page }) => {
    await launch(page, { latest: UPDATE });
    await nav(page, "Settings").click();
    const about = page.getByRole("region", { name: "About" });
    await about.getByRole("button", { name: "Check for updates" }).click();
    await expect(about.getByTestId("update-status")).toHaveText("FabricLink 0.2.0 is available.");
    await expect(page.getByTestId("update-banner")).toContainText("FabricLink 0.2.0 is available.");
    await about.getByRole("button", { name: "Update", exact: true }).click();
    await expect(page.getByRole("alertdialog", { name: "Update to FabricLink 0.2.0?" })).toBeVisible();
  });

  test("a failed check is explained", async ({ page }) => {
    await launch(page, { errors: { check_update: { code: "update_unavailable", message: "update manifest: HTTP 503" } } });
    await nav(page, "Settings").click();
    const about = page.getByRole("region", { name: "About" });
    await about.getByRole("button", { name: "Check for updates" }).click();
    await expect(about.getByRole("alert")).toHaveText("Couldn’t reach the update server. Check your network and try again.");
  });

  test("a build without updates has no update check", async ({ page }) => {
    await launch(page, { updatesEnabled: false });
    await nav(page, "Settings").click();
    const about = page.getByRole("region", { name: "About" });
    await expect(about.getByTestId("update-status")).toHaveCount(0);
    await expect(about.getByRole("button", { name: "Check for updates" })).toHaveCount(0);
  });
});
