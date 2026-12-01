import { useDeferredValue, useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";
import { useTranslation } from "react-i18next";
import { ArrowDownToLine, Copy, LoaderCircle, Search } from "lucide-react";
import { Button, Input } from "../components/ui";
import { describeError } from "../lib/errors";
import { formatClock } from "../lib/format";
import { useCopy } from "../lib/hooks";
import { cn } from "../lib/utils";
import { useLogs } from "../state/app";
import type { LogEntry } from "../types";

/** Distance from the bottom (px) still counted as "at the latest line". */
const STICKY = 24;

export function logText(entries: LogEntry[], lang: string): string {
  return entries.map((e) => `${formatClock(e.time, lang)} ${e.line}`).join("\n");
}

export default function LogsPage({ active }: { active: boolean }) {
  const { t, i18n } = useTranslation();
  const { entries, loading, error } = useLogs();
  const [query, setQuery] = useState("");
  const deferredQuery = useDeferredValue(query);
  const [follow, setFollow] = useState(true);
  const listRef = useRef<HTMLDivElement>(null);
  const { copy, message, failed } = useCopy(t("logv.copied"));

  const filtered = useMemo(() => {
    const q = deferredQuery.trim().toLowerCase();
    return q ? entries.filter((e) => e.line.toLowerCase().includes(q)) : entries;
  }, [entries, deferredQuery]);

  const toBottom = () => {
    const el = listRef.current;
    if (el) el.scrollTop = el.scrollHeight;
  };

  // Follow new lines, and catch up when the page is shown again.
  useLayoutEffect(() => {
    if (follow && active) toBottom();
  });

  useEffect(() => {
    if (!active) return;
    const el = listRef.current;
    if (!el) return;
    const onScroll = () => setFollow(el.scrollHeight - el.scrollTop - el.clientHeight <= STICKY);
    el.addEventListener("scroll", onScroll, { passive: true });
    return () => el.removeEventListener("scroll", onScroll);
  }, [active]);

  const jump = () => {
    setFollow(true);
    toBottom();
  };

  let empty: { title: string; hint?: string } | null = null;
  if (entries.length === 0) {
    if (loading) empty = { title: t("logv.loading") };
    else if (error) empty = { title: t("logv.unavailable", { reason: describeError(t, error) }) };
    else empty = { title: t("logv.empty"), hint: t("logv.emptyHint") };
  } else if (filtered.length === 0) {
    empty = { title: t("logv.noMatch"), hint: t("logv.noMatchHint") };
  }

  return (
    <div className="flex h-full flex-col gap-3 px-6 pt-5 pb-5">
      <header className="flex min-h-10 flex-wrap items-center gap-3">
        <h1 className="mr-auto text-[22px] font-semibold tracking-tight">{t("logv.title")}</h1>
        <label className="relative w-64">
          <span className="sr-only">{t("logv.search")}</span>
          <Search className="pointer-events-none absolute top-1/2 left-3 size-4 -translate-y-1/2 text-on-surface-variant" aria-hidden="true" />
          <Input type="search" value={query} onChange={(e) => setQuery(e.target.value)} placeholder={t("logv.search")} className="rounded-full pl-9" />
        </label>
        <Button variant="tonal" onClick={() => void copy(logText(entries, i18n.language))} disabled={entries.length === 0}>
          <Copy aria-hidden="true" />
          {t("logv.copyAll")}
        </Button>
      </header>

      <div className="relative min-h-0 flex-1">
        <div
          ref={listRef}
          role="log"
          aria-live="off"
          aria-label={t("logv.content")}
          tabIndex={0}
          className="h-full overflow-auto rounded-2xl bg-surface-container-low px-4 py-3 font-mono text-[12px] leading-[1.6]"
          data-testid="log-list"
        >
          {empty ? (
            <div className="flex h-full flex-col items-center justify-center gap-1 text-center font-sans text-on-surface-variant">
              {loading && entries.length === 0 && <LoaderCircle className="mb-1 size-5 animate-spin" aria-hidden="true" />}
              <p className="text-sm font-medium">{empty.title}</p>
              {empty.hint && <p className="text-xs">{empty.hint}</p>}
            </div>
          ) : (
            filtered.map((e) => (
              <div key={e.seq} className="flex gap-3 whitespace-pre-wrap break-all" data-testid="log-line">
                <span className="shrink-0 text-on-surface-variant tabular select-none">{formatClock(e.time, i18n.language)}</span>
                <span>{e.line}</span>
              </div>
            ))
          )}
        </div>
        {!follow && !empty && (
          <Button size="sm" variant="filled" className="absolute right-4 bottom-4 shadow-md" onClick={jump}>
            <ArrowDownToLine aria-hidden="true" />
            {t("logv.jumpLatest")}
          </Button>
        )}
      </div>

      <footer className="flex items-center gap-3 text-xs text-on-surface-variant">
        <span data-testid="log-count">{t("logv.lineCount", { shown: filtered.length, total: entries.length })}</span>
        <span>·</span>
        <span>{follow ? t("logv.following") : t("logv.paused")}</span>
        <span className={cn("ml-auto", failed && "text-error")} role="status">
          {message}
        </span>
      </footer>
    </div>
  );
}
