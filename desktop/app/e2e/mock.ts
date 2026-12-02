// A scripted stand-in for the Tauri backend (src-tauri) and the background
// service, injected with page.addInitScript(installMock, config). It answers
// the same commands, pushes "app://state" and "service://event" events and
// simulates connecting, traffic, logs and diagnostics runs.
//
// installMock is serialised into the page: it must not use anything from
// outside its own body.
/* oxlint-disable unicorn/consistent-function-scoping -- helpers must live inside installMock */

export interface MockError {
  code: string;
  message: string;
  retry_after?: number;
  details?: unknown;
}

export interface MockNode {
  id: string;
  name: string;
  offline?: boolean;
}

export interface MockConfig {
  onboarded?: boolean;
  enterprise?: string;
  username?: string;
  nodes?: MockNode[];
  selected?: string | null;
  autoConnect?: boolean;
  serviceUp?: boolean;
  serviceError?: MockError | null;
  /** Initial tunnel status (merged over idle). */
  status?: Record<string, unknown>;
  lastRefresh?: number | null;
  refreshError?: MockError | null;
  /** Enterprise codes accepted in onboarding, with their node count, or the error they give. */
  enterprises?: Record<string, number | MockError>;
  /** The password the VPN server accepts; others fail with auth_failed. */
  password?: string;
  /** The saved password (onboarding replaces it). */
  savedPassword?: string;
  connectDelayMs?: number;
  /** refresh_nodes fails with this. */
  refreshFails?: MockError | null;
  /** Commands that reject with the given error. */
  errors?: Record<string, MockError>;
  logs?: { line: string }[];
  /** Drop diag events (ping/trace progress), to exercise the diag.run fallback. */
  dropDiagEvents?: boolean;
  pingIntervalMs?: number;
  /** False for a build without an update address (default true). */
  updatesEnabled?: boolean;
  /** Update already found by the periodic check (AppView.update). */
  update?: MockUpdate | null;
  /** What check_update finds (default: nothing newer). */
  latest?: MockUpdate | null;
  /** install_update: download size, or null for an unknown size (default 3 MiB). */
  updateSize?: number | null;
  /** install_update: delay between progress events (default 60 ms). */
  updateStepMs?: number;
  /** Another device of the account is on this node: connect asks first. */
  conflict?: { node: string; device: string } | null;
  /** install_update fails with this after the download (e.g. update_signature). */
  installError?: MockError | null;
}

export interface MockUpdate {
  version: string;
  notes?: string | null;
  pub_date?: string | null;
}

export interface MockControl {
  calls: { cmd: string; args: Record<string, unknown> }[];
  clipboard: string[];
  emit(event: string, payload: unknown): void;
  /** Merges into the AppView and pushes app://state. */
  setView(patch: Record<string, unknown>): void;
  /** Replaces the tunnel status (merged over the current one) and pushes it. */
  setStatus(patch: Record<string, unknown>): void;
  log(line: string): void;
}

declare global {
  interface Window {
    __mock: MockControl;
    __FABRICLINK_MOCK__?: unknown;
  }
}

