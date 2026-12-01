// Self-update: the banner shown while a newer version is known, and the
// dialog that confirms, downloads (with progress) and starts the installer.

import { useState } from "react";
import { useTranslation } from "react-i18next";
import type { TFunction } from "i18next";
import { Download } from "lucide-react";
import { api, listen, toAppError, type Unlisten } from "../bridge";
import { Button, ConfirmDialog } from "./ui";
import { describeError } from "../lib/errors";
import { formatBytes } from "../lib/format";
import { useView } from "../state/app";
import type { AppError, UpdateInfo, UpdateProgress } from "../types";

/** The installer's system prompt differs per platform (see src-tauri/src/updater.rs). */
function platform(): "Windows" | "Macos" | "Other" {
  const ua = typeof navigator === "undefined" ? "" : navigator.userAgent;
  if (/Windows/.test(ua)) return "Windows";
  if (/Macintosh|Mac OS X/.test(ua)) return "Macos";
  return "Other";
}

/** A localised sentence for an error of check_update or install_update. */
export function describeUpdateError(t: TFunction, e: AppError): string {
  // "storage" here means the download couldn't be saved, not the settings.
  return e.code === "storage" ? t("updates.storage") : describeError(t, e);
}

type Phase = "confirm" | "downloading" | "starting";

export function UpdateDialog({ update, open, onOpenChange }: { update: UpdateInfo; open: boolean; onOpenChange: (open: boolean) => void }) {
  const { t } = useTranslation();
  const [phase, setPhase] = useState<Phase>("confirm");
  const [progress, setProgress] = useState<UpdateProgress | null>(null);
  const [error, setError] = useState<AppError | null>(null);

  const install = async () => {
    setPhase("downloading");
    setProgress(null);
    setError(null);
    let off: Unlisten | undefined;
    try {
      off = await listen<UpdateProgress>("app://update-progress", setProgress);
      await api.installUpdate();
      // The installer is running; the app quits in a moment.
      setPhase("starting");
    } catch (e) {
      setError(toAppError(e));
      setPhase("confirm");
    } finally {
      off?.();
    }
  };

  const busy = phase !== "confirm";
  const percent = progress?.total ? Math.min(100, Math.floor((progress.received / progress.total) * 100)) : null;
  const progressText = !progress
    ? ""
    : progress.total
      ? t("updates.progress", { received: formatBytes(progress.received), total: formatBytes(progress.total), percent })
      : t("updates.progressUnknown", { received: formatBytes(progress.received) });

  return (
    <ConfirmDialog
      open={open}
      onOpenChange={(o) => {
        if (busy) return;
        onOpenChange(o);
        setError(null);
      }}
      title={t("updates.title", { version: update.version })}
      description={t(`updates.confirm${platform()}`)}
      confirmLabel={phase === "starting" ? t("updates.starting") : phase === "downloading" ? t("updates.downloading") : error ? t("updates.retry") : t("updates.install")}
      cancelLabel={t("common.cancel")}
      confirmVariant="filled"
      onConfirm={() => void install()}
      busy={busy}
      error={error ? describeUpdateError(t, error) : undefined}
    >
      {update.notes && phase === "confirm" && (
        <div className="mt-4">
          <h3 className="text-[13px] font-medium">{t("updates.notes")}</h3>
          <p className="mt-1 max-h-36 overflow-y-auto text-[13px] whitespace-pre-wrap text-on-surface-variant" data-testid="update-notes">
            {update.notes}
          </p>
        </div>
      )}
      {phase === "downloading" && (
        <div className="mt-4 flex flex-col gap-1.5">
          <div
            role="progressbar"
            aria-label={t("updates.progressLabel")}
            aria-valuemin={0}
            aria-valuemax={100}
            aria-valuenow={percent ?? undefined}
            aria-valuetext={progressText || undefined}
            className="h-1.5 overflow-hidden rounded-full bg-surface-container-highest"
          >
            <div
              className={percent === null ? "h-full w-1/3 animate-pulse rounded-full bg-primary" : "h-full rounded-full bg-primary transition-[width]"}
              style={percent === null ? undefined : { width: `${percent}%` }}
            />
          </div>
          <p className="text-xs text-on-surface-variant tabular" data-testid="update-progress">
            {progressText}
          </p>
        </div>
      )}
      {phase === "starting" && (
        <p role="status" className="mt-4 text-sm font-medium">
          {t("updates.startingHint")}
        </p>
      )}
    </ConfirmDialog>
  );
}

/** Shown below the service banner while a newer version is known. */
export function UpdateBanner() {
  const { t } = useTranslation();
  const { update } = useView();
  const [open, setOpen] = useState(false);
  if (!update) return null;
  return (
    <div role="status" data-testid="update-banner" className="flex items-center gap-3 bg-primary-container px-5 py-2 text-[13px] text-on-primary-container">
      <Download className="size-4 shrink-0" aria-hidden="true" />
      <span className="min-w-0 flex-1">{t("updates.available", { version: update.version })}</span>
      <Button size="sm" onClick={() => setOpen(true)}>
        {t("updates.update")}
      </Button>
      <UpdateDialog update={update} open={open} onOpenChange={setOpen} />
    </div>
  );
}
