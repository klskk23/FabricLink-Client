import Charts
import FabricLinkKit
import SwiftUI

/// Status, the main button, traffic and the server list.
struct ConnectionView: View {
    @EnvironmentObject private var model: AppModel
    @State private var busy = false
    @State private var actionError: UIError?
    @State private var conflict: (node: String, device: String)?
    @State private var askPassword = false

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(spacing: 16) {
                    StatusCard(busy: $busy, actionError: $actionError, askPassword: $askPassword, connect: connect)
                    if [.connected, .reconnecting].contains(model.state.status.state) { TrafficCard() }
                    ServersCard(connect: connect)
                }
                .padding(16)
                .frame(maxWidth: 640)
                .frame(maxWidth: .infinity)
            }
            .background(Color(.systemGroupedBackground))
            .navigationTitle(L("nav_connection"))
            .refreshable { try? await model.refresh() }
            .confirmationDialog(conflictTitle, isPresented: Binding(get: { conflict != nil }, set: { if !$0 { conflict = nil } }),
                                titleVisibility: .visible) {
                Button(L("conflict_connect_anyway")) {
                    if let c = conflict { connect(c.node, force: true) }
                    conflict = nil
                }
                Button(L("common_cancel"), role: .cancel) { conflict = nil }
            }
        }
    }

    private var conflictTitle: String {
        let d = conflict?.device ?? ""
        return L("conflict_title", d.isEmpty ? L("conflict_other_device") : d)
    }

    /// Connects `node` (nil: the selected one); asks first when another device of the account is on it.
    private func connect(_ node: String?, force: Bool = false) {
        run($busy, $actionError) {
            do {
                try await model.connect(node, force: force)
            } catch let e as AppError where e.code == "in_use_elsewhere" {
                conflict = (node ?? model.state.selectedNode ?? "", e.detail ?? "")
            }
        }
    }
}

private struct StatusCard: View {
    @EnvironmentObject private var model: AppModel
    @Binding var busy: Bool
    @Binding var actionError: UIError?
    @Binding var askPassword: Bool
    let connect: (String?, Bool) -> Void

    private var st: TunnelStatus { model.state.status }

    var body: some View {
        let failure = st.state == .failed ? st.error.map(UIError.init) : nil
        let needsPassword = failure?.code == "auth_failed" || actionError?.code == "no_credentials" || actionError?.code == "auth_failed"
        let selected = model.state.selected
        Card {
            HStack(spacing: 14) {
                ZStack {
                    RoundedRectangle(cornerRadius: 16, style: .continuous).fill(tone.opacity(0.18))
                    if [.connecting, .reconnecting, .disconnecting].contains(st.state) {
                        ProgressView().tint(tone)
                    } else {
                        Image(systemName: icon).font(.title2).foregroundStyle(tone)
                    }
                }
                .frame(width: 52, height: 52)
                VStack(alignment: .leading, spacing: 2) {
                    Text(title).font(.title3.bold()).lineLimit(1).accessibilityIdentifier("status-title")
                    let sub = st.state == .idle ? (selected?.name ?? L("home_none_selected")) : (st.node?.name ?? selected?.name ?? "")
                    if !sub.isEmpty { Text(sub).font(.subheadline).foregroundStyle(.secondary).lineLimit(1) }
                    if st.state == .reconnecting {
                        let parts = [st.attempt > 0 ? L("status_attempt", st.attempt) : nil, st.error.map { describe(UIError($0)) }].compactMap { $0 }
                        if !parts.isEmpty { Text(parts.joined(separator: " · ")).font(.caption).foregroundStyle(.secondary) }
                    }
                }
                Spacer(minLength: 0)
            }
            ErrorText(error: failure)
            primaryButton
            if [.connected, .reconnecting].contains(st.state) {
                TimelineView(.periodic(from: .now, by: 1)) { ctx in
                    HStack(spacing: 12) {
                        Detail(label: L("home_duration"), value: st.connectedAt.map { formatDuration((Int64(ctx.date.timeIntervalSince1970 * 1000) - $0) / 1000) } ?? "–")
                        Detail(label: L("home_tunnel_ip"), value: st.tunnelIp ?? "–")
                    }
                }
            }
            ErrorText(error: actionError)
            let canSwitch = [.connected, .reconnecting].contains(st.state) && selected != nil && st.node != nil && selected?.id != st.node?.id
            if canSwitch, let s = selected {
                Button(L("home_switch_to", s.name)) { connect(s.id, false) }.buttonStyle(.bordered).disabled(busy)
            }
            if needsPassword {
                if askPassword {
                    PasswordRetry(username: model.state.username ?? "", onCancel: { askPassword = false }) { pw in
                        try await model.updatePassword(pw)
                        askPassword = false
                        connect(st.node?.id, false)
                    }
                } else {
                    Button(L("home_reenter_password")) { askPassword = true }.buttonStyle(.bordered)
                }
            }
        }
    }

