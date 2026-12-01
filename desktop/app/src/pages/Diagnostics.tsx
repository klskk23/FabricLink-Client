import { useCallback, useEffect, useRef, useState, type FormEvent, type ReactNode } from "react";
import { useTranslation } from "react-i18next";
import type { TFunction } from "i18next";
import { Tabs } from "radix-ui";
import { Copy, HelpCircle, Network, Play, ShieldCheck, Square } from "lucide-react";
import { api } from "../bridge";
import { Badge, Button, Card, ErrorText, Input, Select } from "../components/ui";
import { Page } from "../components/Page";
import { describeError } from "../lib/errors";
import { formatMs } from "../lib/format";
import { useCopy } from "../lib/hooks";
import { cn } from "../lib/utils";
import { useAppState, useDiagEvents } from "../state/app";
import type {
  AppError,
  DiagEvent,
  DiagPath,
  DnsResponse,
  DnsResult,
  PingReply,
  PingSummary,
  QuickTarget,
  Run,
  TraceHop,
  TraceSummary,
} from "../types";

type Tool = "dns" | "ping" | "trace";

export default function DiagnosticsPage() {
  const { t } = useTranslation();
  const targets = useQuickTargets();
  return (
    <Page title={t("nav.diagnostics")}>
      <Tabs.Root defaultValue="dns" className="flex flex-col gap-4">
        <Tabs.List aria-label={t("dx.tools")} className="inline-flex self-start rounded-full border border-outline p-0.5">
          {(["dns", "ping", "trace"] as Tool[]).map((id) => (
            <Tabs.Trigger
              key={id}
              value={id}
              className="state-layer h-9 rounded-full px-5 text-sm font-medium text-on-surface-variant data-[state=active]:bg-secondary-container data-[state=active]:text-on-secondary-container"
            >
              {t(`dx.tool.${id}`)}
            </Tabs.Trigger>
          ))}
        </Tabs.List>
        {/* Mounted while hidden so a running test keeps its results. */}
        <Tabs.Content value="dns" forceMount className="data-[state=inactive]:hidden">
          <DnsTool targets={targets} />
        </Tabs.Content>
        <Tabs.Content value="ping" forceMount className="data-[state=inactive]:hidden">
          <PingTool targets={targets} />
        </Tabs.Content>
        <Tabs.Content value="trace" forceMount className="data-[state=inactive]:hidden">
          <TraceTool targets={targets} />
        </Tabs.Content>
      </Tabs.Root>
    </Page>
  );
}

/** Suggested targets of the connected tunnel, refreshed when it changes. */
function useQuickTargets(): QuickTarget[] {
  const { status, view } = useAppState();
  const [targets, setTargets] = useState<QuickTarget[]>([]);
  // What the targets depend on: the service and the tunnel it runs.
  const tunnel = view?.service_up ? `${status.state}|${status.node?.id ?? ""}|${status.owner?.id ?? ""}` : null;
  useEffect(() => {
    let cancelled = false;
    const load = tunnel !== null ? api.service<{ targets: QuickTarget[] }>("diag.targets").then((r) => r?.targets ?? []) : Promise.resolve([]);
    load.then(
      (list) => !cancelled && setTargets(list),
      () => !cancelled && setTargets([]),
    );
    return () => {
      cancelled = true;
    };
  }, [tunnel]);
  return targets;
}

// ---- shared pieces --------------------------------------------------------

export function pathText(t: TFunction, p: DiagPath | undefined): string {
  if (!p || p.kind === "unknown") return t("dx.path.unknown");
  if (p.kind === "tunnel") return t("dx.path.tunnel");
  return p.interface ? t("dx.path.local", { iface: p.interface }) : t("dx.path.localNoIface");
}

function PathLabel({ path }: { path: DiagPath | undefined }) {
  const { t } = useTranslation();
  const Icon = path?.kind === "tunnel" ? ShieldCheck : path?.kind === "local" ? Network : HelpCircle;
  return (
    <span className="inline-flex flex-wrap items-center gap-1.5" data-testid="path-label" title={path?.note}>
      <Badge tone={path?.kind === "tunnel" ? "success" : path?.kind === "local" ? "primary" : "neutral"}>
        <Icon aria-hidden="true" />
        {pathText(t, path)}
      </Badge>
      {path?.forced && <Badge>{t("dx.path.forced")}</Badge>}
      {path?.note && <span className="text-xs text-on-surface-variant">{path.note}</span>}
    </span>
  );
}

