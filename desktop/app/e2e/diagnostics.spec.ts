import { expect, test, type Page } from "@playwright/test";
import { callsOf, clipboard, connectNow, launch, nav } from "./helpers";

async function openDiagnostics(page: Page) {
  await nav(page, "Diagnostics").click();
  await expect(page.getByRole("heading", { name: "Diagnostics", level: 1 })).toBeVisible();
}

test.describe("diagnostics", () => {
  test("drop-downs draw their arrow inside the field, not against the edge", async ({ page }) => {
    await launch(page);
    await openDiagnostics(page);
    const dns = page.getByRole("tabpanel", { name: "DNS lookup" });
    for (const label of ["Record type", "Resolver"]) {
      const select = dns.getByLabel(label);
      expect(await select.evaluate((e) => getComputedStyle(e).appearance)).toBe("none");
      const box = (await select.boundingBox())!;
      const chevron = (await select.locator("xpath=following-sibling::*[@data-testid='select-chevron']").boundingBox())!;
      const inset = box.x + box.width - (chevron.x + chevron.width);
      expect(inset).toBeGreaterThanOrEqual(10);
      expect(inset).toBeLessThanOrEqual(16);
    }
    await dns.screenshot({ path: "test-results/dns-selects.png" });
  });

  test("DNS comparison labels each result with its path", async ({ page }) => {
    await launch(page);
    await connectNow(page);
    await openDiagnostics(page);

    const dns = page.getByRole("tabpanel", { name: "DNS lookup" });
    await dns.getByLabel("Domain or IP").fill("wiki.internal.example");
    await dns.getByLabel("Resolver").selectOption({ label: "System vs tunnel" });
    await dns.getByRole("button", { name: "Run" }).click();

    const result = page.getByTestId("dns-result");
    await expect(result.getByText("Only the tunnel DNS resolves this name", { exact: false })).toBeVisible();
    const paths = result.getByTestId("path-label");
    await expect(paths).toHaveCount(2);
    await expect(paths.nth(0)).toHaveText("Through the local network (eth0)");
    await expect(paths.nth(1)).toHaveText("Through the VPN tunnel");
    await expect(result.getByText("NXDOMAIN")).toBeVisible();
    await expect(result.getByText("198.51.100.25")).toBeVisible();
    expect(await callsOf(page, "service_call")).toContainEqual({
      method: "diag.dns",
      params: { target: "wiki.internal.example", type: "", resolver: "system", server: "", compare: true },
    });

    await result.getByRole("button", { name: "Copy result" }).first().click();
    await expect(result.getByText("Result copied").first()).toBeVisible();
    const [copied] = await clipboard(page);
    expect(copied).toContain("Tunnel DNS 198.51.100.53 · Through the VPN tunnel · NOERROR");
    expect(copied).toContain("198.51.100.25");
  });

  test("DNS errors are localised", async ({ page }) => {
    await launch(page);
    await openDiagnostics(page);
    const dns = page.getByRole("tabpanel", { name: "DNS lookup" });
    await dns.getByLabel("Domain or IP").fill("www.example.com");
    await dns.getByLabel("Resolver").selectOption({ label: "Tunnel DNS" });
    await dns.getByRole("button", { name: "Run" }).click();
    await expect(dns.getByRole("alert")).toHaveText("No tunnel DNS: the VPN isn’t connected or the server didn’t push DNS.");
  });

  test("no suggested targets are offered", async ({ page }) => {
    await launch(page);
    await connectNow(page);
    await openDiagnostics(page);
    for (const tool of ["DNS lookup", "Ping", "Traceroute"]) {
      await page.getByRole("tab", { name: tool }).click();
      const panel = page.getByRole("tabpanel", { name: tool });
      await expect(panel.getByRole("group")).toHaveCount(0);
      await expect(panel.getByText("198.51.100.53")).toHaveCount(0);
    }
  });

  test("a ping run streams replies through events", async ({ page }) => {
    await launch(page);
    await openDiagnostics(page);
    await page.getByRole("tab", { name: "Ping" }).click();
    const ping = page.getByRole("tabpanel", { name: "Ping" });
    await ping.getByLabel("Host name or IP").fill("www.example.com");
    await ping.getByLabel("Count").fill("6");
    await ping.getByRole("button", { name: "Run" }).click();

    const result = page.getByTestId("ping-result");
    await expect(result.getByTestId("path-label")).toHaveText("Through the local network (eth0)");
    await expect(result.getByTestId("run-status")).toHaveText("Done");
    await expect(result.getByTestId("ping-reply")).toHaveCount(6);
    await expect(result.getByTestId("ping-sent-received")).toHaveText("6 / 5");
    await expect(result.getByTestId("ping-reply").nth(4)).toContainText("Timeout");
    expect(await callsOf(page, "service_call")).toContainEqual({
      method: "diag.ping",
      params: { target: "www.example.com", count: 6, continuous: false },
    });

    await result.getByRole("button", { name: "Copy result" }).click();
    const [copied] = await clipboard(page);
    expect(copied).toMatch(/^ping www\.example\.com \(203\.0\.113\.10\) · Through the local network \(eth0\) · Done/);
    expect(copied).toContain("Sent 6, received 5, loss 16.7%");
  });

  test("a continuous ping runs until stopped", async ({ page }) => {
    await launch(page);
    await openDiagnostics(page);
    await page.getByRole("tab", { name: "Ping" }).click();
    const ping = page.getByRole("tabpanel", { name: "Ping" });
    await ping.getByLabel("Host name or IP").fill("www.example.com");
    await ping.getByLabel("Continuous").check();
    await expect(ping.getByLabel("Count")).toBeDisabled();
    await ping.getByRole("button", { name: "Run" }).click();

    const result = page.getByTestId("ping-result");
    await expect(result.getByTestId("run-status")).toHaveText("Running…");
    await expect.poll(() => result.getByTestId("ping-reply").count()).toBeGreaterThanOrEqual(3);
    await ping.getByRole("button", { name: "Stop" }).click();
    await expect(result.getByTestId("run-status")).toHaveText("Stopped");
    const n = await result.getByTestId("ping-reply").count();
    await page.waitForTimeout(500);
    await expect(result.getByTestId("ping-reply")).toHaveCount(n);
    await expect(ping.getByRole("button", { name: "Run" })).toBeEnabled();
  });

  test("lost events are recovered with diag.run", async ({ page }) => {
    await launch(page, { dropDiagEvents: true });
    await openDiagnostics(page);
    await page.getByRole("tab", { name: "Ping" }).click();
    const ping = page.getByRole("tabpanel", { name: "Ping" });
    await ping.getByLabel("Host name or IP").fill("www.example.com");
    await ping.getByRole("button", { name: "Run" }).click();
    const result = page.getByTestId("ping-result");
    await expect(result.getByTestId("run-status")).toHaveText("Done", { timeout: 10_000 });
    await expect(result.getByTestId("ping-reply")).toHaveCount(4);
    expect((await callsOf(page, "service_call")).some((c) => c.method === "diag.run")).toBe(true);
  });

  test("traceroute lists hops through the tunnel", async ({ page }) => {
    await launch(page);
    await connectNow(page);
    await openDiagnostics(page);
    await page.getByRole("tab", { name: "Traceroute" }).click();
    const trace = page.getByRole("tabpanel", { name: "Traceroute" });
    await trace.getByLabel("Host name or IP").fill("wiki.internal.example");
    await trace.getByLabel("Max hops").fill("10");
    // Off by default: reverse lookups slow every hop down.
    await expect(trace.getByLabel("Look up host names")).not.toBeChecked();
    await trace.getByRole("button", { name: "Run" }).click();

    const result = page.getByTestId("trace-result");
    await expect(result.getByTestId("path-label")).toHaveText("Through the VPN tunnel");
    await expect(result.getByText("4 hops, reached")).toBeVisible();
    await expect(result.getByTestId("trace-hop")).toHaveCount(4);
    await expect(result.getByTestId("trace-hop").nth(1)).toContainText("No reply");
    expect(await callsOf(page, "service_call")).toContainEqual({
      method: "diag.trace",
      params: { target: "wiki.internal.example", max_hops: 10, resolve_names: false },
    });
  });
});
