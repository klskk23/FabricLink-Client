import { useCallback, useEffect, useRef, useState } from "react";
import { useTranslation } from "react-i18next";
import { copyText } from "../bridge";
import { describeError } from "./errors";
import type { AppError } from "../types";

/** The current time, updated every `ms` milliseconds. */
export function useNow(ms: number): number {
  const [now, setNow] = useState(() => Date.now());
  useEffect(() => {
    const id = window.setInterval(() => setNow(Date.now()), ms);
    return () => window.clearInterval(id);
  }, [ms]);
  return now;
}

/** Copies text and keeps a short confirmation (or failure) message. */
export function useCopy(successText: string): { copy: (text: string) => Promise<void>; message: string; failed: boolean } {
  const { t } = useTranslation();
  const [state, setState] = useState<{ message: string; failed: boolean }>({ message: "", failed: false });
  const timer = useRef<number | undefined>(undefined);
  useEffect(() => () => window.clearTimeout(timer.current), []);
  const copy = useCallback(
    async (text: string) => {
      window.clearTimeout(timer.current);
      try {
        await copyText(text);
        setState({ message: successText, failed: false });
      } catch (e) {
        setState({ message: t("common.copyFailed", { reason: describeError(t, e as AppError) }), failed: true });
      }
      timer.current = window.setTimeout(() => setState({ message: "", failed: false }), 2500);
    },
    [successText, t],
  );
  return { copy, ...state };
}