function TargetField({
  label,
  value,
  onChange,
  targets,
  disabled,
}: {
  label: string;
  value: string;
  onChange: (v: string) => void;
  targets: QuickTarget[];
  disabled?: boolean;
}) {
  const { t } = useTranslation();
  return (
    <div className="flex min-w-0 flex-1 flex-col gap-1.5">
      <label className="flex flex-col gap-1.5">
        <span className="text-[13px] font-medium text-on-surface-variant">{label}</span>
        <Input value={value} onChange={(e) => onChange(e.target.value)} disabled={disabled} autoCapitalize="off" spellCheck={false} />
      </label>
      {targets.length > 0 && (
        <div className="flex flex-wrap items-center gap-1.5" role="group" aria-label={t("dx.quickTargets")}>
          {targets.map((q) => (
            <button
              key={`${q.kind}|${q.target}`}
              type="button"
              disabled={disabled}
              onClick={() => onChange(q.target)}
              className="state-layer rounded-lg border border-outline-variant px-2 py-0.5 text-xs text-on-surface-variant disabled:opacity-40"
            >
              {t(`dx.targetKind.${q.kind}`, { label: q.label ?? "", defaultValue: q.kind })}: <span className="font-mono">{q.target}</span>
            </button>
          ))}
        </div>
      )}
    </div>
  );
}

function CopyButton({ text }: { text: string }) {
  const { t } = useTranslation();
  const { copy, message, failed } = useCopy(t("dx.copied"));
  return (
    <>
      <span className={cn("ml-auto text-xs", failed ? "text-error" : "text-on-surface-variant")} aria-live="polite">
        {message}
      </span>
      <Button variant="text" size="sm" onClick={() => void copy(text)}>
        <Copy aria-hidden="true" />
        {t("dx.copy")}
      </Button>
    </>
  );
}

function ResultHeader({ title, path, status, copyText }: { title: ReactNode; path?: DiagPath; status?: ReactNode; copyText: string }) {
  return (
    <div className="flex flex-wrap items-center gap-2">
      <h3 className="mr-1 font-mono text-sm font-medium">{title}</h3>
      {path && <PathLabel path={path} />}
      {status}
      <CopyButton text={copyText} />
    </div>
  );
}

function RunStatusBadge({ run }: { run: Run }) {
  const { t } = useTranslation();
  const tone = run.status === "running" ? "warning" : run.status === "failed" ? "error" : run.status === "completed" ? "success" : "neutral";
  return (
    <Badge tone={tone} data-testid="run-status">
      {t(`dx.status.${run.status}`)}
    </Badge>
  );
}

const thClass = "px-2 py-1.5 text-left text-xs font-medium text-on-surface-variant";
const tdClass = "px-2 py-1 align-top";

// ---- DNS -------------------------------------------------------------------

type ResolverChoice = "system" | "tunnel" | "custom" | "compare";
const DNS_TYPES = ["", "A", "AAAA", "CNAME", "MX", "TXT", "NS", "PTR"];

function hasAnswers(r: DnsResult | undefined): boolean {
  return !!r && !r.error && r.answers.length > 0;
}

export function dnsReport(t: TFunction, res: DnsResponse): string {
  const lines = [t("dx.dns.query", { name: res.name, type: res.type })];
  for (const r of res.results) {
    lines.push("", `${t(`dx.resolver.${r.resolver}`)} ${r.server} · ${pathText(t, r.path)} · ${r.rcode || "-"} · ${formatMs(r.duration_ms)}`);
    if (r.error) lines.push(describeError(t, r.error));
    else if (r.answers.length === 0) lines.push(t("dx.dns.noAnswers"));
    for (const a of r.answers) lines.push(`${a.name}\t${a.ttl}\t${a.type}\t${a.value}`);
  }
  return lines.join("\n");
}