    @ViewBuilder private var primaryButton: some View {
        let connectable = model.state.selected != nil
        switch st.state {
        case .idle, .failed:
            Button { connect(nil, false) } label: {
                Text(st.state == .idle ? L("home_connect") : L("home_retry")).frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent).controlSize(.large).disabled(!connectable || busy)
            .accessibilityIdentifier("primary-action")
        case .connecting:
            Button { Task { await model.disconnect() } } label: { Text(L("home_cancel")).frame(maxWidth: .infinity) }
                .buttonStyle(.bordered).controlSize(.large).disabled(busy).accessibilityIdentifier("primary-action")
        case .connected, .reconnecting, .disconnecting:
            Button { Task { await model.disconnect() } } label: { Text(L("home_disconnect")).frame(maxWidth: .infinity) }
                .buttonStyle(.bordered).controlSize(.large).disabled(busy || st.state == .disconnecting)
                .accessibilityIdentifier("primary-action")
        }
    }

    private var title: String {
        switch st.state {
        case .idle: L("status_idle")
        case .connecting: L("status_connecting")
        case .connected: L("status_connected")
        case .reconnecting: L("status_reconnecting")
        case .disconnecting: L("status_disconnecting")
        case .failed: L("status_failed")
        }
    }

    private var tone: Color {
        switch st.state {
        case .connected: .green
        case .failed: .red
        case .idle: .secondary
        default: .orange
        }
    }

    private var icon: String {
        switch st.state {
        case .connected: "checkmark.shield.fill"
        case .failed: "exclamationmark.triangle.fill"
        default: "shield.slash"
        }
    }
}

private struct Detail: View {
    let label: String
    let value: String
    var body: some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(label).font(.caption).foregroundStyle(.secondary)
            Text(value).font(.body.monospacedDigit()).lineLimit(1)
        }
        .padding(.horizontal, 12).padding(.vertical, 8)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Color(.tertiarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 12, style: .continuous))
    }
}

private struct PasswordRetry: View {
    let username: String
    let onCancel: () -> Void
    let onRetry: (String) async throws -> Void
    @State private var password = ""
    @State private var busy = false
    @State private var error: UIError?

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            PasswordField(title: L("home_password_prompt", username), text: $password).textFieldStyle(.roundedBorder)
            ErrorText(error: error)
            HStack {
                Button(L("common_cancel"), action: onCancel)
                Spacer()
                Button(busy ? L("home_saving") : L("home_save_retry")) {
                    run($busy, $error) { try await onRetry(password) }
                }
                .buttonStyle(.borderedProminent).disabled(busy || password.isEmpty)
            }
        }
        .padding(12)
        .background(Color(.tertiarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 12, style: .continuous))
    }
}

private struct TrafficCard: View {
    @EnvironmentObject private var model: AppModel

