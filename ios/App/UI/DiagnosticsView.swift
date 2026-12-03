import FabricLinkKit
import SwiftUI
import UIKit

enum RunStatus { case running, completed, cancelled, failed }

/// One ping or traceroute run as the page shows it.
struct RunView {
    var info: RunInfo?
    var replies: [PingReply] = []
    var hops: [TraceHop] = []
    var status = RunStatus.running
    var error: UIError?
    var summary: PingSummary { PingSummary.of(replies) }
}

/// The Diagnostics page's state; runs keep going while the page is not shown.
@MainActor
final class DiagnosticsModel: ObservableObject {
    enum Tool: Hashable { case dns, ping, trace }

    @Published var tool = Tool.dns
    // DNS
    @Published var dnsTarget = ""
    @Published var dnsType: DnsType? = nil
    @Published var resolver = ResolverChoice.system
    @Published var customServer = ""
    @Published var dnsRoute = Route.auto
    @Published private(set) var dnsBusy = false
    @Published private(set) var dnsResult: DnsResponse?
    @Published private(set) var dnsError: UIError?
    // Ping
    @Published var pingTarget = ""
    @Published var count = String(Limits.pingDefaultCount)
    @Published var continuous = false
    @Published var interval = String(Limits.pingDefaultIntervalMs)
    @Published var size = String(Limits.pingDefaultSize)
    @Published var timeout = String(Limits.pingDefaultTimeoutMs)
    @Published var pingRoute = Route.auto
    @Published private(set) var ping: RunView?
    // Traceroute
    @Published var traceTarget = ""
    @Published var maxHops = String(Limits.traceDefaultHops)
    @Published var resolveNames = false
    @Published var traceRoute = Route.auto
    @Published private(set) var trace: RunView?

    private let platform = IOSDiagPlatform()
    private lazy var engine = DiagnosticsEngine(platform: platform)
    private let vpn: VPNController
    private var pingTask: Task<Void, Never>?
    private var traceTask: Task<Void, Never>?

    init(vpn: VPNController) { self.vpn = vpn }

    /// The tunnel's current routes and DNS servers, for path decisions.
    private func refreshTunnel() async {
        let d = await vpn.request(.tunnelInfo)
        platform.setTunnel(d.flatMap { try? JSONDecoder().decode(TunnelInfo.self, from: $0) })
    }

    func runDNS() {
        guard !dnsBusy else { return }
        dnsBusy = true
        dnsError = nil
        dnsResult = nil
        let req = DnsRequest(target: dnsTarget, type: dnsType, resolver: resolver, server: customServer, route: dnsRoute)
        Task {
            await refreshTunnel()
            do { dnsResult = try await engine.dns(req) } catch { dnsError = UIError(error) }
            dnsBusy = false
        }
    }

    var pingValues: PingRequest? {
        guard let c = Int(count.trimmingCharacters(in: .whitespaces)), let i = Int(interval.trimmingCharacters(in: .whitespaces)),
              let s = Int(size.trimmingCharacters(in: .whitespaces)), let t = Int(timeout.trimmingCharacters(in: .whitespaces)) else { return nil }
        let r = PingRequest(target: pingTarget, count: c, continuous: continuous, intervalMs: i, size: s, timeoutMs: t, route: pingRoute)
        return pingProblem(r) == nil ? r : nil
    }

    var traceValues: TraceRequest? {
        guard let h = Int(maxHops.trimmingCharacters(in: .whitespaces)), (1...Limits.traceMaxHops).contains(h) else { return nil }
        return TraceRequest(target: traceTarget, maxHops: h, resolveNames: resolveNames, route: traceRoute)
    }

    func runPing() {
        guard let req = pingValues, ping?.status != .running else { return }
        ping = RunView()
        pingTask = Task {
            await refreshTunnel()
            await consume(engine.ping(req)) { [weak self] f in f(&self!.ping) }
        }
    }

