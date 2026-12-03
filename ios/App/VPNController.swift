import FabricLinkKit
import Foundation
import NetworkExtension

/// Owns the app's VPN configuration and follows the extension's status.
@MainActor
final class VPNController: ObservableObject {
    @Published private(set) var status = TunnelStatus()
    @Published private(set) var system: NEVPNStatus = .invalid
    @Published private(set) var logs: [LogBuffer.Entry] = []
    @Published var error: String?

    private var manager: NETunnelProviderManager?
    private var timer: Timer?
    private var observer: NSObjectProtocol?
    private let keychain = Keychain(accessGroup: AppInfo.keychainGroup)
    static let passwordAccount = "vpn-password"

    init() {
        Task { await load() }
        observer = NotificationCenter.default.addObserver(forName: .NEVPNStatusDidChange, object: nil, queue: .main) { [weak self] _ in
            Task { @MainActor in self?.refresh() }
        }
        timer = Timer.scheduledTimer(withTimeInterval: 1, repeats: true) { [weak self] _ in
            Task { @MainActor in self?.poll() }
        }
    }

    private func load() async {
        let all = (try? await NETunnelProviderManager.loadAllFromPreferences()) ?? []
        manager = all.first
        refresh()
    }

    private func refresh() {
        system = manager?.connection.status ?? .invalid
    }

    func connect(profile: String, node: Node, username: String, password: String) async {
        error = nil
        do {
            try keychain.set(password, for: Self.passwordAccount)
            let m = manager ?? NETunnelProviderManager()
            let proto = NETunnelProviderProtocol()
            proto.providerBundleIdentifier = "com.fancywan.fabriclink.tunnel"
            proto.serverAddress = node.name
            proto.providerConfiguration = try TunnelConfig(profile: profile, node: node, username: username,
                                                           passwordAccount: Self.passwordAccount).providerConfiguration()
            m.protocolConfiguration = proto
            m.localizedDescription = "FabricLink"
            m.isEnabled = true
            try await m.saveToPreferences()
            try await m.loadFromPreferences()
            manager = m
            logs = []
            try m.connection.startVPNTunnel()
        } catch {
            self.error = "\(error)"
        }
        refresh()
    }

    func disconnect() {
        manager?.connection.stopVPNTunnel()
    }

    private func poll() {
        refresh()
        guard let session = manager?.connection as? NETunnelProviderSession,
              system != .invalid, system != .disconnected else { return }
        send(session, .status) { [weak self] data in
            guard let data, let st = try? JSONDecoder().decode(TunnelStatus.self, from: data) else { return }
            self?.status = st
        }
        send(session, .logs(after: logs.last?.seq ?? 0)) { [weak self] data in
            guard let self, let data, let l = try? JSONDecoder().decode(ProviderLogs.self, from: data) else { return }
            self.logs.append(contentsOf: l.entries)
            if self.logs.count > 300 { self.logs.removeFirst(self.logs.count - 300) }
        }
    }

    private func send(_ s: NETunnelProviderSession, _ r: ProviderRequest, _ done: @escaping @MainActor (Data?) -> Void) {
        guard let msg = try? JSONEncoder().encode(r) else { return }
        try? s.sendProviderMessage(msg) { data in
            Task { @MainActor in done(data) }
        }
    }
}
