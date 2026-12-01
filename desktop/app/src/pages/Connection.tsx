import { useState, type FormEvent } from "react";
import { useTranslation } from "react-i18next";
import { ArrowDown, ArrowUp, Check, Eye, EyeOff, KeyRound, LoaderCircle, RefreshCw, ShieldAlert, ShieldCheck, ShieldOff, Users } from "lucide-react";
import { api } from "../bridge";
import { Badge, Button, Card, CardTitle, Detail, ErrorText, IconButton, TextField } from "../components/ui";
import { Page } from "../components/Page";
import { RateChart } from "../components/RateChart";
import { describeError } from "../lib/errors";
import { formatAgo, formatBytes, formatDuration, formatRate } from "../lib/format";
import { useNow } from "../lib/hooks";
import { cn } from "../lib/utils";
import { inUseByOther, useAppState, useSamples, useView } from "../state/app";
import type { AppError, NodeView, StatusView } from "../types";

export default function ConnectionPage() {
  const { t } = useTranslation();
  const { status } = useAppState();
  const showTraffic = !!status.is_owner && (status.state === "connected" || status.state === "reconnecting");
  return (
    <Page title={t("nav.connection")}>
      <StatusCard />
      {showTraffic && <TrafficCard status={status} />}
      <NodeList />
    </Page>
  );
}

/** What the card shows: another user's failed tunnel is just "not connected". */
function displayState(s: StatusView): StatusView["state"] {
  if (s.state === "failed" && s.owner && !s.is_owner) return "idle";
  return s.state;
}

const TONES = {
  idle: "bg-surface-container-highest text-on-surface-variant",
  busy: "bg-warning-container text-on-warning-container",
  connected: "bg-success-container text-on-success-container",
  failed: "bg-error-container text-on-error-container",
} as const;