    func runTrace() {
        guard let req = traceValues, trace?.status != .running else { return }
        trace = RunView()
        traceTask = Task {
            await refreshTunnel()
            await consume(engine.trace(req)) { [weak self] f in f(&self!.trace) }
        }
    }

    func stopPing() { pingTask?.cancel() }
    func stopTrace() { traceTask?.cancel() }

    private func consume(_ stream: AsyncThrowingStream<RunEvent, Error>, _ edit: (_ f: (inout RunView?) -> Void) -> Void) async {
        do {
            for try await ev in stream {
                edit { v in
                    switch ev {
                    case .started(let i): v?.info = i
                    case .reply(let r): v?.replies.append(r)
                    case .hop(let h): v?.hops.append(h)
                    }
                }
            }
            edit { $0?.status = Task.isCancelled ? .cancelled : .completed }
        } catch {
            edit { v in
                if Task.isCancelled || error is CancellationError {
                    v?.status = .cancelled
                } else {
                    v?.status = .failed
                    v?.error = UIError(error)
                }
            }
        }
    }
}

// MARK: - texts

func pathText(_ p: DiagPath?) -> String {
    guard let p, p.kind != .unknown else { return L("dx_path_unknown") }
    if p.kind == .tunnel { return L("dx_path_tunnel") }
    if let i = p.iface { return L("dx_path_local", i) }
    return L("dx_path_local_no_iface")
}

private func resolverLabel(_ r: Resolver) -> String {
    switch r {
    case .system: L("dx_resolver_system")
    case .tunnel: L("dx_resolver_tunnel")
    case .custom: L("dx_resolver_custom")
    }
}

private func probeLabel(_ s: ProbeStatus) -> String {
    switch s {
    case .reply: L("dx_probe_reply")
    case .timeout: L("dx_probe_timeout")
    case .ttlExceeded: L("dx_probe_ttl_exceeded")
    case .unreachable: L("dx_probe_unreachable")
    case .error: L("dx_probe_error")
    }
}

private func statusLabel(_ s: RunStatus) -> String {
    switch s {
    case .running: L("dx_status_running")
    case .completed: L("dx_status_completed")
    case .cancelled: L("dx_status_cancelled")
    case .failed: L("dx_status_failed")
    }
}

/// A round trip as the desktop shows it: "4.21 ms", "42.1 ms", "421 ms"; "–" when unknown.
func formatMs(_ ms: Double?) -> String {
    guard let ms, ms.isFinite else { return "–" }
    let digits = ms < 10 ? 2 : ms < 100 ? 1 : 0
    return String(format: "%.\(digits)f ms", ms)
}

private func formatLoss(_ v: Double) -> String { v == v.rounded() ? String(Int(v)) : String(format: "%.1f", v) }

private func runTitle(_ i: RunInfo) -> String { i.address != i.target ? "\(i.target) (\(i.address))" : i.target }

func dnsReport(_ r: DnsResponse) -> String {
    var lines = [L("dx_dns_query", r.name, r.type.name)]
    for x in r.results {
        lines.append("")
        lines.append("\(resolverLabel(x.resolver)) \(x.server) · \(pathText(x.path)) · \(x.rcode ?? "-") · \(formatMs(x.durationMs))")
        if let e = x.error { lines.append(describe(UIError(e))) } else if x.answers.isEmpty { lines.append(L("dx_dns_no_answers")) }
        for a in x.answers { lines.append("\(a.name)\t\(a.ttl)\t\(a.type)\t\(a.value)") }
    }
    return lines.joined(separator: "\n")
}

func pingReport(_ run: RunView) -> String {
    guard let i = run.info else { return run.error.map(describe) ?? "" }
    let s = run.summary
    var lines = ["ping \(i.target) (\(i.address)) · \(pathText(i.path)) · \(statusLabel(run.status))"]
    for r in run.replies {
        lines.append([String(r.seq), probeLabel(r.status), r.from ?? "", r.rttMs.map(formatMs) ?? "", r.ttl.map { "ttl=\($0)" } ?? ""]
            .joined(separator: "\t").trimmingCharacters(in: .whitespaces))
    }
    lines.append(L("dx_ping_report_summary", s.sent, s.received, formatLoss(s.lossPercent), formatMs(s.minMs), formatMs(s.avgMs), formatMs(s.maxMs)))
    if let e = run.error { lines.append(describe(e)) }
    return lines.joined(separator: "\n")
}