export function installMock(config: MockConfig = {}): void {
  type Json = Record<string, any>;

  const cfg = config;
  const listeners = new Map<string, Set<(payload: unknown) => void>>();
  const calls: MockControl["calls"] = [];
  const clipboard: string[] = [];
  const now = () => new Date().toISOString();
  const later = (ms: number) => new Promise((r) => setTimeout(r, ms));
  const clone = <T>(v: T): T => JSON.parse(JSON.stringify(v));

  const nodeView = (n: MockNode) => ({ id: n.id, name: n.name, offline: !!n.offline, updated_at: "2026-11-01T00:00:00Z" });
  const defaultNodes: MockNode[] = [
    { id: "node-sg", name: "Singapore" },
    { id: "node-fra", name: "Frankfurt" },
    { id: "node-old", name: "Old Tokyo", offline: true },
  ];
  const nodes = (cfg.nodes ?? defaultNodes).map(nodeView);
  const onboarded = cfg.onboarded ?? true;
  const me = { id: "1000", name: "alice" };

  const view: Json = {
    onboarded,
    enterprise: onboarded ? (cfg.enterprise ?? "Acme0001") : null,
    username: onboarded ? (cfg.username ?? "alice") : null,
    nodes: onboarded ? nodes : [],
    selected_node: onboarded ? (cfg.selected === undefined ? (nodes.find((n) => !n.offline)?.id ?? null) : cfg.selected) : null,
    auto_connect: cfg.autoConnect ?? false,
    last_refresh: cfg.lastRefresh === undefined ? Math.floor(Date.now() / 1000) - 300 : cfg.lastRefresh,
    refresh_error: cfg.refreshError ?? null,
    service_up: cfg.serviceUp ?? true,
    service_error: cfg.serviceError ?? null,
    status: { state: "idle", since: now(), rx_bytes: 0, tx_bytes: 0, rx_rate: 0, tx_rate: 0, is_owner: false, ...cfg.status },
    version: "0.1.0",
    updates_enabled: cfg.updatesEnabled ?? true,
    update: cfg.update ?? null,
  };
  let password = cfg.savedPassword ?? "secret";
  const accepted = cfg.password ?? "secret";
  let pending: { code: string; count: number } | null = null;

  const emit = (event: string, payload: unknown) => {
    for (const cb of listeners.get(event) ?? []) cb(clone(payload));
  };
  const pushState = () => emit("app://state", view);
  const pushStatus = () => emit("service://event", { event: "status", data: view.status });
  const setStatus = (s: Json) => {
    view.status = s;
    pushStatus();
  };

  // ---- log ----
  let seq = 0;
  const logs: { seq: number; time: string; line: string }[] = [];
  const log = (line: string) => {
    const e = { seq: ++seq, time: now(), line };
    logs.push(e);
    emit("service://event", { event: "log", data: e });
  };
  for (const l of cfg.logs ?? [{ line: "FabricLink service 0.1.0 started" }, { line: "listening for clients" }]) {
    logs.push({ seq: ++seq, time: now(), line: l.line });
  }

  // ---- tunnel ----
  let traffic: ReturnType<typeof setInterval> | undefined;
  let session = 0;
  const stopTraffic = () => {
    if (traffic) clearInterval(traffic);
    traffic = undefined;
  };
  const fail = (code: string, message: string, details?: unknown): never => {
    throw { code, message, ...(details !== undefined ? { details } : {}) };
  };
  const activeStates = ["connecting", "connected", "reconnecting", "disconnecting"];

  const connect = async (nodeId: string | undefined, force = false) => {
    if (!view.onboarded) fail("not_onboarded", "sign in first");
    const id = nodeId ?? view.selected_node;
    if (!id) fail("no_node", "no node selected");
    const node = view.nodes.find((n: Json) => n.id === id);
    if (!node) fail("no_node", "unknown node");
    if (node.offline) fail("node_offline", "this node has been removed by the administrator");
    if (!view.service_up) fail("service_unavailable", "the FabricLink service is not running");
    const st = view.status;
    if (st.owner && !st.is_owner && activeStates.includes(st.state)) fail("busy", "the tunnel is in use by another user", { owner: st.owner.name });
    if (!force && cfg.conflict?.node === id)
      fail("in_use_elsewhere", "the account is connected to this node on another device", { device: cfg.conflict.device, platform: "android", node: id });
    if (view.selected_node !== id) {
      view.selected_node = id;
      pushState();
    }
    stopTraffic();
    const mine = ++session;
    setStatus({ state: "connecting", owner: me, node: { id: node.id, name: node.name }, since: now(), rx_bytes: 0, tx_bytes: 0, rx_rate: 0, tx_rate: 0, is_owner: true });
    log(`fabriclink: connecting to "${node.name}" for alice`);
    const started = clone(view.status);
    void (async () => {
      await later(cfg.connectDelayMs ?? 400);
      if (mine !== session || view.status.state !== "connecting") return;
      if (password !== accepted) {
        log("AUTH: Received control message: AUTH_FAILED");
        setStatus({ ...view.status, state: "failed", since: now(), error: { code: "auth_failed", message: "the server rejected the username or password" } });
        return;
      }
      setStatus({
        ...view.status,
        state: "connected",
        since: now(),
        connected_at: now(),
        tunnel_ip: "198.51.100.6",
        interface: "tun0",
        driver: "dco",
      });
      log("Initialization Sequence Completed");
      let tick = 0;
      traffic = setInterval(() => {
        tick++;
        const s = view.status;
        if (s.state !== "connected") return;
        const rx = 120_000 + 80_000 * Math.abs(Math.sin(tick / 3));
        const tx = 15_000 + 10_000 * Math.abs(Math.cos(tick / 4));
        setStatus({ ...s, rx_rate: Math.round(rx), tx_rate: Math.round(tx), rx_bytes: s.rx_bytes + Math.round(rx), tx_bytes: s.tx_bytes + Math.round(tx) });
      }, 1000);
    })();
    return started;
  };

  const disconnect = async () => {
    const st = view.status;
    if (!activeStates.includes(st.state)) fail("not_connected", "no tunnel is running");
    if (st.owner && !st.is_owner) fail("forbidden", "the tunnel belongs to another user", { owner: st.owner.name });
    session++;
    stopTraffic();
    setStatus({ ...st, state: "disconnecting", rx_rate: 0, tx_rate: 0 });
    const result = clone(view.status);
    setTimeout(() => {
      setStatus({ state: "idle", since: now(), rx_bytes: 0, tx_bytes: 0, rx_rate: 0, tx_rate: 0, is_owner: false });
      log("fabriclink: disconnected");
    }, 200);
    return result;
  };

  // ---- diagnostics ----
  const runs = new Map<string, Json>();
  let runSeq = 0;
  const tunnelUp = () => view.status.state === "connected" && view.status.is_owner;
  const pathFor = (target: string) =>
    tunnelUp() && (target.endsWith(".internal.example") || target.startsWith("198.51.100."))
      ? { kind: "tunnel", interface: "tun0", source: "198.51.100.6", node_id: view.status.node?.id, forced: false }
      : { kind: "local", interface: "eth0", source: "192.0.2.20", forced: false };
  const diagEvent = (type: string, data: unknown) => {
    if (!cfg.dropDiagEvents) emit("service://event", { event: "diag", data: { type, data } });
  };
  const checkTarget = (target: unknown) => {
    const t = String(target ?? "").trim();
    if (!t) fail("invalid_target", "target is empty");
    if (!/^[A-Za-z0-9.:-]+$/.test(t)) fail("invalid_target", `"${t}" is not a host name or IP address`);
    if (t.endsWith(".invalid")) fail("dns_not_found", `${t} does not resolve`);
    return t;
  };
  const addressOf = (t: string) => (/^[\d.]+$/.test(t) ? t : t.endsWith(".internal.example") ? "198.51.100.25" : "203.0.113.10");
  const finish = (run: Json, status: string) => {
    if (run.status !== "running") return;
    clearInterval(run.timer);
    run.status = status;
    diagEvent("diagnostics_done", { run_id: run.run_id, kind: run.kind, status, summary: clone(run.summary) });
  };

  const startPing = (p: Json) => {
    const target = checkTarget(p.target);
    if ([...runs.values()].filter((r) => r.status === "running").length >= 4) fail("too_many_runs", "4 diagnostics are already running");
    const run: Json = {
      run_id: `run-${++runSeq}`, kind: "ping", target, address: addressOf(target), path: pathFor(target),
      status: "running", started_at: Date.now(), replies: [],
      summary: { sent: 0, received: 0, loss_percent: 0, min_ms: 0, avg_ms: 0, max_ms: 0, stddev_ms: 0 },
    };
    runs.set(run.run_id, run);
    const count = p.continuous ? Infinity : p.count || 4;
    run.timer = setInterval(() => {
      const n = run.replies.length + 1;
      const lost = n % 5 === 0;
      const reply = lost
        ? { run_id: run.run_id, seq: n, status: "timeout" }
        : { run_id: run.run_id, seq: n, status: "reply", rtt_ms: 20 + n * 1.5, ttl: 57, from: run.address };
      run.replies.push(reply);
      const rtts = run.replies.filter((r: Json) => r.status === "reply").map((r: Json) => r.rtt_ms);
      const s = run.summary;
      s.sent = n;
      s.received = rtts.length;
      s.loss_percent = ((n - rtts.length) / n) * 100;
      s.min_ms = Math.min(...rtts);
      s.max_ms = Math.max(...rtts);
      s.avg_ms = rtts.reduce((a: number, b: number) => a + b, 0) / rtts.length;
      diagEvent("diagnostics_ping", reply);
      if (n >= count) finish(run, "completed");
    }, cfg.pingIntervalMs ?? 150);
    return clone({ ...run, timer: undefined });
  };

  const startTrace = (p: Json) => {
    const target = checkTarget(p.target);
    const maxHops = p.max_hops || 30;
    const run: Json = {
      run_id: `run-${++runSeq}`, kind: "trace", target, address: addressOf(target), path: pathFor(target),
      status: "running", started_at: Date.now(), hops: [], summary: { hops: 0, reached: false, max_hops: maxHops },
    };
    runs.set(run.run_id, run);
    const route = ["192.0.2.1", "", "203.0.113.1", run.address];
    run.timer = setInterval(() => {
      const hop = run.hops.length + 1;
      const address = route[hop - 1];
      const reached = address === run.address;
      const entry = address
        ? {
            run_id: run.run_id, hop, address, reached,
            hostname: p.resolve_names === false ? undefined : reached ? target : `hop${hop}.example.net`,
            probes: [1, 2, 3].map((i) => ({ status: reached ? "reply" : "ttl_exceeded", rtt_ms: hop * 5 + i, from: address })),
          }
        : { run_id: run.run_id, hop, reached: false, probes: [1, 2, 3].map(() => ({ status: "timeout" })) };
      run.hops.push(entry);
      run.summary.hops = hop;
      run.summary.reached = reached;
      diagEvent("diagnostics_hop", entry);
      if (reached || hop >= maxHops) finish(run, "completed");
    }, 120);
    return clone({ ...run, timer: undefined });
  };

  const dns = (p: Json) => {
    const target = checkTarget(p.target);
    const isIp = /^[\d.]+$/.test(target);
    const type = (p.type || (isIp ? "PTR" : "A")).toUpperCase();
    const name = isIp ? `${target.split(".").toReversed().join(".")}.in-addr.arpa.` : `${target}.`;
    const internal = target.endsWith(".internal.example");
    const one = (resolver: string): Json => {
      if (resolver === "tunnel" && !tunnelUp()) {
        if (!p.compare) fail("no_tunnel_dns", "the VPN is not connected or did not push DNS servers");
        return { resolver, server: "", rcode: "", answers: [], duration_ms: 0, path: { kind: "unknown", forced: false },
          error: { error: "no_tunnel_dns", message: "the VPN is not connected or did not push DNS servers" } };
      }
      const viaTunnel = resolver === "tunnel";
      const server = resolver === "custom" ? p.server : viaTunnel ? "198.51.100.53" : "192.0.2.53";
      const path = viaTunnel ? { kind: "tunnel", interface: "tun0", node_id: view.status.node?.id, forced: false } : { kind: "local", interface: "eth0", forced: false };
      const found = !internal || viaTunnel;
      return {
        resolver, server, path, duration_ms: viaTunnel ? 31.4 : 12.25,
        rcode: found ? "NOERROR" : "NXDOMAIN",
        answers: found ? [{ name, type, ttl: 300, value: isIp ? "host.example.com." : internal ? "198.51.100.25" : "203.0.113.10" }] : [],
      };
    };
    const resolvers = p.compare ? ["system", "tunnel"] : [p.resolver || "system"];
    return { target, name, type, results: resolvers.map(one) };
  };

  const targets = () =>
    tunnelUp()
      ? [
          { kind: "vpn_server", target: "vpn.example.com", node_id: view.status.node.id },
          { kind: "tunnel_dns", target: "198.51.100.53", node_id: view.status.node.id },
          { kind: "route", target: "198.51.100.1", label: "198.51.100.0/24", node_id: view.status.node.id },
        ]
      : [];

  const service = async (method: string, params: Json = {}) => {
    if (!view.service_up) fail("service_unavailable", "the FabricLink service is not running");
    switch (method) {
      case "status":
        return view.status;
      case "logs": {
        const after = params.after ?? 0;
        return { entries: logs.filter((e) => e.seq > after).slice(0, params.limit || 2000) };
      }
      case "diag.targets":
        return { targets: targets() };
      case "diag.dns":
        await later(100);
        return dns(params);
      case "diag.ping":
        return startPing(params);
      case "diag.trace":
        return startTrace(params);
      case "diag.run":
      case "diag.cancel": {
        const run = runs.get(params.run_id);
        if (!run) fail("run_not_found", `no diagnostic run ${params.run_id}`);
        if (method === "diag.cancel") finish(run, "cancelled");
        return clone({ ...run, timer: undefined });
      }
    }
    return fail("unknown_method", `unknown method ${method}`);
  };

  // ---- commands ----
  const commands: Record<string, (a: Json) => unknown> = {
    get_state: () => view,
    onboard_enterprise: async ({ code }) => {
      await later(100);
      const c = String(code ?? "").trim();
      if (!c) fail("invalid_enterprise", "enter an enterprise code");
      const known = (cfg.enterprises ?? { Acme0001: 3 })[c];
      if (known === undefined) fail("enterprise_not_found", "enterprise not found");
      if (typeof known === "object") throw known;
      pending = { code: c, count: known as number };
      return known;
    },
    onboard_credentials: async ({ username, password: pw }) => {
      await later(100);
      if (!String(username ?? "").trim() || !pw) fail("invalid_credentials", "enter the username and password");
      if (!pending) fail("not_onboarded", "enter the enterprise code first");
      password = pw;
      Object.assign(view, {
        onboarded: true,
        enterprise: pending!.code,
        username: String(username).trim(),
        nodes: nodes.slice(0, pending!.count),
        last_refresh: Math.floor(Date.now() / 1000),
      });
      view.selected_node = view.nodes.find((n: Json) => !n.offline)?.id ?? null;
      pending = null;
      pushState();
      return null;
    },
    update_password: ({ password: pw }) => {
      password = pw;
      return null;
    },
    switch_account: async ({ username, password: pw }) => {
      await later(50);
      if (!String(username ?? "").trim() || !pw) fail("invalid_credentials", "enter the username and password");
      const reconnect = view.status.is_owner && activeStates.includes(view.status.state);
      if (reconnect) {
        // Like the app: wait until the old session is gone, then reconnect.
        await disconnect();
        await later(250);
      }
      view.username = String(username).trim();
      password = pw;
      pushState();
      if (reconnect) await connect(undefined);
      return null;
    },
    refresh_nodes: async () => {
      await later(150);
      if (cfg.refreshFails) {
        view.refresh_error = cfg.refreshFails;
        pushState();
        throw cfg.refreshFails;
      }
      view.refresh_error = null;
      view.last_refresh = Math.floor(Date.now() / 1000);
      pushState();
      return null;
    },
    select_node: ({ id }) => {
      if (!view.nodes.some((n: Json) => n.id === id)) fail("no_node", "unknown node");
      view.selected_node = id;
      pushState();
      return null;
    },
    vpn_connect: ({ nodeId, force }) => connect(nodeId, !!force),
    vpn_disconnect: () => disconnect(),
    service_call: ({ method, params }) => service(method, params ?? {}),
    set_auto_connect: async ({ enabled }) => {
      await later(50);
      view.auto_connect = !!enabled;
      pushState();
      return null;
    },
    logout: async () => {
      await later(50);
      if (view.status.is_owner && activeStates.includes(view.status.state)) await disconnect();
      Object.assign(view, { onboarded: false, enterprise: null, username: null, nodes: [], selected_node: null, auto_connect: false, last_refresh: null, refresh_error: null });
      pushState();
      return null;
    },
    check_update: async () => {
      await later(100);
      if (!view.updates_enabled) fail("update_disabled", "this build has no update address");
      view.update = cfg.latest ?? null;
      pushState();
      return view.update;
    },
    install_update: async () => {
      if (!view.update) fail("update_none", "no update is available");
      const total = cfg.updateSize === undefined ? 3 * 1024 * 1024 : cfg.updateSize;
      const size = total ?? 2 * 1024 * 1024;
      for (let step = 1; step <= 4; step++) {
        await later(cfg.updateStepMs ?? 60);
        emit("app://update-progress", { received: Math.round((size * step) / 4), total });
      }
      if (cfg.installError) throw cfg.installError;
      return null;
    },
    "plugin:clipboard-manager|write_text": ({ text }) => {
      clipboard.push(String(text));
      return null;
    },
  };

  window.__FABRICLINK_MOCK__ = {
    async invoke(cmd: string, args: Record<string, unknown> = {}) {
      calls.push({ cmd, args: clone(args) });
      const forced = cfg.errors?.[cmd];
      if (forced) throw clone(forced);
      const fn = commands[cmd];
      if (!fn) throw { code: "internal", message: `command ${cmd} not found` };
      return clone(await fn(args as Json));
    },
    listen(event: string, cb: (payload: unknown) => void) {
      if (!listeners.has(event)) listeners.set(event, new Set());
      listeners.get(event)!.add(cb);
      return () => listeners.get(event)?.delete(cb);
    },
  };

  window.__mock = {
    calls,
    clipboard,
    emit,
    setView(patch) {
      Object.assign(view, patch);
      pushState();
    },
    setStatus(patch) {
      setStatus({ ...view.status, ...patch });
    },
    log,
  };
}
