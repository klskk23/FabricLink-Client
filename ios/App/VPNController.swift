import FabricLinkKit
import Foundation
import NetworkExtension

/// The system VPN configuration (NETunnelProviderManager) and the running
/// extension, as TunnelControl for the app model. The status combines the
/// system's connection status with the extension's own (polled once a
/// second while it runs); a failure is read back from the last disconnect error.
@MainActor
final class VPNController: TunnelControl {
    static let providerBundle = "com.fancywan.fabriclink.tunnel"

    private(set) var status = TunnelStatus() {
        didSet { if status != oldValue { onStatus?(status) } }
    }
    var onStatus: ((TunnelStatus) -> Void)?
    /// The last log lines of a session that ended with an error.
    var onFailureLog: ((ProviderLogs) -> Void)?

    /// The extension is running (status and logs can be asked for).
    var running: Bool { ![.invalid, .disconnected].contains(system) }

    private var manager: NETunnelProviderManager?
    private var observer: NSObjectProtocol?
    private var poller: Timer?
    private var lastSystem: NEVPNStatus = .invalid
    /// The user asked to stop: the disconnect is not a failure.
    private var stopping = false
    /// The extension's last status of this session.
    private var provider: TunnelStatus?
    /// The failure that ended the last session (until the next connect).
    private var failure: TunnelError?
    private var failedNode: Node?
    /// Changes with each session: status replies of an earlier one are dropped.
    private var generation = 0
    private var loading: Task<Void, Never>?
    private let marker = FailureMarker(store: Keychain(accessGroup: AppInfo.keychainGroup))

    init() {
        observer = NotificationCenter.default.addObserver(forName: .NEVPNStatusDidChange, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { self?.systemChanged() }
        }
        poller = Timer.scheduledTimer(withTimeInterval: 1, repeats: true) { [weak self] _ in
            MainActor.assumeIsolated { self?.poll() }
        }
        loading = Task { await load() }
    }

    /// Every change to the configuration waits for the saved one to be loaded (no duplicate).
    private func loaded() async { await loading?.value }

    private func load() async {
        let all = (try? await NETunnelProviderManager.loadAllFromPreferences()) ?? []
        manager = all.first { ($0.protocolConfiguration as? NETunnelProviderProtocol)?.providerBundleIdentifier == Self.providerBundle }
        systemChanged()
    }

    private var system: NEVPNStatus { manager?.connection.status ?? .invalid }
    private var session: NETunnelProviderSession? { manager?.connection as? NETunnelProviderSession }

    private func systemChanged() {
        let now = system
        let was = lastSystem
        lastSystem = now
        let active: [NEVPNStatus] = [.connecting, .connected, .reasserting, .disconnecting]
        if (now == .disconnected || now == .invalid) && active.contains(was) {
            if !stopping { readFailure() }
            stopping = false
            provider = nil
            generation += 1
        }
        // A new session (also one the system started on demand) replaces an old failure.
        if (now == .connecting || now == .connected) && (was == .disconnected || was == .invalid) {
            failure = nil
            failedNode = nil
        }
        recompute()
        poll()
    }

    /// Why the extension stopped, when it stopped with a FabricLink error.
    private func readFailure() {
        guard let c = manager?.connection else { return }
        c.fetchLastDisconnectError { [weak self] error in
            let e = TunnelError(nsError: error)
            let log = TunnelError.log(of: error)
            Task { @MainActor in
                guard let self, let e else { return }
                if let log { self.onFailureLog?(log) }
                self.failure = e
                self.recompute()
            }
        }
        failedNode = provider?.node ?? configuredNode
    }

    private var configuredNode: Node? {
        TunnelConfig(providerConfiguration: (manager?.protocolConfiguration as? NETunnelProviderProtocol)?.providerConfiguration)?.node
    }

    private func recompute() {
        var st: TunnelStatus
        switch system {
        case .connecting:
            st = provider ?? TunnelStatus(state: .connecting, node: configuredNode)
            if st.state == .idle { st.state = .connecting }
        case .connected:
            st = provider ?? TunnelStatus(state: .connected, node: configuredNode)
        case .reasserting:
            st = provider ?? TunnelStatus(state: .reconnecting, node: configuredNode)
            st.state = .reconnecting
        case .disconnecting:
            st = provider ?? TunnelStatus(node: configuredNode)
            st.state = .disconnecting
            st.rxRate = 0
            st.txRate = 0
        default:
            if let f = failure {
                st = TunnelStatus(state: .failed, node: failedNode)
                st.error = f
            } else {
                st = TunnelStatus()
            }
        }
        if st.state != status.state || st.since == 0 { st.since = st.state == status.state ? status.since : nowMillis() }
        status = st
    }

