import { useEffect, useState } from "react";
import { useTranslation } from "react-i18next";
import { api, listen, toAppError, type Unlisten } from "../bridge";
import { describeError } from "../lib/errors";
import type { AppError } from "../types";
import { ConfirmDialog } from "./ui";

const EVENT = "fabriclink:connect-conflict";

function deviceOf(e: AppError): string {
  const d = e.details as Record<string, unknown> | undefined;
  return typeof d?.device === "string" && d.device ? d.device : "";
}

function nodeOf(e: AppError): string | undefined {
  const d = e.details as Record<string, unknown> | undefined;
  return typeof d?.node === "string" && d.node ? d.node : undefined;
}

/**
 * Connects, unless another device of the account is on the node: then the
 * conflict dialog asks first (nodes allow one client per account).
 */
export async function connectChecked(nodeId?: string): Promise<void> {
  try {
    await api.connect(nodeId);
  } catch (e) {
    const err = toAppError(e);
    if (err.code !== "in_use_elsewhere") throw err;
    window.dispatchEvent(new CustomEvent(EVENT, { detail: err }));
  }
}

/** The "connect anyway?" dialog, for the window's and the tray's Connect. */
export function ConnectConflictDialog({ onShow }: { onShow?: () => void }) {
  const { t } = useTranslation();
  const [conflict, setConflict] = useState<AppError | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<AppError | null>(null);

  useEffect(() => {
    const show = (e: AppError) => {
      setError(null);
      setConflict(e);
      onShow?.();
    };
    const onWindow = (ev: Event) => show((ev as CustomEvent<AppError>).detail);
    window.addEventListener(EVENT, onWindow);
    let off: Unlisten | undefined;
    let gone = false;
    void listen<AppError>("app://connect-conflict", show).then((u) => {
      if (gone) u();
      else off = u;
    });
    return () => {
      gone = true;
      window.removeEventListener(EVENT, onWindow);
      off?.();
    };
  }, [onShow]);

  const anyway = async () => {
    if (!conflict) return;
    setBusy(true);
    setError(null);
    try {
      await api.connect(nodeOf(conflict), true);
      setConflict(null);
    } catch (e) {
      setError(toAppError(e));
    } finally {
      setBusy(false);
    }
  };

  return (
    <ConfirmDialog
      open={!!conflict}
      onOpenChange={(open) => !open && !busy && setConflict(null)}
      title={conflict ? t("conflict.title", { device: deviceOf(conflict) || t("conflict.otherDevice") }) : ""}
      confirmLabel={t("conflict.connectAnyway")}
      cancelLabel={t("common.cancel")}
      confirmVariant="filled"
      busy={busy}
      error={error ? describeError(t, error) : undefined}
      onConfirm={() => void anyway()}
    />
  );
}
