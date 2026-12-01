// Shapes exchanged with the Rust side (src-tauri/src/lib.rs) and, through
// it, the background service (desktop/service).

/** Every command rejects with this. `code` is stable and localised by the UI. */
export interface AppError {
  code: string;
  message: string;
  retry_after?: number;
  details?: unknown;
}

export interface NodeView {
  id: string;
  name: string;
  offline: boolean;
  updated_at: string;
}

export type TunnelState = "idle" | "connecting" | "connected" | "reconnecting" | "disconnecting" | "failed";

export interface StatusView {
  state: TunnelState;
  owner?: { id: string; name: string } | null;
  node?: { id: string; name: string } | null;
  since?: string;
  connected_at?: string | null;
  tunnel_ip?: string;
  interface?: string;
  driver?: "dco" | "tap" | "tun" | string;
  rx_bytes?: number;
  tx_bytes?: number;
  rx_rate?: number;
  tx_rate?: number;
  attempt?: number;
  error?: { code: string; message: string; details?: unknown } | null;
  is_owner?: boolean;
}

export interface AppView {
  onboarded: boolean;
  enterprise: string | null;
  username: string | null;
  server: string;
  nodes: NodeView[];
  selected_node: string | null;
  auto_connect: boolean;
  last_refresh: number | null;
  refresh_error: AppError | null;
  service_up: boolean;
  service_error: AppError | null;
  status: StatusView;
  version: string;
  /** False when this build has no update address. */
  updates_enabled: boolean;
  /** A newer version found by the last update check. */
  update: UpdateInfo | null;
}

/** A newer FabricLink release (check_update, AppView.update). */
export interface UpdateInfo {
  version: string;
  notes?: string | null;
  pub_date?: string | null;
}

/** Payload of "app://update-progress": bytes downloaded so far. */
export interface UpdateProgress {
  received: number;
  total: number | null;
}

export interface LogEntry {
  seq: number;
  time: string;
  line: string;
}

// ---- diagnostics (desktop/service/internal/diag) ----------------------------

export interface DiagError {
  error: string;
  message: string;
}

export interface DiagPath {
  kind: "tunnel" | "local" | "unknown";
  interface?: string;
  source?: string;
  node_id?: string;
  forced: boolean;
  note?: string;
}

export interface QuickTarget {
  kind: "vpn_server" | "tunnel_dns" | "route_gateway" | "route" | string;
  target: string;
  label?: string;
  node_id: string;
}

export type Resolver = "system" | "tunnel" | "custom";

export interface DnsAnswer {
  name: string;
  type: string;
  ttl: number;
  value: string;
}

export interface DnsResult {
  resolver: Resolver;
  server: string;
  rcode: string;
  answers: DnsAnswer[];
  duration_ms: number;
  path: DiagPath;
  error?: DiagError;
}

export interface DnsResponse {
  target: string;
  name: string;
  type: string;
  results: DnsResult[];
}

export type ProbeStatus = "reply" | "timeout" | "ttl_exceeded" | "unreachable" | "error";

export interface PingReply {
  run_id: string;
  seq: number;
  status: ProbeStatus;
  rtt_ms?: number;
  ttl?: number;
  from?: string;
}

export interface PingSummary {
  sent: number;
  received: number;
  loss_percent: number;
  min_ms: number;
  avg_ms: number;
  max_ms: number;
  stddev_ms: number;
}

export interface TraceProbe {
  status: ProbeStatus;
  rtt_ms?: number;
  from?: string;
}

export interface TraceHop {
  run_id: string;
  hop: number;
  address?: string;
  hostname?: string;
  probes: TraceProbe[];
  reached: boolean;
}

export interface TraceSummary {
  hops: number;
  reached: boolean;
  max_hops: number;
}

export type RunStatus = "running" | "completed" | "cancelled" | "failed";

export interface Run {
  run_id: string;
  kind: "ping" | "trace";
  target: string;
  address: string;
  path: DiagPath;
  status: RunStatus;
  started_at: number;
  replies?: PingReply[];
  hops?: TraceHop[];
  summary: PingSummary | TraceSummary | null;
  error?: DiagError;
}

export interface RunDone {
  run_id: string;
  kind: "ping" | "trace";
  status: RunStatus;
  summary: PingSummary | TraceSummary | null;
  error?: DiagError;
}

export type DiagEvent =
  | { type: "diagnostics_ping"; data: PingReply }
  | { type: "diagnostics_hop"; data: TraceHop }
  | { type: "diagnostics_done"; data: RunDone };

export type ServiceEvent =
  | { event: "status"; data: StatusView }
  | { event: "log"; data: LogEntry }
  | { event: "diag"; data: DiagEvent };