    var body: some View {
        let st = model.state.status
        let samples = model.samples
        let top = niceMax(samples.map { max($0.rx, $0.tx) }.max() ?? 0)
        Card {
            HStack(spacing: 12) {
                rate(L("traffic_down"), st.rxRate, st.rxBytes, .blue)
                rate(L("traffic_up"), st.txRate, st.txBytes, .teal)
            }
            HStack {
                Text(L("traffic_chart")).font(.caption).foregroundStyle(.secondary)
                Spacer()
                Text(L("traffic_scale", formatRate(top))).font(.caption).foregroundStyle(.secondary)
            }
            Chart {
                ForEach(Array(samples.enumerated()), id: \.offset) { i, s in
                    LineMark(x: .value("t", i - samples.count), y: .value("rx", s.rx), series: .value("dir", "rx")).foregroundStyle(.blue)
                    LineMark(x: .value("t", i - samples.count), y: .value("tx", s.tx), series: .value("dir", "tx")).foregroundStyle(.teal)
                }
            }
            .chartXScale(domain: -chartSeconds...0)
            .chartYScale(domain: 0...top)
            .chartXAxis(.hidden)
            .chartYAxis(.hidden)
            .frame(height: 96)
        }
    }

    private func rate(_ label: String, _ bps: Int64, _ total: Int64, _ color: Color) -> some View {
        VStack(alignment: .leading, spacing: 2) {
            Label(label, systemImage: color == .blue ? "arrow.down" : "arrow.up").font(.caption).foregroundStyle(color)
            Text(formatRate(bps)).font(.title3.monospacedDigit().bold())
            Text(L("traffic_total", formatBytes(total))).font(.caption).foregroundStyle(.secondary)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }
}

private struct ServersCard: View {
    @EnvironmentObject private var model: AppModel
    let connect: (String?, Bool) -> Void

    var body: some View {
        let s = model.state
        Card {
            HStack {
                VStack(alignment: .leading, spacing: 2) {
                    Text(L("servers_title")).font(.headline)
                    Text(updated).font(.caption).foregroundStyle(.secondary)
                }
                Spacer()
                Text(String.localizedStringWithFormat(L("servers_count"), s.nodes.count)).font(.caption).foregroundStyle(.secondary)
                Button {
                    Task { try? await model.refresh() }
                } label: {
                    if s.refreshing { ProgressView() } else { Image(systemName: "arrow.clockwise") }
                }
                .disabled(s.refreshing)
                .accessibilityLabel(s.refreshing ? L("servers_refreshing") : L("servers_refresh"))
            }
            if let e = s.refreshError { Text(L("servers_refresh_failed", describe(UIError(e)))).font(.caption).foregroundStyle(.red) }
            if s.nodes.isEmpty {
                Text(L("servers_empty")).foregroundStyle(.secondary)
            }
            ForEach(s.nodes) { n in
                Button {
                    Task { try? await model.selectNode(n.id) }
                } label: {
                    HStack {
                        Image(systemName: n.id == s.selectedNode ? "largecircle.fill.circle" : "circle")
                            .foregroundStyle(n.id == s.selectedNode ? Color.accentColor : .secondary)
                        Text(n.name).foregroundStyle(.primary)
                        Spacer()
                        if n.id == s.status.node?.id && [.connected, .reconnecting, .connecting].contains(s.status.state) {
                            Text(L("servers_current")).font(.caption.bold()).padding(.horizontal, 8).padding(.vertical, 2)
                                .background(Color.green.opacity(0.18), in: Capsule())
                        }
                    }
                    .padding(.vertical, 6)
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityIdentifier("node-\(n.id)")
            }
        }
    }

    private var updated: String {
        guard let t = model.state.lastRefresh else { return L("servers_never") }
        let d = Date(timeIntervalSince1970: TimeInterval(t))
        if Date().timeIntervalSince(d) < 60 { return L("servers_updated_now") }
        let f = RelativeDateTimeFormatter()
        f.unitsStyle = .short
        return L("servers_updated_at", f.localizedString(for: d, relativeTo: Date()))
    }
}