function StatusCard() {
  const { t } = useTranslation();
  const view = useView();
  const { status } = useAppState();
  const now = useNow(1000);
  const [pending, setPending] = useState(false);
  const [actionError, setActionError] = useState<AppError | null>(null);
  const [askPassword, setAskPassword] = useState(false);

  const foreign = inUseByOther(status);
  const state = displayState(status);
  const selected = view.nodes.find((n) => n.id === view.selected_node) ?? null;
  const connectable = !!selected && !selected.offline;

  // A new state replaces the error of the last action.
  const [seenState, setSeenState] = useState(status.state);
  if (seenState !== status.state) {
    setSeenState(status.state);
    setActionError(null);
    if (status.state !== "failed") setAskPassword(false);
  }

  const run = async (action: () => Promise<unknown>) => {
    setPending(true);
    setActionError(null);
    try {
      await action();
    } catch (e) {
      setActionError(e as AppError);
    } finally {
      setPending(false);
    }
  };
  const connect = (id?: string) => run(() => api.connect(id ?? selected?.id));
  const disconnect = () => run(() => api.disconnect());

  const failure = state === "failed" ? status.error : null;
  const needsPassword =
    (failure?.code === "auth_failed" || actionError?.code === "no_credentials" || actionError?.code === "auth_failed") && !foreign;

  let tone: keyof typeof TONES = "idle";
  let Icon = ShieldOff;
  let title = t("status.idle");
  if (foreign) {
    Icon = Users;
    title = t("status.inUse", { owner: status.owner?.name ?? "" });
  } else if (state === "connected") {
    tone = "connected";
    Icon = ShieldCheck;
    title = t("status.connected");
  } else if (state === "connecting" || state === "reconnecting" || state === "disconnecting") {
    tone = "busy";
    title = t(`status.${state}`);
  } else if (state === "failed") {
    tone = "failed";
    Icon = ShieldAlert;
    title = t("status.failed");
  }
  const spinning = tone === "busy";

  const nodeName = status.node?.name;
  let subtitle: string;
  if (foreign) subtitle = t("status.inUseHint");
  else if (state === "idle") subtitle = selected ? t("home.willConnect", { name: selected.name }) : t("home.noneSelected");
  else subtitle = nodeName ?? selected?.name ?? "";

  let detail = "";
  if (!foreign) {
    if (state === "connecting") detail = t("home.authenticating");
    else if (state === "reconnecting") {
      detail = [status.attempt ? t("status.attempt", { attempt: status.attempt }) : "", status.error ? describeError(t, status.error) : ""]
        .filter(Boolean)
        .join(" · ");
    } else if (failure) detail = describeError(t, failure);
  }

  const up = view.service_up;
  let primary: { label: string; onClick?: () => void; variant: "filled" | "tonal" | "outlined"; disabled: boolean };
  if (foreign) primary = { label: t("home.connect"), variant: "filled", disabled: true };
  else if (state === "connecting") primary = { label: t("home.cancel"), onClick: disconnect, variant: "outlined", disabled: !up };
  else if (state === "connected" || state === "reconnecting") primary = { label: t("home.disconnect"), onClick: disconnect, variant: "tonal", disabled: !up };
  else if (state === "disconnecting") primary = { label: t("home.disconnect"), variant: "tonal", disabled: true };
  else if (state === "failed") primary = { label: t("home.retry"), onClick: () => void connect(), variant: "filled", disabled: !up || !connectable };
  else primary = { label: t("home.connect"), onClick: () => void connect(), variant: "filled", disabled: !up || !connectable };

  const active = (state === "connected" || state === "reconnecting") && !!status.is_owner;
  const canSwitch = active && connectable && selected && status.node && selected.id !== status.node.id;
  const connectedAt = status.connected_at ? Date.parse(status.connected_at) : NaN;

  return (
    <Card className="flex flex-col gap-4 p-6" aria-label={t("status.region")} data-state={foreign ? "in_use" : state}>
      <div className="flex items-center gap-4">
        <span className={cn("flex size-14 shrink-0 items-center justify-center rounded-2xl", TONES[tone])} aria-hidden="true">
          {spinning ? <LoaderCircle className="size-7 animate-spin" /> : <Icon className="size-7" />}
        </span>
        <div className="min-w-0 flex-1" role="status" aria-live="polite" aria-atomic="true">
          <h2 className="truncate text-xl font-semibold" data-testid="status-title">
            {title}
          </h2>
          {subtitle && <p className="text-sm text-on-surface-variant">{subtitle}</p>}
          {detail && (
            <p className={cn("mt-0.5 text-[13px]", failure ? "text-error" : "text-on-surface-variant")} title={failure?.message ?? status.error?.message}>
              {detail}
            </p>
          )}
        </div>
        <Button
          size="lg"
          variant={primary.variant}
          disabled={primary.disabled || pending}
          busy={pending || state === "disconnecting"}
          onClick={primary.onClick}
          data-testid="primary-action"
        >
          {primary.label}
        </Button>
      </div>

      {active && (
        <dl className="grid grid-cols-3 gap-4 rounded-xl bg-surface-container px-4 py-3">
          <Detail label={t("home.duration")} mono>
            {Number.isFinite(connectedAt) ? formatDuration((now - connectedAt) / 1000) : "–"}
          </Detail>
          <Detail label={t("home.tunnelIp")} mono>
            {status.tunnel_ip || "–"}
          </Detail>
          <Detail label={t("home.driver")}>{status.driver ? t(`driver.${status.driver}`, { defaultValue: status.driver.toUpperCase() }) : "–"}</Detail>
        </dl>
      )}

      {!up && <p className="text-xs text-on-surface-variant">{t("status.stale")}</p>}
      <ErrorText title={actionError?.message}>{actionError ? describeError(t, actionError) : null}</ErrorText>

      {(canSwitch || (needsPassword && !askPassword)) && (
        <div className="flex flex-wrap gap-2">
          {canSwitch && (
            <Button variant="outlined" size="sm" disabled={pending || !up} onClick={() => void connect(selected.id)}>
              {t("home.switchTo", { name: selected.name })}
            </Button>
          )}
          {needsPassword && !askPassword && (
            <Button variant="tonal" size="sm" onClick={() => setAskPassword(true)}>
              <KeyRound aria-hidden="true" />
              {t("home.reenterPassword")}
            </Button>
          )}
        </div>
      )}
      {needsPassword && askPassword && (
        <PasswordRetry
          username={view.username ?? ""}
          onCancel={() => setAskPassword(false)}
          onRetry={async (password) => {
            await api.updatePassword(password);
            setAskPassword(false);
            await connect(status.node?.id && view.nodes.some((n) => n.id === status.node?.id && !n.offline) ? status.node.id : undefined);
          }}
        />
      )}
    </Card>
  );
}