private func hopHost(_ h: TraceHop) -> String {
    guard let a = h.address else { return L("dx_trace_no_reply") }
    if let n = h.hostname, !n.isEmpty { return "\(n) (\(a))" }
    return a
}

private func probesText(_ h: TraceHop) -> String {
    h.probes.map { p in p.rttMs.map(formatMs) ?? (p.status == .timeout ? "*" : probeLabel(p.status)) }.joined(separator: "  ")
}

private func traceSummary(_ run: RunView) -> String {
    let n = run.hops.count
    return String.localizedStringWithFormat(L(run.hops.last?.reached == true ? "dx_trace_reached" : "dx_trace_not_reached"), n)
}

func traceReport(_ run: RunView) -> String {
    guard let i = run.info else { return run.error.map(describe) ?? "" }
    var lines = ["traceroute \(i.target) (\(i.address)) · \(pathText(i.path)) · \(statusLabel(run.status))"]
    for h in run.hops { lines.append("\(h.hop)\t\(hopHost(h))\t\(probesText(h))") }
    if run.status != .running { lines.append(traceSummary(run)) }
    if let e = run.error { lines.append(describe(e)) }
    return lines.joined(separator: "\n")
}

// MARK: - views

struct DiagnosticsView: View {
    @EnvironmentObject private var m: DiagnosticsModel

    var body: some View {
        NavigationStack {
            Form {
                Picker("", selection: $m.tool) {
                    Text(L("dx_tool_dns")).tag(DiagnosticsModel.Tool.dns)
                    Text(L("dx_tool_ping")).tag(DiagnosticsModel.Tool.ping)
                    Text(L("dx_tool_trace")).tag(DiagnosticsModel.Tool.trace)
                }
                .pickerStyle(.segmented)
                .listRowBackground(Color.clear)
                .listRowInsets(EdgeInsets())
                switch m.tool {
                case .dns: DNSSection()
                case .ping: PingSection()
                case .trace: TraceSection()
                }
            }
            .navigationTitle(L("nav_diagnostics"))
            .scrollDismissesKeyboard(.interactively)
        }
    }
}

private struct RouteRow: View {
    @Binding var route: Route
    var body: some View {
        Picker(L("dx_route"), selection: $route) {
            Text(L("dx_route_auto")).tag(Route.auto)
            Text(L("dx_route_tunnel")).tag(Route.tunnel)
            Text(L("dx_route_local")).tag(Route.local)
        }
    }
}

private struct TargetRow: View {
    let title: String
    @Binding var text: String
    var body: some View {
        TextField(title, text: $text)
            .textInputAutocapitalization(.never).autocorrectionDisabled().keyboardType(.URL)
    }
}

private struct NumberRow: View {
    let title: String
    @Binding var text: String
    let range: ClosedRange<Int>
    var unit: String?
    var body: some View {
        let ok = Int(text.trimmingCharacters(in: .whitespaces)).map(range.contains) ?? false
        LabeledContent(title) {
            HStack(spacing: 4) {
                TextField("", text: $text).keyboardType(.numberPad).multilineTextAlignment(.trailing)
                    .foregroundStyle(ok ? Color.primary : Color.red)
                if let unit { Text(unit).foregroundStyle(.secondary) }
            }
        }
    }
}

private struct CopyButton: View {
    let text: () -> String
    @State private var copied = false
    var body: some View {
        Button {
            UIPasteboard.general.string = text()
            copied = true
        } label: {
            Label(L("dx_copy"), systemImage: "doc.on.doc")
        }
        .alert(L("dx_copied"), isPresented: $copied) { Button("OK", role: .cancel) {} }
    }
}

