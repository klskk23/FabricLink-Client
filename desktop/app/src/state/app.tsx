// App-wide state: the Rust side's AppView, the latest tunnel status, the rate
// history for the chart, the service log, and a bus for diagnostics events.

import { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState, type ReactNode } from "react";
import { api, listen, toAppError, type Unlisten } from "../bridge";
import type { AppError, AppView, DiagEvent, LogEntry, ServiceEvent, StatusView } from "../types";

export interface Sample {
  rx: number;
  tx: number;
}

/** Seconds kept in the rate chart. */
export const CHART_SECONDS = 60;
/** Lines of log kept in memory. */
const MAX_LOG_LINES = 5000;

interface AppStateValue {
  view: AppView | null;
  status: StatusView;
  loadError: AppError | null;
  reload: () => Promise<void>;
  /** Replaces the view, e.g. with the result of get_state after a command. */
  setView: (v: AppView) => void;
}

interface LogState {
  entries: LogEntry[];
  loading: boolean;
  error: AppError | null;
}

type DiagListener = (e: DiagEvent) => void;

const AppStateContext = createContext<AppStateValue | null>(null);
const SamplesContext = createContext<Sample[]>([]);
const LogContext = createContext<LogState>({ entries: [], loading: false, error: null });
const DiagContext = createContext<(cb: DiagListener) => () => void>(() => () => {});

const IDLE: StatusView = { state: "idle" };

/** Merges log entries by sequence number, keeping the newest MAX_LOG_LINES. */
export function mergeLogs(a: LogEntry[], b: LogEntry[]): LogEntry[] {
  if (b.length === 0) return a;
  const last = a.length ? a[a.length - 1].seq : 0;
  let merged: LogEntry[];
  if (b.every((e, i) => e.seq > last && (i === 0 || e.seq > b[i - 1].seq))) {
    merged = a.concat(b);
  } else {
    const bySeq = new Map<number, LogEntry>();
    for (const e of a) bySeq.set(e.seq, e);
    for (const e of b) bySeq.set(e.seq, e);
    merged = [...bySeq.values()].toSorted((x, y) => x.seq - y.seq);
  }
  return merged.length > MAX_LOG_LINES ? merged.slice(merged.length - MAX_LOG_LINES) : merged;
}