    private func poll() {
        guard let session, [.connecting, .connected, .reasserting, .disconnecting].contains(system),
              let msg = try? JSONEncoder().encode(ProviderRequest.status) else { return }
        let gen = generation
        try? session.sendProviderMessage(msg) { [weak self] data in
            let st = data.flatMap { try? JSONDecoder().decode(TunnelStatus.self, from: $0) }
            Task { @MainActor in
                guard let self, let st, gen == self.generation else { return }
                self.provider = st
                self.recompute()
            }
        }
    }

    /// Sends a request to the running extension; nil when it is not running.
    func request(_ r: ProviderRequest) async -> Data? {
        guard let session, system != .invalid, system != .disconnected, let msg = try? JSONEncoder().encode(r) else { return nil }
        return await withCheckedContinuation { cont in
            do {
                try session.sendProviderMessage(msg) { cont.resume(returning: $0) }
            } catch {
                cont.resume(returning: nil)
            }
        }
    }

    // MARK: TunnelControl

    private func configure(_ m: NETunnelProviderManager, _ config: TunnelConfig) throws {
        let proto = (m.protocolConfiguration as? NETunnelProviderProtocol) ?? NETunnelProviderProtocol()
        proto.providerBundleIdentifier = Self.providerBundle
        proto.serverAddress = config.node.name
        proto.providerConfiguration = try config.providerConfiguration()
        proto.disconnectOnSleep = false
        m.protocolConfiguration = proto
        m.localizedDescription = "FabricLink"
        m.isEnabled = true
    }

    private func setOnDemand(_ m: NETunnelProviderManager, _ on: Bool) {
        let rule = NEOnDemandRuleConnect()
        rule.interfaceTypeMatch = .any
        m.onDemandRules = [rule]
        m.isOnDemandEnabled = on
    }

    private func save(_ m: NETunnelProviderManager) async throws {
        do {
            try await m.saveToPreferences()
            try await m.loadFromPreferences()
        } catch {
            let ns = error as NSError
            if ns.domain == NEVPNErrorDomain, ns.code == NEVPNError.configurationReadWriteFailed.rawValue {
                throw AppError("vpn_permission", "the VPN configuration was not allowed")
            }
            throw AppError("internal", error.localizedDescription)
        }
        manager = m
    }

    func connect(_ config: TunnelConfig, autoConnect: Bool) async throws {
        await loaded()
        // Connecting from the app tries again after a permanent failure.
        marker.clear()
        let m = manager ?? NETunnelProviderManager()
        try configure(m, config)
        setOnDemand(m, autoConnect)
        try await save(m)
        failure = nil
        failedNode = nil
        provider = nil
        stopping = false
        generation += 1
        do {
            try m.connection.startVPNTunnel()
        } catch {
            throw AppError("openvpn_error", error.localizedDescription)
        }
        status = TunnelStatus(state: .connecting, node: config.node, since: nowMillis())
    }

    func disconnect() async {
        await loaded()
        guard let m = manager else { return }
        if m.isOnDemandEnabled {
            m.isOnDemandEnabled = false
            try? await save(m)
        }
        failure = nil
        if system == .disconnected || system == .invalid {
            recompute()
            return
        }
        stopping = true
        m.connection.stopVPNTunnel()
        // Wait (up to 20 s) until the system reports the tunnel down.
        for _ in 0..<200 where system != .disconnected && system != .invalid {
            try? await Task.sleep(nanoseconds: 100_000_000)
        }
        systemChanged()
    }

    func setAutoConnect(_ on: Bool, config: TunnelConfig?) async throws {
        await loaded()
        if on { marker.clear() }
        let m: NETunnelProviderManager
        if let cur = manager {
            m = cur
            if let config { try configure(m, config) }
        } else {
            guard on, let config else { return }
            m = NETunnelProviderManager()
            try configure(m, config)
        }
        setOnDemand(m, on)
        try await save(m)
    }

    func update(_ config: TunnelConfig) async {
        await loaded()
        guard let m = manager, configuredConfig != config else { return }
        try? configure(m, config)
        try? await save(m)
    }

    private var configuredConfig: TunnelConfig? {
        TunnelConfig(providerConfiguration: (manager?.protocolConfiguration as? NETunnelProviderProtocol)?.providerConfiguration)
    }

    func remove() async {
        await loaded()
        marker.clear()
        try? await manager?.removeFromPreferences()
        manager = nil
        failure = nil
        recompute()
    }
}