private struct PathBadge: View {
    let path: DiagPath?
    var body: some View {
        HStack(spacing: 4) {
            Image(systemName: path?.kind == .tunnel ? "lock.shield" : "network")
            Text(pathText(path))
            if path?.forced == true { Text("· " + L("dx_path_forced")) }
        }
        .font(.caption)
        .foregroundStyle(path?.kind == .tunnel ? Color.green : Color.secondary)
    }
}

private struct DNSSection: View {
    @EnvironmentObject private var m: DiagnosticsModel
    var body: some View {
        Section {
            TargetRow(title: L("dx_target_dns"), text: $m.dnsTarget)
            Picker(L("dx_dns_type"), selection: $m.dnsType) {
                Text(L("dx_dns_type_auto")).tag(DnsType?.none)
                ForEach(DnsType.allCases, id: \.self) { Text($0.name).tag(DnsType?.some($0)) }
            }
            Picker(L("dx_dns_resolver"), selection: $m.resolver) {
                Text(L("dx_resolver_system")).tag(ResolverChoice.system)
                Text(L("dx_resolver_tunnel")).tag(ResolverChoice.tunnel)
                Text(L("dx_resolver_custom")).tag(ResolverChoice.custom)
                Text(L("dx_resolver_compare")).tag(ResolverChoice.compare)
            }
            if m.resolver == .custom {
                TextField(L("dx_dns_server"), text: $m.customServer).keyboardType(.numbersAndPunctuation).autocorrectionDisabled()
            }
            RouteRow(route: $m.dnsRoute)
            Button(m.dnsBusy ? L("dx_status_running") : L("dx_run")) { m.runDNS() }
                .disabled(m.dnsBusy || m.dnsTarget.trimmingCharacters(in: .whitespaces).isEmpty)
            ErrorText(error: m.dnsError)
        }
        if let r = m.dnsResult {
            ForEach(Array(r.results.enumerated()), id: \.offset) { _, x in
                Section {
                    HStack {
                        Text("\(resolverLabel(x.resolver)) \(x.server)").font(.subheadline.bold())
                        Spacer()
                        Text("\(x.rcode ?? "-") · \(formatMs(x.durationMs))").font(.caption.monospaced()).foregroundStyle(.secondary)
                    }
                    PathBadge(path: x.path)
                    if let e = x.error {
                        Text(describe(UIError(e))).foregroundStyle(.red).font(.callout)
                    } else if x.answers.isEmpty {
                        Text(L("dx_dns_no_answers")).foregroundStyle(.secondary)
                    }
                    ForEach(Array(x.answers.enumerated()), id: \.offset) { _, a in
                        VStack(alignment: .leading, spacing: 2) {
                            Text(a.value).font(.callout.monospaced()).textSelection(.enabled)
                            Text("\(a.type) · TTL \(a.ttl) · \(a.name)").font(.caption).foregroundStyle(.secondary)
                        }
                    }
                }
            }
            Section { CopyButton { dnsReport(r) } }
        }
    }
}

private struct RunHeader: View {
    let run: RunView
    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            HStack {
                Text(run.info.map(runTitle) ?? "…").font(.subheadline.bold()).lineLimit(1)
                Spacer()
                if run.status == .running { ProgressView() }
                Text(statusLabel(run.status)).font(.caption).foregroundStyle(run.status == .failed ? .red : .secondary)
            }
            if let i = run.info { PathBadge(path: i.path) }
            ErrorText(error: run.error)
        }
    }
}

