import { describe, expect, it } from "vitest";
import i18next from "i18next";
import en from "../locales/en.json";
import zhCN from "../locales/zh-CN.json";
import { systemLanguage } from "../i18n";
import { describeError, rejectedDirective } from "./errors";
import { formatAgo, formatBytes, formatDuration, formatMs, formatRate, niceMax } from "./format";

async function translator(lng: "en" | "zh-CN") {
  const i = i18next.createInstance();
  await i.init({
    resources: { en: { translation: en }, "zh-CN": { translation: zhCN } },
    lng,
    interpolation: { escapeValue: false, prefix: "{", suffix: "}" },
  });
  return i.t;
}

function keys(o: object, prefix = ""): string[] {
  return Object.entries(o).flatMap(([k, v]) => (typeof v === "object" ? keys(v, `${prefix}${k}.`) : [`${prefix}${k}`.replace(/_(one|other)$/, "")]));
}

describe("format", () => {
  it("sizes and rates", () => {
    expect(formatBytes(0)).toBe("0 B");
    expect(formatBytes(1536)).toBe("1.50 KB");
    expect(formatBytes(20 * 1024 * 1024)).toBe("20.0 MB");
    expect(formatRate(250 * 1024)).toBe("250 KB/s");
  });
  it("durations", () => {
    expect(formatDuration(65)).toBe("01:05");
    expect(formatDuration(3 * 3600 + 7)).toBe("3:00:07");
    expect(formatDuration(-3)).toBe("00:00");
  });
  it("milliseconds", () => {
    expect(formatMs(1.234)).toBe("1.23 ms");
    expect(formatMs(23.45)).toBe("23.4 ms");
    expect(formatMs(undefined)).toBe("–");
  });
  it("relative time", () => {
    const now = 1_800_000_000_000;
    expect(formatAgo(now / 1000 - 30, now, "en")).toBe("");
    expect(formatAgo(now / 1000 - 300, now, "en")).toBe("5 minutes ago");
    expect(formatAgo(now / 1000 - 7200, now, "en")).toBe("2 hours ago");
  });
  it("chart scale", () => {
    expect(niceMax(0)).toBe(1024);
    expect(niceMax(1500)).toBe(2000);
    expect(niceMax(190_000)).toBe(200_000);
    expect(niceMax(600_000)).toBe(1_000_000);
  });
});

describe("i18n", () => {
  it("follows the system language", () => {
    expect(systemLanguage("zh-CN")).toBe("zh-CN");
    expect(systemLanguage("zh-Hant-TW")).toBe("zh-CN");
    expect(systemLanguage("en-US")).toBe("en");
    expect(systemLanguage("de")).toBe("en");
    expect(systemLanguage(undefined)).toBe("en");
  });
  it("both languages have the same keys", () => {
    expect(new Set(keys(zhCN))).toEqual(new Set(keys(en)));
  });
});

describe("errors", () => {
  it("localises known codes with their parameters", async () => {
    const t = await translator("en");
    expect(describeError(t, { code: "enterprise_not_found", message: "x" })).toBe("No enterprise with this code. Check the code and try again.");
    expect(describeError(t, { code: "source_blocked", message: "x", retry_after: 1790 })).toBe("Too many attempts from this network. Try again in 30 min.");
    expect(describeError(t, { code: "source_blocked", message: "x" })).toBe("Too many attempts from this network. Try again later.");
    expect(describeError(t, { code: "busy", message: "x", details: { owner: "bob" } })).toBe("The VPN is in use by bob.");
    expect(describeError(t, { code: "forbidden", message: "x" })).toBe("Only the user signed in at this computer can use FabricLink.");
    expect(describeError(t, { error: "dns_timeout", message: "x" })).toBe("The DNS server didn’t answer (timeout).");
  });
  it("names the rejected directive", async () => {
    const t = await translator("zh-CN");
    const e = { code: "profile_rejected", message: "profile contains a forbidden directive: line 3: up (runs a program)" };
    expect(rejectedDirective(e)).toBe("up");
    expect(rejectedDirective({ ...e, details: [{ line: 3, directive: "script-security", reason: "r" }] })).toBe("script-security");
    expect(describeError(t, e)).toBe("服务器配置包含不允许的指令（up），请联系管理员。");
  });
  it("falls back to the message for unknown codes", async () => {
    const t = await translator("en");
    expect(describeError(t, { code: "teapot", message: "short and stout" })).toBe("Something went wrong: short and stout");
  });
});
