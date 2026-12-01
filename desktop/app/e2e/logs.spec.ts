import { expect, test } from "@playwright/test";
import { callsOf, clipboard, launch, nav } from "./helpers";

test.describe("logs", () => {
  test("loads the log, follows new lines, searches and copies", async ({ page }) => {
    const lines = Array.from({ length: 80 }, (_, i) => ({ line: `startup line ${i + 1}` }));
    await launch(page, { logs: lines });
    await nav(page, "Logs").click();
    const list = page.getByTestId("log-list");
    await expect(list.getByTestId("log-line")).toHaveCount(80);
    expect(await callsOf(page, "service_call")).toContainEqual({ method: "logs", params: { after: 0, limit: 2000 } });

    // Following: a new line arrives and is scrolled into view.
    await page.evaluate(() => window.__mock.log("Initialization Sequence Completed"));
    const last = list.getByText("Initialization Sequence Completed");
    await expect(last).toBeInViewport();
    await expect(page.getByText("Following latest")).toBeVisible();

    // Scrolled up: paused, with a way back.
    await list.evaluate((el) => {
      el.scrollTop = 0;
      el.dispatchEvent(new Event("scroll"));
    });
    await expect(page.getByText("Paused")).toBeVisible();
    await page.evaluate(() => window.__mock.log("another line"));
    await expect(list.getByText("another line")).not.toBeInViewport();
    await page.getByRole("button", { name: "Jump to latest" }).click();
    await expect(list.getByText("another line")).toBeInViewport();
    await expect(page.getByText("Following latest")).toBeVisible();

    // Search (case-insensitive).
    await page.getByRole("searchbox", { name: "Search the log" }).fill("SEQUENCE");
    await expect(list.getByTestId("log-line")).toHaveCount(1);
    await expect(page.getByTestId("log-count")).toHaveText("Showing 1 of 82 lines");
    await page.getByRole("searchbox", { name: "Search the log" }).fill("nothing like this");
    await expect(list.getByText("No matching lines")).toBeVisible();

    // Copy all copies the whole log, not just the matches.
    await page.getByRole("button", { name: "Copy all" }).click();
    await expect(page.getByText("Copied the whole log")).toBeVisible();
    const [copied] = await clipboard(page);
    expect(copied.split("\n")).toHaveLength(82);
    expect(copied).toMatch(/^\d\d:\d\d:\d\d startup line 1\n/);
  });

  test("shows the empty state", async ({ page }) => {
    await launch(page, { logs: [] });
    await nav(page, "Logs").click();
    await expect(page.getByText("No connection log yet")).toBeVisible();
    await expect(page.getByRole("button", { name: "Copy all" })).toBeDisabled();
  });
});
