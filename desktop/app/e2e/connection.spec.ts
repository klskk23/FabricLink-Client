import { expect, test } from "@playwright/test";
import { callsOf, connectNow, launch, setStatus, setView } from "./helpers";

test.describe("connection", () => {
  test("connect shows connecting, then connected with rates and the chart; disconnect", async ({ page }) => {
    await launch(page, { connectDelayMs: 600 });
    const title = page.getByTestId("status-title");
    const primary = page.getByTestId("primary-action");
    await expect(title).toHaveText("Not connected");
    await expect(page.getByText("Will connect to Singapore")).toBeVisible();

    await primary.click();
    await expect(title).toHaveText("Connecting…");
    await expect(primary).toHaveText("Cancel");
    await expect(title).toHaveText("Connected securely");
    await expect(primary).toHaveText("Disconnect");
    expect(await callsOf(page, "vpn_connect")).toEqual([{ nodeId: "node-sg" }]);

    const card = page.getByRole("region", { name: "Connection status" });
    await expect(card.getByText("198.51.100.6")).toBeVisible();
    await expect(card.getByText("DCO (kernel)")).toBeVisible();
    await expect(page.getByRole("radio", { name: /Singapore/ })).toBeChecked();
    await expect(page.getByTestId("node").filter({ hasText: "Singapore" }).getByText("Current")).toBeVisible();

    // Rates arrive once a second; the chart samples them.
    await expect(page.getByTestId("rate-down")).not.toHaveText("0 B/s");
    await expect(page.getByTestId("traffic-down")).toContainText("this session");
    const chart = page.getByTestId("rate-chart");
    await expect.poll(async () => Number(await chart.getAttribute("data-samples")), { timeout: 8000 }).toBeGreaterThanOrEqual(2);
    await expect(chart.locator('[data-series="down"] path').nth(1)).toHaveAttribute("d", /^M.+L/);
    await expect(chart.locator('[data-series="up"] path').nth(1)).toHaveAttribute("d", /^M.+L/);
    await expect(page.getByRole("img", { name: /Rate over the last 60 seconds: Download .+, upload .+/ })).toBeVisible();

    await primary.click();
    await expect(title).toHaveText("Not connected");
    await expect(page.getByTestId("rate-chart")).toHaveCount(0);
    expect(await callsOf(page, "vpn_disconnect")).toHaveLength(1);
  });

  test("reconnecting shows the attempt and the reason", async ({ page }) => {
    await launch(page);
    await connectNow(page);
    await setStatus(page, { state: "reconnecting", attempt: 2, error: { code: "connection_lost", message: "OpenVPN exited" } });
    await expect(page.getByTestId("status-title")).toHaveText("Reconnecting…");
    const card = page.getByRole("region", { name: "Connection status" });
    await expect(card.getByText("Attempt 2 · The connection was lost.")).toBeVisible();
    await expect(page.getByTestId("primary-action")).toHaveText("Disconnect");
    await expect(page.getByTestId("primary-action")).toBeEnabled();
  });

  test("a rejected password can be re-entered, then the connection is retried", async ({ page }) => {
    await launch(page, { savedPassword: "old", password: "new-secret" });
    await page.getByTestId("primary-action").click();
    await expect(page.getByTestId("status-title")).toHaveText("Connection failed");
    await expect(page.getByText("The server rejected the username or password.")).toBeVisible();
    await expect(page.getByTestId("primary-action")).toHaveText("Retry");

    await page.getByRole("button", { name: "Re-enter password" }).click();
    await page.getByLabel("Enter the password for alice").fill("new-secret");
    await page.getByRole("button", { name: "Save and retry" }).click();
    await expect(page.getByTestId("status-title")).toHaveText("Connected securely");
    expect(await callsOf(page, "update_password")).toEqual([{ password: "new-secret" }]);
    expect(await callsOf(page, "vpn_connect")).toHaveLength(2);
  });

  test("a tunnel owned by another user disables the actions", async ({ page }) => {
    await launch(page, {
      status: { state: "connected", owner: { id: "1001", name: "bob" }, is_owner: false, rx_rate: 1000, tx_rate: 100 },
    });
    await expect(page.getByTestId("status-title")).toHaveText("In use by bob");
    await expect(page.getByTestId("primary-action")).toBeDisabled();
    await expect(page.getByTestId("rate-chart")).toHaveCount(0);

    // Once they disconnect, connecting is possible again.
    await setStatus(page, { state: "idle", owner: null });
    await expect(page.getByTestId("primary-action")).toBeEnabled();
    await expect(page.getByTestId("primary-action")).toHaveText("Connect");
  });

  test("a removed node is marked and cannot be connected", async ({ page }) => {
    await launch(page, { selected: "node-old" });
    const removed = page.getByRole("radio", { name: /Old Tokyo/ });
    await expect(removed).toBeDisabled();
    await expect(page.getByTestId("node").filter({ hasText: "Old Tokyo" }).getByText("Removed")).toBeVisible();
    await expect(page.getByTestId("primary-action")).toBeDisabled();

    // Choosing a live node makes Connect available.
    await page.getByTestId("node").filter({ hasText: "Frankfurt" }).click();
    await expect(page.getByRole("radio", { name: /Frankfurt/ })).toBeChecked();
    expect(await callsOf(page, "select_node")).toEqual([{ id: "node-fra" }]);
    await expect(page.getByTestId("primary-action")).toBeEnabled();
    expect(await callsOf(page, "vpn_connect")).toHaveLength(0);
  });

  test("no nodes shows the empty state", async ({ page }) => {
    await launch(page, { nodes: [] });
    await expect(page.getByText("This enterprise has no servers yet.", { exact: false })).toBeVisible();
    await expect(page.getByTestId("primary-action")).toBeDisabled();
  });

  test("a failed node refresh is reported", async ({ page }) => {
    await launch(page, { refreshFails: { code: "network_unreachable", message: "connection refused" } });
    await expect(page.getByTestId("refresh-time")).toHaveText("Updated 5 minutes ago");
    await page.getByRole("button", { name: "Refresh server list" }).click();
    await expect(page.getByRole("alert")).toHaveText("Couldn’t refresh the server list: Can’t reach the server. Check your network connection.");
    expect(await callsOf(page, "refresh_nodes")).toHaveLength(1);
  });

  test("a refresh updates the time", async ({ page }) => {
    await launch(page);
    await page.getByRole("button", { name: "Refresh server list" }).click();
    await expect(page.getByTestId("refresh-time")).toHaveText("Updated just now");
  });

  test("the service banner explains why the service is unavailable", async ({ page }) => {
    await launch(page, { serviceUp: false, serviceError: { code: "service_unavailable", message: "connect: no such file" } });
    const banner = page.getByTestId("service-banner");
    await expect(banner).toHaveText("The background service is unavailable. Retrying; the connection status isn’t confirmed yet.");
    await expect(page.getByTestId("primary-action")).toBeDisabled();

    await setView(page, { service_error: { code: "forbidden", message: "not the console user" } });
    await expect(banner).toHaveText("Only the user signed in at this computer can use FabricLink.");
    await setView(page, { service_error: { code: "service_version", message: "protocol" } });
    await expect(banner).toContainText("different version");

    await setView(page, { service_up: true, service_error: null });
    await expect(banner).toHaveCount(0);
    await expect(page.getByTestId("primary-action")).toBeEnabled();
  });

  test("a connect error is shown inline", async ({ page }) => {
    await launch(page, { errors: { vpn_connect: { code: "busy", message: "in use", details: { owner: "bob" } } } });
    await page.getByTestId("primary-action").click();
    await expect(page.getByRole("alert")).toHaveText("The VPN is in use by bob.");
  });

  test("another device of the account on the node: confirm before connecting", async ({ page }) => {
    await launch(page, { conflict: { node: "node-sg", device: "Pixel 8" } });
    await page.getByTestId("primary-action").click();
    const dialog = page.getByRole("alertdialog");
    await expect(dialog).toContainText("This account is connected to this node on Pixel 8");
    await dialog.getByRole("button", { name: "Cancel" }).click();
    await expect(dialog).toBeHidden();
    await expect(page.getByTestId("status-title")).toHaveText("Not connected");

    await page.getByTestId("primary-action").click();
    await page.getByRole("alertdialog").getByRole("button", { name: "Connect anyway" }).click();
    await expect(page.getByTestId("status-title")).toHaveText("Connected securely");
    const calls = await callsOf(page, "vpn_connect");
    expect(calls.at(-1)).toMatchObject({ force: true });
  });

  test("the tray's connect conflict opens the dialog on the connection page", async ({ page }) => {
    await launch(page);
    await page.getByRole("button", { name: "Settings" }).click();
    await page.evaluate(() =>
      window.__mock.emit("app://connect-conflict", { code: "in_use_elsewhere", message: "x", details: { device: "OLD-PC", node: "node-sg" } }),
    );
    await expect(page.getByRole("alertdialog")).toContainText("OLD-PC");
    await expect(page.locator('[data-page="connection"]')).toBeVisible();
  });

  test("taken over by another device: the reason, and retry asks again", async ({ page }) => {
    await launch(page, { conflict: { node: "node-sg", device: "Pixel 8" } });
    await setStatus(page, {
      state: "failed", owner: { id: "1000", name: "alice" }, is_owner: true, node: { id: "node-sg", name: "Singapore" },
      error: { code: "in_use_elsewhere", message: "x", details: { device: "Pixel 8", platform: "android" } },
    });
    const card = page.getByRole("region", { name: "Connection status" });
    await expect(card.getByText("This account connected to this node on Pixel 8; this device was disconnected.")).toBeVisible();
    await page.getByTestId("primary-action").click();
    await expect(page.getByRole("alertdialog")).toContainText("Pixel 8");
  });
});