private struct PingSection: View {
    @EnvironmentObject private var m: DiagnosticsModel
    var body: some View {
        let running = m.ping?.status == .running
        Section {
            TargetRow(title: L("dx_target_host"), text: $m.pingTarget)
            Toggle(L("dx_ping_continuous"), isOn: $m.continuous)
            if !m.continuous { NumberRow(title: L("dx_ping_count"), text: $m.count, range: 1...Limits.pingMaxCount) }
            NumberRow(title: L("dx_ping_interval"), text: $m.interval, range: Limits.pingMinIntervalMs...Limits.pingMaxIntervalMs, unit: "ms")
            NumberRow(title: L("dx_ping_size"), text: $m.size, range: 0...Limits.pingMaxSize, unit: "B")
            NumberRow(title: L("dx_ping_timeout"), text: $m.timeout, range: Limits.pingMinTimeoutMs...Limits.pingMaxTimeoutMs, unit: "ms")
            RouteRow(route: $m.pingRoute)
            if running {
                Button(L("dx_stop"), role: .destructive) { m.stopPing() }
            } else {
                Button(L("dx_run")) { m.runPing() }
                    .disabled(m.pingValues == nil || m.pingTarget.trimmingCharacters(in: .whitespaces).isEmpty)
            }
        }
        if let run = m.ping {
            Section {
                RunHeader(run: run)
                let s = run.summary
                HStack {
                    stat(L("dx_ping_sent_received"), "\(s.sent) / \(s.received)")
                    stat(L("dx_ping_loss"), formatLoss(s.lossPercent) + "%")
                    stat(L("dx_ping_min_avg_max"), "\(formatMs(s.minMs)) / \(formatMs(s.avgMs)) / \(formatMs(s.maxMs))")
                }
                ForEach(run.replies.suffix(200), id: \.seq) { r in
                    HStack {
                        Text("#\(r.seq)").font(.caption.monospaced()).foregroundStyle(.secondary).frame(width: 44, alignment: .leading)
                        Text(probeLabel(r.status)).font(.callout).foregroundStyle(r.status == .reply ? Color.primary : Color.orange)
                        Spacer()
                        Text([r.rttMs.map(formatMs), r.ttl.map { "ttl=\($0)" }].compactMap { $0 }.joined(separator: " · "))
                            .font(.caption.monospaced()).foregroundStyle(.secondary)
                    }
                }
            }
            if run.status != .running, run.info != nil { Section { CopyButton { pingReport(run) } } }
        }
    }

    private func stat(_ label: String, _ value: String) -> some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(label).font(.caption2).foregroundStyle(.secondary)
            Text(value).font(.caption.monospacedDigit()).lineLimit(1).minimumScaleFactor(0.7)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }
}

private struct TraceSection: View {
    @EnvironmentObject private var m: DiagnosticsModel
    var body: some View {
        let running = m.trace?.status == .running
        Section {
            TargetRow(title: L("dx_target_host"), text: $m.traceTarget)
            NumberRow(title: L("dx_trace_max_hops"), text: $m.maxHops, range: 1...Limits.traceMaxHops)
            Toggle(L("dx_trace_resolve"), isOn: $m.resolveNames)
            RouteRow(route: $m.traceRoute)
            if running {
                Button(L("dx_stop"), role: .destructive) { m.stopTrace() }
            } else {
                Button(L("dx_run")) { m.runTrace() }
                    .disabled(m.traceValues == nil || m.traceTarget.trimmingCharacters(in: .whitespaces).isEmpty)
            }
        }
        if let run = m.trace {
            Section {
                RunHeader(run: run)
                if running { Text(L("dx_trace_progress", run.hops.count + 1)).font(.caption).foregroundStyle(.secondary) }
                ForEach(run.hops, id: \.hop) { h in
                    HStack(alignment: .top) {
                        Text("\(h.hop)").font(.caption.monospaced()).foregroundStyle(.secondary).frame(width: 28, alignment: .leading)
                        VStack(alignment: .leading, spacing: 2) {
                            Text(hopHost(h)).font(.callout.monospaced()).textSelection(.enabled)
                            Text(probesText(h)).font(.caption.monospaced()).foregroundStyle(.secondary)
                        }
                        Spacer()
                        if h.reached { Image(systemName: "flag.checkered").foregroundStyle(.green) }
                    }
                }
                if run.status != .running { Text(traceSummary(run)).font(.caption).foregroundStyle(.secondary) }
            }
            if run.status != .running, run.info != nil { Section { CopyButton { traceReport(run) } } }
        }
    }
}