function PasswordRetry({ username, onRetry, onCancel }: { username: string; onRetry: (password: string) => Promise<void>; onCancel: () => void }) {
  const { t } = useTranslation();
  const [password, setPassword] = useState("");
  const [show, setShow] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<AppError | null>(null);
  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setBusy(true);
    setError(null);
    try {
      await onRetry(password);
    } catch (err) {
      setError(err as AppError);
    } finally {
      setBusy(false);
    }
  };
  return (
    <form onSubmit={submit} className="flex flex-col gap-3 rounded-xl bg-surface-container p-4" noValidate>
      <TextField
        label={t("home.passwordPrompt", { username })}
        type={show ? "text" : "password"}
        value={password}
        autoFocus
        autoComplete="current-password"
        onChange={(e) => setPassword(e.target.value)}
        error={error ? describeError(t, error) : undefined}
        trailing={
          <IconButton label={show ? t("onboarding.hidePassword") : t("onboarding.showPassword")} aria-pressed={show} onClick={() => setShow((v) => !v)}>
            {show ? <EyeOff aria-hidden="true" /> : <Eye aria-hidden="true" />}
          </IconButton>
        }
      />
      <div className="flex justify-end gap-2">
        <Button variant="text" onClick={onCancel} disabled={busy}>
          {t("common.cancel")}
        </Button>
        <Button type="submit" busy={busy} disabled={busy || !password}>
          {busy ? t("home.saving") : t("home.saveAndRetry")}
        </Button>
      </div>
    </form>
  );
}

function TrafficCard({ status }: { status: StatusView }) {
  const { t } = useTranslation();
  const samples = useSamples();
  const tiles = [
    { id: "down", label: t("traffic.down"), Icon: ArrowDown, rate: status.rx_rate, total: status.rx_bytes, color: "text-chart-down" },
    { id: "up", label: t("traffic.up"), Icon: ArrowUp, rate: status.tx_rate, total: status.tx_bytes, color: "text-chart-up" },
  ];
  return (
    <Card aria-label={t("traffic.region")} className="flex flex-col gap-4">
      <div className="grid grid-cols-2 gap-3">
        {tiles.map(({ id, label, Icon, rate, total, color }) => (
          <div key={id} className="flex items-center gap-3 rounded-xl bg-surface-container px-4 py-3" data-testid={`traffic-${id}`}>
            <Icon className={cn("size-5 shrink-0", color)} aria-hidden="true" />
            <div className="min-w-0">
              <p className="text-xs text-on-surface-variant">{label}</p>
              <p className="text-lg font-semibold tabular" data-testid={`rate-${id}`}>
                {formatRate(rate)}
              </p>
              <p className="text-xs text-on-surface-variant tabular">{t("traffic.total", { total: formatBytes(total) })}</p>
            </div>
          </div>
        ))}
      </div>
      <RateChart samples={samples} />
    </Card>
  );
}