export function AppProvider({ children }: { children: ReactNode }) {
  const [view, setViewState] = useState<AppView | null>(null);
  const [status, setStatus] = useState<StatusView>(IDLE);
  const [loadError, setLoadError] = useState<AppError | null>(null);
  const [samples, setSamples] = useState<Sample[]>([]);
  const [logs, setLogs] = useState<{ entries: LogEntry[]; loaded: boolean; error: AppError | null }>({ entries: [], loaded: false, error: null });
  const diagListeners = useRef(new Set<DiagListener>());
  const statusRef = useRef<StatusView>(IDLE);

  const applyStatus = useCallback((s: StatusView | null | undefined) => {
    const next = s && typeof s === "object" && s.state ? s : IDLE;
    const prev = statusRef.current;
    statusRef.current = next;
    // A new session starts with an empty chart.
    if (next.state === "idle" || (next.state === "connecting" && prev.state !== "connecting")) setSamples((x) => (x.length ? [] : x));
    setStatus(next);
  }, []);

  const setView = useCallback(
    (v: AppView) => {
      setViewState(v);
      applyStatus(v.status);
    },
    [applyStatus],
  );

  const reload = useCallback(async () => {
    try {
      setView(await api.getState());
      setLoadError(null);
    } catch (e) {
      setLoadError(toAppError(e));
    }
  }, [setView]);

  // Events first, then the initial state, so nothing in between is missed.
  useEffect(() => {
    let disposed = false;
    const offs: Unlisten[] = [];
    const keep = (off: Unlisten) => (disposed ? off() : offs.push(off));
    void (async () => {
      try {
        keep(await listen<AppView>("app://state", (v) => setView(v)));
        keep(
          await listen<ServiceEvent>("service://event", (ev) => {
            if (ev.event === "status") applyStatus(ev.data);
            else if (ev.event === "log") setLogs((l) => ({ ...l, entries: mergeLogs(l.entries, [ev.data]) }));
            else if (ev.event === "diag") for (const cb of diagListeners.current) cb(ev.data);
          }),
        );
      } catch (e) {
        if (!disposed) setLoadError(toAppError(e));
        return;
      }
      if (!disposed) await reload();
    })();
    return () => {
      disposed = true;
      offs.forEach((off) => off());
    };
  }, [applyStatus, reload, setView]);

  // The log is (re)loaded whenever the service becomes available: a
  // restarted service numbers its lines from the start again.
  const serviceUp = view?.service_up ?? false;
  useEffect(() => {
    if (!serviceUp) return;
    let cancelled = false;
    api
      .service<{ entries: LogEntry[] }>("logs", { after: 0, limit: 2000 })
      .then((r) => {
        if (cancelled) return;
        const fresh = r?.entries ?? [];
        // Keep live lines that arrived while loading, drop older history.
        setLogs((l) => {
          const first = fresh.length ? fresh[0].seq : Infinity;
          const newer = l.entries.filter((e) => e.seq >= first);
          return { entries: mergeLogs(fresh, newer), loaded: true, error: null };
        });
      })
      .catch((e) => !cancelled && setLogs((l) => ({ ...l, loaded: true, error: toAppError(e) })));
    return () => {
      cancelled = true;
    };
  }, [serviceUp]);
  const serviceError = view?.service_error ?? null;
  const logState = useMemo<LogState>(
    () => ({
      entries: logs.entries,
      loading: serviceUp && !logs.loaded,
      error: logs.error ?? (!serviceUp && !logs.loaded ? (serviceError ?? { code: "service_unavailable", message: "" }) : null),
    }),
    [logs, serviceUp, serviceError],
  );

  // Rate history: one sample per second of the latest status while up.
  useEffect(() => {
    const id = window.setInterval(() => {
      const s = statusRef.current;
      if ((s.state === "connected" || s.state === "reconnecting") && s.is_owner) {
        setSamples((x) => {
          const next = x.concat({ rx: s.rx_rate ?? 0, tx: s.tx_rate ?? 0 });
          return next.length > CHART_SECONDS ? next.slice(next.length - CHART_SECONDS) : next;
        });
      }
    }, 1000);
    return () => window.clearInterval(id);
  }, []);

  const subscribeDiag = useCallback((cb: DiagListener) => {
    diagListeners.current.add(cb);
    return () => {
      diagListeners.current.delete(cb);
    };
  }, []);

  const value = useMemo(() => ({ view, status, loadError, reload, setView }), [view, status, loadError, reload, setView]);

  return (
    <AppStateContext.Provider value={value}>
      <SamplesContext.Provider value={samples}>
        <LogContext.Provider value={logState}>
          <DiagContext.Provider value={subscribeDiag}>{children}</DiagContext.Provider>
        </LogContext.Provider>
      </SamplesContext.Provider>
    </AppStateContext.Provider>
  );
}

export function useAppState(): AppStateValue {
  const v = useContext(AppStateContext);
  if (!v) throw new Error("useAppState outside AppProvider");
  return v;
}

/** The loaded AppView; only for components rendered once it exists. */
export function useView(): AppView {
  const { view } = useAppState();
  if (!view) throw new Error("view not loaded");
  return view;
}

export function useSamples(): Sample[] {
  return useContext(SamplesContext);
}

export function useLogs(): LogState {
  return useContext(LogContext);
}

export function useDiagEvents(): (cb: DiagListener) => () => void {
  return useContext(DiagContext);
}

/** Whether another user's tunnel occupies the service. */
export function inUseByOther(s: StatusView): boolean {
  return !!s.owner && !s.is_owner && s.state !== "idle" && s.state !== "failed";
}
