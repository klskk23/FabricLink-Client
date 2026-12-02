import type { TFunction } from "i18next";
import type { AppError } from "../types";

/** Anything with a code and a message: AppError, status errors, diag errors. */
export interface ErrorLike {
  code?: string;
  error?: string;
  message?: string;
  retry_after?: number;
  details?: unknown;
}

function detail(details: unknown, key: string): string | undefined {
  if (Array.isArray(details)) details = details[0];
  if (details && typeof details === "object") {
    const v = (details as Record<string, unknown>)[key];
    if (typeof v === "string" && v) return v;
  }
  return undefined;
}

/** The directive named by a profile_rejected error. */
export function rejectedDirective(e: ErrorLike): string {
  const d = detail(e.details, "directive");
  if (d) return d;
  // "profile contains a forbidden directive: line 3: up (runs a program)"
  const m = /:\s*line \d+:\s*(\S+)/.exec(e.message ?? "");
  return m ? m[1] : (e.message ?? "");
}

/** A localised sentence for an error from the app, the service or diagnostics. */
export function describeError(t: TFunction, e: ErrorLike | AppError | null | undefined): string {
  if (!e) return "";
  const code = ("code" in e && e.code) || ("error" in e && e.error) || "internal";
  const message = e.message ?? "";
  switch (code) {
    case "source_blocked":
      return e.retry_after
        ? t("errors.source_blocked", { minutes: Math.max(1, Math.ceil(e.retry_after / 60)) })
        : t("errors.source_blocked_later");
    case "busy": {
      const owner = detail(e.details, "owner");
      return owner ? t("errors.busy", { owner }) : t("errors.busy_generic");
    }
    case "forbidden": {
      const owner = detail(e.details, "owner");
      return owner ? t("errors.forbidden_owner", { owner }) : t("errors.forbidden");
    }
    case "in_use_elsewhere": {
      const device = detail(e.details, "device");
      return device ? t("errors.in_use_elsewhere", { device }) : t("errors.in_use_elsewhere_generic");
    }
    case "profile_rejected":
      return t("errors.profile_rejected", { directive: rejectedDirective(e) });
  }
  const key = `errors.${code}`;
  return t(key, { defaultValue: "", message }) || t("errors.unknown", { message: message || code });
}