function NodeList() {
  const { t, i18n } = useTranslation();
  const view = useView();
  const { status } = useAppState();
  const now = useNow(30_000);
  const [refreshing, setRefreshing] = useState(false);
  const [selectError, setSelectError] = useState<AppError | null>(null);
  const live = view.nodes.filter((n) => !n.offline).length;

  const refresh = async () => {
    setRefreshing(true);
    try {
      await api.refreshNodes();
    } catch {
      // Shown from view.refresh_error.
    } finally {
      setRefreshing(false);
    }
  };
  const select = async (n: NodeView) => {
    setSelectError(null);
    try {
      await api.selectNode(n.id);
    } catch (e) {
      setSelectError(e as AppError);
    }
  };

  const ago = view.last_refresh ? formatAgo(view.last_refresh, now, i18n.language) : null;
  const updated = refreshing
    ? t("servers.refreshing")
    : view.last_refresh
      ? ago
        ? t("servers.updatedAt", { time: ago })
        : t("servers.updatedNow")
      : t("servers.neverUpdated");
  const activeNode = status.is_owner && status.state !== "idle" && status.state !== "failed" ? status.node?.id : undefined;

  return (
    <Card aria-labelledby="servers-title" className="flex flex-col gap-3">
      <div className="flex items-center gap-3">
        <CardTitle id="servers-title">{t("servers.title")}</CardTitle>
        <span className="text-xs text-on-surface-variant">{t("servers.count", { count: live })}</span>
        <span className="ml-auto text-xs text-on-surface-variant" aria-live="polite" data-testid="refresh-time">
          {updated}
        </span>
        <IconButton label={t("servers.refresh")} onClick={() => void refresh()} disabled={refreshing}>
          <RefreshCw className={cn(refreshing && "animate-spin")} aria-hidden="true" />
        </IconButton>
      </div>
      <ErrorText title={view.refresh_error?.message}>
        {view.refresh_error ? t("servers.refreshFailed", { reason: describeError(t, view.refresh_error) }) : null}
      </ErrorText>
      <ErrorText title={selectError?.message}>{selectError ? describeError(t, selectError) : null}</ErrorText>
      {view.nodes.length === 0 ? (
        <p className="rounded-xl bg-surface-container px-4 py-6 text-center text-sm text-on-surface-variant">{t("servers.empty")}</p>
      ) : (
        <div role="radiogroup" aria-labelledby="servers-title" className="flex flex-col gap-1">
          {view.nodes.map((n) => {
            const checked = n.id === view.selected_node;
            return (
              <label
                key={n.id}
                title={n.offline ? t("servers.removedHint") : undefined}
                className={cn(
                  "state-layer flex cursor-pointer items-center gap-3 rounded-xl px-3 py-2.5 has-[:focus-visible]:outline-2 has-[:focus-visible]:outline-primary",
                  checked && "bg-secondary-container text-on-secondary-container",
                  n.offline && "cursor-not-allowed opacity-60",
                )}
                data-testid="node"
              >
                <input
                  type="radio"
                  name="node"
                  className="sr-only"
                  checked={checked}
                  disabled={n.offline}
                  onChange={() => void select(n)}
                  aria-describedby={n.offline ? `node-${n.id}-removed` : undefined}
                />
                <span
                  aria-hidden="true"
                  className={cn(
                    "flex size-5 shrink-0 items-center justify-center rounded-full border-2",
                    checked ? "border-primary bg-primary text-on-primary" : "border-outline",
                  )}
                >
                  {checked && <Check className="size-3" strokeWidth={3.5} />}
                </span>
                <span className={cn("min-w-0 flex-1 truncate text-sm font-medium", n.offline && "line-through")}>{n.name}</span>
                {activeNode === n.id && <Badge tone="success">{t("servers.current")}</Badge>}
                {n.offline && (
                  <Badge tone="error" id={`node-${n.id}-removed`}>
                    {t("servers.removed")}
                  </Badge>
                )}
              </label>
            );
          })}
        </div>
      )}
    </Card>
  );
}
