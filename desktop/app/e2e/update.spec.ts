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
    await expect(dialog).toContainText("The VPN disconnects while the background service restarts");
    await expect(dialog).toContainText("administrator approval");
    await expect(dialog.getByTestId("update-notes")).toHaveText("Faster reconnects.");
    expect(await callsOf(page, "install_update")).toHaveLength(0);

    await dialog.getByRole("button", { name: "Download and install" }).click();
    const bar = dialog.getByRole("progressbar", { name: "Download progress" });
    await expect(bar).toBeVisible();
    await expect(dialog.getByTestId("update-progress")).toHaveText(/^\d.* of 3\.00 MB \(\d+%\)$/);
    await expect(bar).toHaveAttribute("aria-valuenow", /^(25|50|75)$/);
    await expect(dialog.getByRole("button", { name: "Cancel" })).toBeDisabled();

    await expect(dialog.getByRole("status")).toContainText("Starting the installer… FabricLink closes in a moment.");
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

  test.describe("on Windows", () => {
    test.use({ userAgent: "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36 Edg/140.0.0.0" });
    test("explains the administrator approval", async ({ page }) => {
      await launch(page, { update: UPDATE });
      await page.getByTestId("update-banner").getByRole("button", { name: "Update" }).click();
      await expect(page.getByRole("alertdialog")).toContainText(
        "Windows asks for administrator approval, and the installer updates FabricLink and its background service.",
      );
    });
  });

  test.describe("on macOS", () => {
    test.use({ userAgent: "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko)" });
    test("explains the administrator password", async ({ page }) => {
      await launch(page, { update: UPDATE });
      await page.getByTestId("update-banner").getByRole("button", { name: "Update" }).click();
      await expect(page.getByRole("alertdialog")).toContainText("opened in Installer, which asks for an administrator password");
    });
  });
});

test.describe("check for updates", () => {
  test("up to date", async ({ page }) => {
    await launch(page);
    await nav(page, "Settings").click();
    const about = page.getByRole("region", { name: "About" });
    await expect(about.getByTestId("update-status")).toHaveText("FabricLink checks for updates automatically.");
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

  test("a build without updates explains why there is no check", async ({ page }) => {
    await launch(page, { updatesEnabled: false });
    await nav(page, "Settings").click();
    const about = page.getByRole("region", { name: "About" });
    await expect(about.getByTestId("update-status")).toHaveText(
      "This build of FabricLink doesn’t check for updates. Ask your administrator for new versions.",
    );
    await expect(about.getByRole("button", { name: "Check for updates" })).toHaveCount(0);
  });
});

test.describe("open-source licences", () => {
  test("lists the components with their licences and shows a licence text", async ({ page }) => {
    await launch(page);
    await nav(page, "Settings").click();
    await page.getByRole("button", { name: /Open-source licences/ }).click();
    await expect(page.getByRole("heading", { name: "Open-source licences", level: 1 })).toBeVisible();

    const item = (name: string) => page.locator(`li[data-name="${name}"]`);
    const bundled = page.getByRole("region", { name: /Included programs/ });
    await expect(bundled.locator('li[data-name="OpenVPN"]').getByTestId("license-id")).toHaveText("GPL-2.0-only WITH openvpn-openssl-exception");
    await expect(page.getByRole("region", { name: /User interface/ }).locator('li[data-name="react"]').getByTestId("license-id")).toHaveText("MIT");
    await expect(page.getByRole("region", { name: /App \(Rust crates\)/ }).locator('li[data-name="tauri"]').getByTestId("license-id")).toHaveText(
      /Apache-2\.0 OR MIT|MIT OR Apache-2\.0/,
    );
    await expect(page.getByRole("region", { name: /Background service/ }).locator('li[data-name="golang.org/x/sys"]')).toContainText("BSD-3-Clause");

    // Expand OpenVPN: its source and GPL text.
    const openvpn = item("OpenVPN");
    await openvpn.getByRole("button").click();
    await expect(openvpn.getByRole("button")).toHaveAttribute("aria-expanded", "true");
    await expect(openvpn).toContainText("https://swupdate.openvpn.net/community/releases/openvpn-");
    await expect(openvpn).toContainText("official OpenVPN installer");
    await expect(openvpn.getByTestId("license-text").last()).toContainText("GNU GENERAL PUBLIC LICENSE");

    // Filter, then expand tauri's licence texts.
    await page.getByRole("searchbox", { name: "Filter components" }).fill("tauri");
    await expect(item("OpenVPN")).toHaveCount(0);
    await item("tauri").getByRole("button").click();
    await expect(item("tauri").getByTestId("license-text").first()).toContainText(/Apache License|Permission is hereby granted/);

    await page.getByRole("button", { name: "Back" }).click();
    await expect(page.getByRole("heading", { name: "Settings", level: 1 })).toBeVisible();
    await expect(page.getByRole("button", { name: /Open-source licences/ })).toBeFocused();
  });
});
