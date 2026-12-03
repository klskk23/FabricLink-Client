import FabricLinkKit
import NetworkExtension
import SwiftUI

/// Minimal S1 screen: enterprise code → node → credentials → connect.
struct ContentView: View {
    @EnvironmentObject private var vpn: VPNController
    @State private var server = AppInfo.defaultServer ?? "https://"
    @State private var enterprise = ""
    @State private var nodes: [ProfileNode] = []
    @State private var selected: String?
    @State private var username = ""
    @State private var password = ""
    @State private var fetchError: String?
    @State private var busy = false

    var body: some View {
        NavigationStack {
            Form {
                Section("企业") {
                    TextField("服务器", text: $server).textInputAutocapitalization(.never).autocorrectionDisabled()
                    TextField("企业号", text: $enterprise).textInputAutocapitalization(.never).autocorrectionDisabled()
                    Button("获取节点") { Task { await fetch() } }.disabled(busy || enterprise.isEmpty)
                    if let fetchError { Text(fetchError).foregroundStyle(.red) }
                }
                if !nodes.isEmpty {
                    Section("节点") {
                        Picker("节点", selection: $selected) {
                            ForEach(nodes, id: \.id) { Text($0.name).tag(Optional($0.id)) }
                        }
                    }
                    Section("账号") {
                        TextField("用户名", text: $username).textInputAutocapitalization(.never).autocorrectionDisabled()
                        SecureField("密码", text: $password)
                    }
                }
                Section("连接") {
                    LabeledContent("系统", value: "\(vpn.system.rawValue)")
                    LabeledContent("状态", value: vpn.status.state.rawValue)
                    if let ip = vpn.status.tunnelIp { LabeledContent("隧道 IP", value: ip) }
                    LabeledContent("速率", value: "↓\(vpn.status.rxRate) ↑\(vpn.status.txRate) B/s")
                    if let e = vpn.status.error { Text("\(e.code): \(e.message)").foregroundStyle(.red) }
                    if let e = vpn.error { Text(e).foregroundStyle(.red) }
                    if vpn.system == .connected || vpn.system == .connecting || vpn.system == .reasserting {
                        Button("断开", role: .destructive) { vpn.disconnect() }
                    } else {
                        Button("连接") { Task { await connect() } }.disabled(selectedNode == nil || username.isEmpty)
                    }
                }
                Section("日志") {
                    ForEach(vpn.logs.suffix(80), id: \.seq) { Text($0.line).font(.caption2.monospaced()) }
                }
            }
            .navigationTitle("FabricLink")
        }
    }

    private var selectedNode: ProfileNode? { nodes.first { $0.id == selected } }

    private func fetch() async {
        busy = true
        defer { busy = false }
        fetchError = nil
        do {
            let p = try await ClientAPI().fetchProfiles(base: server, enterprise: enterprise)
            nodes = p.nodes
            selected = p.nodes.first?.id
        } catch let e as AppError {
            fetchError = "\(e.code): \(e.message)"
        } catch {
            fetchError = "\(error)"
        }
    }

    private func connect() async {
        guard let n = selectedNode else { return }
        await vpn.connect(profile: n.config, node: Node(id: n.id, name: n.name), username: username, password: password)
    }
}