function DnsTool({ targets }: { targets: QuickTarget[] }) {
  const { t } = useTranslation();
  const [target, setTarget] = useState("");
  const [type, setType] = useState("");
  const [resolver, setResolver] = useState<ResolverChoice>("system");
  const [server, setServer] = useState("");
  const [busy, setBusy] = useState(false);
  const [result, setResult] = useState<DnsResponse | null>(null);
  const [error, setError] = useState<AppError | null>(null);

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setBusy(true);
    setError(null);
    try {
      const compare = resolver === "compare";
      setResult(
        await api.service<DnsResponse>("diag.dns", {
          target: target.trim(),
          type,
          resolver: compare ? "system" : resolver,
          server: resolver === "custom" ? server.trim() : "",
          compare,
        }),
      );
    } catch (err) {
      setError(err as AppError);
      setResult(null);
    } finally {
      setBusy(false);
    }
  };

  const sys = result?.results.find((r) => r.resolver === "system");
  const tun = result?.results.find((r) => r.resolver === "tunnel");
  const tunnelOnly = result && result.results.length > 1 && !hasAnswers(sys) && hasAnswers(tun);

  return (
    <div className="flex flex-col gap-4">
      <Card>
        <form onSubmit={submit} className="flex flex-col gap-4" noValidate>
          <div className="flex items-start gap-3">
            <TargetField label={t("dx.targetDns")} value={target} onChange={setTarget} targets={targets} disabled={busy} />
            <Button type="submit" className="mt-6" busy={busy} disabled={busy || !target.trim() || (resolver === "custom" && !server.trim())}>
              {!busy && <Play aria-hidden="true" />}
              {t("dx.run")}
            </Button>
          </div>
          <div className="flex flex-wrap gap-3">
            <label className="flex w-40 flex-col gap-1.5">
              <span className="text-[13px] font-medium text-on-surface-variant">{t("dx.dns.type")}</span>
              <Select value={type} onChange={(e) => setType(e.target.value)} disabled={busy}>
                {DNS_TYPES.map((v) => (
                  <option key={v} value={v}>
                    {v || t("dx.dns.typeAuto")}
                  </option>
                ))}
              </Select>
            </label>
            <label className="flex w-48 flex-col gap-1.5">
              <span className="text-[13px] font-medium text-on-surface-variant">{t("dx.dns.resolver")}</span>
              <Select value={resolver} onChange={(e) => setResolver(e.target.value as ResolverChoice)} disabled={busy}>
                {(["system", "tunnel", "custom", "compare"] as ResolverChoice[]).map((v) => (
                  <option key={v} value={v}>
                    {t(`dx.resolver.${v}`)}
                  </option>
                ))}
              </Select>
            </label>
            {resolver === "custom" && (
              <label className="flex w-48 flex-col gap-1.5">
                <span className="text-[13px] font-medium text-on-surface-variant">{t("dx.dns.server")}</span>
                <Input value={server} onChange={(e) => setServer(e.target.value)} disabled={busy} placeholder="192.0.2.53" spellCheck={false} />
              </label>
            )}
          </div>
          <ErrorText title={error?.message}>{error ? describeError(t, error) : null}</ErrorText>
        </form>
      </Card>

      {result && (
        <Card className="flex flex-col gap-4" aria-label={t("dx.result")} data-testid="dns-result">
          <div className="flex flex-wrap items-center gap-2">
            <h3 className="font-mono text-sm font-medium">{t("dx.dns.query", { name: result.name, type: result.type })}</h3>
            <CopyButton text={dnsReport(t, result)} />
          </div>
          {tunnelOnly && <p className="rounded-xl bg-primary-container px-3 py-2 text-sm text-on-primary-container">{t("dx.dns.tunnelOnly")}</p>}
          {result.results.map((r, i) => (
            <div key={`${r.resolver}-${i}`} className="flex flex-col gap-2">
              <div className="flex flex-wrap items-center gap-2">
                <h4 className="mr-1 text-sm font-medium">
                  {t(`dx.resolver.${r.resolver}`)}
                  {r.server && <span className="font-mono text-on-surface-variant"> · {r.server}</span>}
                </h4>
                <PathLabel path={r.path} />
                {r.rcode && <Badge tone={r.rcode === "NOERROR" ? "success" : "error"}>{r.rcode}</Badge>}
                {!r.error && <span className="text-xs text-on-surface-variant tabular">{formatMs(r.duration_ms)}</span>}
              </div>
              {r.error ? (
                <ErrorText title={r.error.message}>{describeError(t, r.error)}</ErrorText>
              ) : r.answers.length === 0 ? (
                <p className="text-sm text-on-surface-variant">{t("dx.dns.noAnswers")}</p>
              ) : (
                <div className="overflow-x-auto rounded-xl bg-surface-container">
                  <table className="w-full font-mono text-[13px]">
                    <tbody>
                      {r.answers.map((a, j) => (
                        <tr key={j} className="border-t border-outline-variant first:border-0">
                          <td className={tdClass}>{a.name}</td>
                          <td className={cn(tdClass, "text-on-surface-variant")}>{a.type}</td>
                          <td className={cn(tdClass, "text-on-surface-variant tabular")}>{a.ttl}</td>
                          <td className={cn(tdClass, "break-all")}>{a.value}</td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              )}
            </div>
          ))}
        </Card>
      )}
    </div>
  );
}

// ---- runs (ping and traceroute) ----------------------------------------------

/** Applies one event to a run. */
export function applyEvent(run: Run, ev: DiagEvent): Run {
  switch (ev.type) {
    case "diagnostics_ping": {
      const replies = run.replies ?? [];
      if (replies.some((r) => r.seq === ev.data.seq)) return run;
      return { ...run, replies: [...replies, ev.data].toSorted((a, b) => a.seq - b.seq) };
    }
    case "diagnostics_hop": {
      const hops = run.hops ?? [];
      if (hops.some((h) => h.hop === ev.data.hop)) return run;
      return { ...run, hops: [...hops, ev.data].toSorted((a, b) => a.hop - b.hop) };
    }
    case "diagnostics_done":
      return { ...run, status: ev.data.status, summary: ev.data.summary ?? run.summary, error: ev.data.error };
  }
  return run;
}

/** Merges a diag.run snapshot with what the events already delivered. */
export function mergeSnapshot(run: Run, snap: Run): Run {
  const replies = new Map<number, PingReply>();
  for (const r of [...(run.replies ?? []), ...(snap.replies ?? [])]) replies.set(r.seq, r);
  const hops = new Map<number, TraceHop>();
  for (const h of [...(run.hops ?? []), ...(snap.hops ?? [])]) hops.set(h.hop, h);
  const done = run.status !== "running";
  return {
    ...snap,
    status: done ? run.status : snap.status,
    summary: done ? run.summary : snap.summary,
    error: done ? run.error : snap.error,
    replies: [...replies.values()].toSorted((a, b) => a.seq - b.seq),
    hops: [...hops.values()].toSorted((a, b) => a.hop - b.hop),
  };
}

/** Starts and follows one ping or traceroute: events first, diag.run as fallback. */
function useRun(method: "diag.ping" | "diag.trace") {
  const subscribe = useDiagEvents();
  const [run, setRun] = useState<Run | null>(null);
  const [error, setError] = useState<AppError | null>(null);
  const [starting, setStarting] = useState(false);
  const runId = useRef<string | null>(null);
  const early = useRef<DiagEvent[] | null>(null);
  const lastEvent = useRef(0);

  const fetchRun = useCallback(async (id: string) => {
    try {
      const snap = await api.service<Run>("diag.run", { run_id: id });
      setRun((r) => (r && r.run_id === id ? mergeSnapshot(r, snap) : r));
    } catch {
      // The events remain the source; an expired run keeps what it showed.
    }
  }, []);

  useEffect(
    () =>
      subscribe((ev) => {
        if (early.current) {
          early.current.push(ev); // the run id is not known yet
          return;
        }
        const id = ev.data.run_id;
        if (id !== runId.current) return;
        lastEvent.current = Date.now();
        setRun((r) => (r && r.run_id === id ? applyEvent(r, ev) : r));
        if (ev.type === "diagnostics_done") void fetchRun(id);
      }),
    [subscribe, fetchRun],
  );

  // Fallback while running: events can be dropped by a busy service.
  const running = run?.status === "running";
  const currentId = run?.run_id;
  useEffect(() => {
    if (!running || !currentId) return;
    const timer = window.setInterval(() => {
      if (Date.now() - lastEvent.current > 3000) void fetchRun(currentId);
    }, 3000);
    return () => window.clearInterval(timer);
  }, [running, currentId, fetchRun]);

  const start = async (params: Record<string, unknown>) => {
    setStarting(true);
    setError(null);
    early.current = [];
    try {
      let r = await api.service<Run>(method, params);
      for (const ev of early.current) if (ev.data.run_id === r.run_id) r = applyEvent(r, ev);
      runId.current = r.run_id;
      lastEvent.current = Date.now();
      setRun(r);
      if (r.status !== "running") void fetchRun(r.run_id);
    } catch (e) {
      setError(e as AppError);
    } finally {
      early.current = null;
      setStarting(false);
    }
  };

  const stop = async () => {
    if (!run) return;
    try {
      const snap = await api.service<Run>("diag.cancel", { run_id: run.run_id });
      setRun((r) => (r && r.run_id === snap.run_id ? mergeSnapshot(r, snap) : r));
    } catch (e) {
      setError(e as AppError);
    }
  };

  return { run, error, starting, running, start, stop };
}

function RunControls({ running, starting, canRun, onStop }: { running: boolean; starting: boolean; canRun: boolean; onStop: () => void }) {
  const { t } = useTranslation();
  // Distinct keys: reusing one element would turn the clicked Stop button
  // into a submit button before the click's default action runs.
  return running ? (
    <Button key="stop" variant="tonal" className="mt-6" onClick={onStop}>
      <Square aria-hidden="true" />
      {t("dx.stop")}
    </Button>
  ) : (
    <Button key="run" type="submit" className="mt-6" busy={starting} disabled={starting || !canRun}>
      {!starting && <Play aria-hidden="true" />}
      {t("dx.run")}
    </Button>
  );
}

function liveSummary(run: Run): PingSummary {
  const s = run.summary as PingSummary | null;
  if (run.status !== "running" && s) return s;
  const replies = run.replies ?? [];
  const rtts = replies.filter((r) => r.status === "reply" && r.rtt_ms !== undefined).map((r) => r.rtt_ms as number);
  const sent = replies.length;
  const received = rtts.length;
  const avg = received ? rtts.reduce((a, b) => a + b, 0) / received : 0;
  return {
    sent,
    received,
    loss_percent: sent ? ((sent - received) / sent) * 100 : 0,
    min_ms: received ? Math.min(...rtts) : 0,
    avg_ms: avg,
    max_ms: received ? Math.max(...rtts) : 0,
    stddev_ms: 0,
  };
}

function fmtLoss(v: number): string {
  return Number.isInteger(v) ? String(v) : v.toFixed(1);
}

export function pingReport(t: TFunction, run: Run): string {
  const s = liveSummary(run);
  const lines = [`ping ${run.target} (${run.address}) · ${pathText(t, run.path)} · ${t(`dx.status.${run.status}`)}`];
  for (const r of run.replies ?? []) {
    lines.push(`${r.seq}\t${t(`dx.probe.${r.status}`)}\t${r.from ?? ""}\t${r.rtt_ms !== undefined ? formatMs(r.rtt_ms) : ""}\t${r.ttl ? `ttl=${r.ttl}` : ""}`.trimEnd());
  }
  lines.push(
    t("dx.ping.reportSummary", {
      sent: s.sent,
      received: s.received,
      loss: fmtLoss(s.loss_percent),
      min: formatMs(s.min_ms),
      avg: formatMs(s.avg_ms),
      max: formatMs(s.max_ms),
    }),
  );
  if (run.error) lines.push(describeError(t, run.error));
  return lines.join("\n");
}

function PingTool({ targets }: { targets: QuickTarget[] }) {
  const { t } = useTranslation();
  const [target, setTarget] = useState("");
  const [count, setCount] = useState(4);
  const [continuous, setContinuous] = useState(false);
  const { run, error, starting, running, start, stop } = useRun("diag.ping");
  const listRef = useRef<HTMLDivElement>(null);
  const replyCount = run?.replies?.length ?? 0;
  const shownReplies = useRef(0);

  // Keep the newest reply in view.
  useEffect(() => {
    const el = listRef.current;
    if (el && shownReplies.current !== replyCount) el.scrollTop = el.scrollHeight;
    shownReplies.current = replyCount;
  });

  const submit = (e: FormEvent) => {
    e.preventDefault();
    void start({ target: target.trim(), count: continuous ? 0 : count, continuous });
  };
  const s = run ? liveSummary(run) : null;
  const locked = running || starting;

  return (
    <div className="flex flex-col gap-4">
      <Card>
        <form onSubmit={submit} className="flex flex-col gap-4" noValidate>
          <div className="flex items-start gap-3">
            <TargetField label={t("dx.targetHost")} value={target} onChange={setTarget} targets={targets} disabled={locked} />
            <RunControls running={running} starting={starting} canRun={!!target.trim() && (continuous || (count >= 1 && count <= 100))} onStop={() => void stop()} />
          </div>
          <div className="flex flex-wrap items-end gap-4">
            <label className="flex w-28 flex-col gap-1.5">
              <span className="text-[13px] font-medium text-on-surface-variant">{t("dx.ping.countLabel")}</span>
              <Input type="number" min={1} max={100} value={count} disabled={locked || continuous} onChange={(e) => setCount(Number(e.target.value))} />
            </label>
            <label className="flex h-10 items-center gap-2 text-sm">
              <input type="checkbox" className="size-4 accent-[var(--primary)]" checked={continuous} disabled={locked} onChange={(e) => setContinuous(e.target.checked)} />
              {t("dx.ping.continuous")}
            </label>
          </div>
          <ErrorText title={error?.message}>{error ? describeError(t, error) : null}</ErrorText>
        </form>
      </Card>

      {run && s && (
        <Card className="flex flex-col gap-3" aria-label={t("dx.result")} data-testid="ping-result">
          <ResultHeader
            title={`${run.target}${run.address && run.address !== run.target ? ` (${run.address})` : ""}`}
            path={run.path}
            status={<RunStatusBadge run={run} />}
            copyText={pingReport(t, run)}
          />
          <dl className="grid grid-cols-3 gap-3 rounded-xl bg-surface-container px-4 py-3 text-sm">
            <div>
              <dt className="text-xs text-on-surface-variant">{t("dx.ping.sentReceived")}</dt>
              <dd className="font-medium tabular" data-testid="ping-sent-received">
                {s.sent} / {s.received}
              </dd>
            </div>
            <div>
              <dt className="text-xs text-on-surface-variant">{t("dx.ping.loss")}</dt>
              <dd className="font-medium tabular">{fmtLoss(s.loss_percent)}%</dd>
            </div>
            <div>
              <dt className="text-xs text-on-surface-variant">{t("dx.ping.minAvgMax")}</dt>
              <dd className="font-medium tabular">
                {s.received ? `${formatMs(s.min_ms)} / ${formatMs(s.avg_ms)} / ${formatMs(s.max_ms)}` : "–"}
              </dd>
            </div>
          </dl>
          {run.error && <ErrorText title={run.error.message}>{describeError(t, run.error)}</ErrorText>}
          {replyCount > 0 && (
            <div ref={listRef} className="max-h-64 overflow-y-auto rounded-xl bg-surface-container">
              <table className="w-full text-[13px]" aria-label={t("dx.ping.replies")}>
                <thead className="sticky top-0 bg-surface-container">
                  <tr>
                    <th className={thClass}>{t("dx.ping.seq")}</th>
                    <th className={thClass}>{t("dx.result")}</th>
                    <th className={thClass}>{t("dx.ping.time")}</th>
                    <th className={thClass}>TTL</th>
                  </tr>
                </thead>
                <tbody className="font-mono">
                  {run.replies?.map((r) => (
                    <tr key={r.seq} className="border-t border-outline-variant" data-testid="ping-reply">
                      <td className={cn(tdClass, "tabular text-on-surface-variant")}>{r.seq}</td>
                      <td className={cn(tdClass, r.status !== "reply" && "text-error")}>
                        {t(`dx.probe.${r.status}`)}
                        {r.from ? ` · ${r.from}` : ""}
                      </td>
                      <td className={cn(tdClass, "tabular")}>{r.rtt_ms !== undefined ? formatMs(r.rtt_ms) : "–"}</td>
                      <td className={cn(tdClass, "tabular")}>{r.ttl ?? "–"}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </Card>
      )}
    </div>
  );
}

export function traceReport(t: TFunction, run: Run): string {
  const lines = [`traceroute ${run.target} (${run.address}) · ${pathText(t, run.path)} · ${t(`dx.status.${run.status}`)}`];
  for (const h of run.hops ?? []) {
    const host = h.hostname ? `${h.hostname} (${h.address})` : (h.address ?? "*");
    const probes = h.probes.map((p) => (p.status === "timeout" ? "*" : p.rtt_ms !== undefined ? formatMs(p.rtt_ms) : t(`dx.probe.${p.status}`))).join("  ");
    lines.push(`${h.hop}\t${h.address ? host : t("dx.trace.noReply")}\t${probes}`);
  }
  const s = run.summary as TraceSummary | null;
  if (run.status !== "running" && s) lines.push(t(s.reached ? "dx.trace.reached" : "dx.trace.notReached", { hops: s.hops }));
  if (run.error) lines.push(describeError(t, run.error));
  return lines.join("\n");
}

function TraceTool({ targets }: { targets: QuickTarget[] }) {
  const { t } = useTranslation();
  const [target, setTarget] = useState("");
  const [maxHops, setMaxHops] = useState(30);
  const [resolveNames, setResolveNames] = useState(true);
  const { run, error, starting, running, start, stop } = useRun("diag.trace");
  const submit = (e: FormEvent) => {
    e.preventDefault();
    void start({ target: target.trim(), max_hops: maxHops, resolve_names: resolveNames });
  };
  const locked = running || starting;
  const hops = run?.hops ?? [];
  const summary = run?.summary as TraceSummary | null | undefined;

  return (
    <div className="flex flex-col gap-4">
      <Card>
        <form onSubmit={submit} className="flex flex-col gap-4" noValidate>
          <div className="flex items-start gap-3">
            <TargetField label={t("dx.targetHost")} value={target} onChange={setTarget} targets={targets} disabled={locked} />
            <RunControls running={running} starting={starting} canRun={!!target.trim() && maxHops >= 1 && maxHops <= 64} onStop={() => void stop()} />
          </div>
          <div className="flex flex-wrap items-end gap-4">
            <label className="flex w-28 flex-col gap-1.5">
              <span className="text-[13px] font-medium text-on-surface-variant">{t("dx.trace.maxHopsLabel")}</span>
              <Input type="number" min={1} max={64} value={maxHops} disabled={locked} onChange={(e) => setMaxHops(Number(e.target.value))} />
            </label>
            <label className="flex h-10 items-center gap-2 text-sm">
              <input type="checkbox" className="size-4 accent-[var(--primary)]" checked={resolveNames} disabled={locked} onChange={(e) => setResolveNames(e.target.checked)} />
              {t("dx.trace.resolveNames")}
            </label>
          </div>
          <ErrorText title={error?.message}>{error ? describeError(t, error) : null}</ErrorText>
        </form>
      </Card>

      {run && (
        <Card className="flex flex-col gap-3" aria-label={t("dx.result")} data-testid="trace-result">
          <ResultHeader
            title={`${run.target}${run.address && run.address !== run.target ? ` (${run.address})` : ""}`}
            path={run.path}
            status={<RunStatusBadge run={run} />}
            copyText={traceReport(t, run)}
          />
          <p className="text-sm text-on-surface-variant" aria-live="polite">
            {run.status === "running"
              ? t("dx.trace.progress", { hop: hops.length + 1 })
              : summary
                ? t(summary.reached ? "dx.trace.reached" : "dx.trace.notReached", { hops: summary.hops })
                : ""}
          </p>
          {run.error && <ErrorText title={run.error.message}>{describeError(t, run.error)}</ErrorText>}
          {hops.length > 0 && (
            <div className="overflow-x-auto rounded-xl bg-surface-container">
              <table className="w-full text-[13px]">
                <thead>
                  <tr>
                    <th className={thClass}>{t("dx.trace.hop")}</th>
                    <th className={thClass}>{t("dx.trace.host")}</th>
                    <th className={thClass}>{t("dx.trace.probes")}</th>
                  </tr>
                </thead>
                <tbody className="font-mono">
                  {hops.map((h) => (
                    <tr key={h.hop} className="border-t border-outline-variant" data-testid="trace-hop">
                      <td className={cn(tdClass, "tabular text-on-surface-variant")}>{h.hop}</td>
                      <td className={cn(tdClass, "break-all")}>
                        {h.address ? (
                          <>
                            {h.hostname ?? h.address}
                            {h.hostname && <span className="text-on-surface-variant"> ({h.address})</span>}
                          </>
                        ) : (
                          <span className="text-on-surface-variant">{t("dx.trace.noReply")}</span>
                        )}
                      </td>
                      <td className={cn(tdClass, "tabular whitespace-nowrap")}>
                        {h.probes.map((p, i) => (
                          <span key={i} className={cn("mr-3", p.status !== "reply" && p.status !== "ttl_exceeded" && "text-on-surface-variant")}>
                            {p.status === "timeout" ? "*" : p.rtt_ms !== undefined ? formatMs(p.rtt_ms) : t(`dx.probe.${p.status}`)}
                          </span>
                        ))}
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </Card>
      )}
    </div>
  );
}
