#if DEBUG
import FabricLinkKit
import Foundation

/// Simulator UI tests (launch argument -FLUITest): a fake client API and a
/// fake tunnel stand in for the server and the packet tunnel extension, which
/// cannot run in the simulator. Debug builds only; never in a release build.
enum UITestMode {
    static var on: Bool { ProcessInfo.processInfo.arguments.contains("-FLUITest") }

    @MainActor
    static func model() -> AppModel {
        // Every UI test starts before the privacy notice.
        UserDefaults.standard.removeObject(forKey: PrivacyConsent.key)
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("fl-uitest")
        try? FileManager.default.removeItem(at: dir)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        return AppModel(api: FakeAPI(), store: SettingsStore(url: dir.appendingPathComponent("settings.json")),
                        credentials: MemoryCredentials(), tunnel: FakeTunnel(),
                        defaultServer: "https://api.example.invalid", otherDevice: { _, _ in nil })
    }

    /// Enterprise DEMO with two nodes named after a made-up company (in the
    /// App Store screenshots, so not place names); any other code is not found.
    private final class FakeAPI: ProfilesAPI {
        private func node(_ id: String, _ name: String) -> ProfileNode {
            ProfileNode(id: id, name: name, type: "openvpn", config: "client\nremote \(id).example.invalid 1194\n", updatedAt: "t")
        }
        private func answer(_ ent: String) throws -> Profiles {
            guard ent == "DEMO" else { throw AppError("enterprise_not_found", "enterprise \(ent) not found") }
            let zh = Bundle.main.preferredLocalizations.first?.hasPrefix("zh") ?? false
            let nodes = zh ? [node("hq", "示例科技 总部"), node("branch", "示例科技 分公司")]
                : [node("hq", "Example Corp HQ"), node("branch", "Example Corp Branch")]
            return Profiles(enterprise: ent, nodes: nodes, migrationBaseURL: nil, telemetry: false)
        }
        func fetchProfiles(base: String, enterprise: String) async throws -> Profiles { try answer(enterprise) }
        func fetchWithFallback(base: String, previous: String?, enterprise: String) async throws -> Profiles { try answer(enterprise) }
    }

    private final class MemoryCredentials: CredentialStore, @unchecked Sendable {
        private let lock = NSLock()
        private var map: [String: String] = [:]
        func save(enterprise: String, username: String, password: String) throws { lock.withLock { map["\(enterprise)/\(username)"] = password } }
        func load(enterprise: String, username: String) throws -> String {
            guard let p = lock.withLock({ map["\(enterprise)/\(username)"] }) else { throw AppError("no_credentials", "no saved password") }
            return p
        }
        func delete(enterprise: String, username: String) { _ = lock.withLock { map.removeValue(forKey: "\(enterprise)/\(username)") } }
    }

    /// Connects after a second and counts traffic; the username "wrong" fails authentication.
    @MainActor
    private final class FakeTunnel: TunnelControl {
        var status = TunnelStatus() { didSet { onStatus?(status) } }
        var onStatus: ((TunnelStatus) -> Void)?
        private var session: Task<Void, Never>?

        func connect(_ config: TunnelConfig, autoConnect: Bool) async throws {
            session?.cancel()
            let now = Int64(Date().timeIntervalSince1970 * 1000)
            status = TunnelStatus(state: .connecting, node: config.node, since: now)
            let wrong = config.username == "wrong"
            session = Task { [weak self] in
                try? await Task.sleep(nanoseconds: 1_000_000_000)
                guard !Task.isCancelled, let self else { return }
                var s = self.status
                if wrong {
                    s.state = .failed
                    s.error = TunnelError("auth_failed", "authentication failed")
                    self.status = s
                    return
                }
                s.state = .connected
                s.connectedAt = Int64(Date().timeIntervalSince1970 * 1000)
                s.tunnelIp = "10.8.0.6"
                self.status = s
                var tick = 0.0
                while !Task.isCancelled {
                    try? await Task.sleep(nanoseconds: 1_000_000_000)
                    guard !Task.isCancelled else { return }
                    // Uneven rates, so the traffic chart (and the App Store screenshots) look like real use.
                    tick += 1
                    var t = self.status
                    t.rxRate = Int64(900_000 + 700_000 * sin(tick / 2.3) + 300_000 * sin(tick / 0.9))
                    t.txRate = Int64(160_000 + 120_000 * sin(tick / 1.7 + 1))
                    t.rxBytes += t.rxRate; t.txBytes += t.txRate
                    self.status = t
                }
            }
        }
        func disconnect() async {
            session?.cancel()
            session = nil
            status = TunnelStatus()
        }
        func setAutoConnect(_ on: Bool, config: TunnelConfig?) async throws {}
        func update(_ config: TunnelConfig) async {}
        func remove() async { await disconnect() }
    }
}
#endif
