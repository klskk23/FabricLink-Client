// Number, size, rate and time formatting.

const UNITS = ["B", "KB", "MB", "GB", "TB"];

/** 1536 → "1.5 KB" (binary multiples, the usual reading in VPN clients). */
export function formatBytes(n: number | undefined): string {
  let v = Math.max(0, n ?? 0);
  let i = 0;
  while (v >= 1024 && i < UNITS.length - 1) {
    v /= 1024;
    i++;
  }
  const digits = i === 0 || v >= 100 ? 0 : v >= 10 ? 1 : 2;
  return `${v.toFixed(digits)} ${UNITS[i]}`;
}

export function formatRate(bytesPerSecond: number | undefined): string {
  return `${formatBytes(bytesPerSecond)}/s`;
}

/** Seconds → "05:07" or "1:05:07". */
export function formatDuration(seconds: number): string {
  const s = Math.max(0, Math.floor(seconds));
  const h = Math.floor(s / 3600);
  const m = Math.floor((s % 3600) / 60);
  const sec = s % 60;
  const mm = String(m).padStart(2, "0");
  const ss = String(sec).padStart(2, "0");
  return h > 0 ? `${h}:${mm}:${ss}` : `${mm}:${ss}`;
}

export function formatMs(ms: number | undefined): string {
  if (ms === undefined || !Number.isFinite(ms)) return "–";
  return `${ms < 10 ? ms.toFixed(2) : ms < 100 ? ms.toFixed(1) : ms.toFixed(0)} ms`;
}

/** Local wall-clock time of an RFC 3339 timestamp, "14:03:27". */
export function formatClock(iso: string, lang: string): string {
  const d = new Date(iso);
  if (Number.isNaN(d.getTime())) return iso;
  return d.toLocaleTimeString(lang, { hour12: false, hour: "2-digit", minute: "2-digit", second: "2-digit" });
}

/** "3 minutes ago" for a Unix time in seconds; "" under a minute. */
export function formatAgo(unixSeconds: number, nowMs: number, lang: string): string {
  const diff = Math.round((unixSeconds * 1000 - nowMs) / 1000);
  if (Math.abs(diff) < 60) return "";
  const rtf = new Intl.RelativeTimeFormat(lang, { numeric: "auto" });
  const steps: [Intl.RelativeTimeFormatUnit, number][] = [
    ["minute", 60],
    ["hour", 3600],
    ["day", 86400],
  ];
  let unit: Intl.RelativeTimeFormatUnit = "minute";
  let size = 60;
  for (const [u, s] of steps) {
    if (Math.abs(diff) >= s) {
      unit = u;
      size = s;
    }
  }
  return rtf.format(Math.round(diff / size), unit);
}

/** A "nice" axis maximum at or above v (1, 2, 5 × 10^n), at least 1 KB/s. */
export function niceMax(v: number): number {
  const min = 1024;
  if (v <= min) return min;
  const exp = Math.pow(10, Math.floor(Math.log10(v)));
  for (const m of [1, 2, 5, 10]) {
    if (m * exp >= v) return m * exp;
  }
  return 10 * exp;
}
