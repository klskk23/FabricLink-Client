import Foundation

/// The client API as the app uses it (ClientAPI, a fake in tests).
public protocol ProfilesAPI: Sendable {
    func fetchProfiles(base: String, enterprise: String) async throws -> Profiles
    func fetchWithFallback(base: String, previous: String?, enterprise: String) async throws -> Profiles
}

extension ClientAPI: ProfilesAPI {}

/// The tunnel as the app sees it: the system VPN configuration and the
/// extension (VPNController in the app, a fake in tests).
@MainActor
public protocol TunnelControl: AnyObject {
    var status: TunnelStatus { get }
    /// Called on every status change.
    var onStatus: ((TunnelStatus) -> Void)? { get set }
    /// Saves `config` as the VPN configuration and starts the tunnel.
    func connect(_ config: TunnelConfig, autoConnect: Bool) async throws
    /// Stops the tunnel and turns automatic connection off.
    func disconnect() async
    /// Turns on-demand connection on or off for the saved configuration.
    func setAutoConnect(_ on: Bool, config: TunnelConfig?) async throws
    /// Updates an existing VPN configuration (e.g. after a refresh) without connecting.
    func update(_ config: TunnelConfig) async
    /// Removes the VPN configuration from the system.
    func remove() async
}

/// A node as shown in the list (no config).
public struct NodeItem: Equatable, Identifiable, Sendable {
    public let id: String
    public let name: String
}

/// One point of the rate chart (bytes per second).
public struct RateSample: Equatable, Sendable {
    public let rx: Int64
    public let tx: Int64
}

/// Everything the UI shows.
public struct AppState: Equatable, Sendable {
    public var onboarded = false
    public var enterprise: String?
    public var username: String?
    public var nodes: [NodeItem] = []
    public var selectedNode: String?
    /// Unix seconds of the last successful refresh.
    public var lastRefresh: Int64?
    public var refreshing = false
    public var refreshError: AppError?
    public var autoConnect = false
    public var status = TunnelStatus()

    public var selected: NodeItem? { nodes.first { $0.id == selectedNode } }
}

public let chartSeconds = 60

/// The app state and its operations: onboarding, node refresh (with server
/// migration), selection, connect, account changes. Same behaviour as the
/// Android app's AppRepository. Operations throw AppError.
@MainActor
public final class AppModel: ObservableObject {
    @Published public private(set) var state = AppState()
    /// Rates of the last `chartSeconds` seconds while the tunnel is up, oldest first.
    @Published public private(set) var samples: [RateSample] = []

    private let api: ProfilesAPI
    private let store: SettingsStore
    private let credentials: CredentialStore
    private let tunnel: TunnelControl
    private let defaultServer: String
    private let clock: () -> Int64
    private let sampleInterval: TimeInterval
    /// Another device of the account connected to a node (by id), or nil;
    /// asked only when the enterprise takes usage reports.
    private let otherDevice: (UsageTarget, String) async -> String?
    private var settings: Settings
    private var pending: (code: String, server: String, profiles: Profiles)?
    private var refreshing = false
    private var refreshError: AppError?
    private var sampler: Task<Void, Never>?

    public init(api: ProfilesAPI, store: SettingsStore, credentials: CredentialStore, tunnel: TunnelControl,
                defaultServer: String, clock: @escaping () -> Int64 = nowMillis, sampleInterval: TimeInterval = 1,
                otherDevice: @escaping (UsageTarget, String) async -> String? = { _, _ in nil }) {
        self.api = api
        self.store = store
        self.credentials = credentials
        self.tunnel = tunnel
        self.defaultServer = defaultServer
        self.clock = clock
        self.sampleInterval = sampleInterval
        self.otherDevice = otherDevice
        settings = store.load()
        tunnel.onStatus = { [weak self] _ in self?.statusChanged() }
        publish()
    }

    /// The settings currently in use (for the tunnel extension and tests).
    public var current: Settings { settings }

    private func publish() {
        let s = settings
        state = AppState(onboarded: s.onboarded, enterprise: s.enterprise, username: s.username,
                         nodes: s.nodes.map { NodeItem(id: $0.id, name: $0.name) }, selectedNode: s.selectedNode,
                         lastRefresh: s.lastRefresh, refreshing: refreshing, refreshError: refreshError,
                         autoConnect: s.autoConnect, status: tunnel.status)
    }

    private func statusChanged() {
        let up = [.connected, .reconnecting].contains(tunnel.status.state)
        if up && sampler == nil {
            samples = []
            sampler = Task { [weak self, sampleInterval] in
                while !Task.isCancelled {
                    try? await Task.sleep(nanoseconds: UInt64(sampleInterval * 1e9))
                    guard let self, !Task.isCancelled else { return }
                    let st = self.tunnel.status
                    self.samples = Array((self.samples + [RateSample(rx: st.rxRate, tx: st.txRate)]).suffix(chartSeconds))
                }
            }
        } else if !up, let t = sampler {
            t.cancel()
            sampler = nil
            samples = []
        }
        // Automatic connection would retry a failure that retrying cannot fix.
        if tunnel.status.state == .failed, settings.autoConnect,
           let code = tunnel.status.error?.code, Self.permanentFailures.contains(code) {
            Task { try? await self.setAutoConnect(false) }
        }
        publish()
    }

    static let permanentFailures: Set<String> = ["auth_failed", "unsupported_auth", "in_use_elsewhere", "profile_rejected", "openvpn_options", "no_credentials"]

    private func serverOf(_ s: Settings) -> String { s.server ?? defaultServer }

    /// Saves `s` and makes it current.
    private func commit(_ s: Settings) throws {
        do {
            try store.save(s)
        } catch {
            throw AppError("storage", "\(error)")
        }
        settings = s
        publish()
    }

    private func requireAccount() throws -> (String, String) {
        guard let e = settings.enterprise, let u = settings.username else { throw AppError("not_onboarded", "sign in first") }
        return (e, u)
    }

    private static func appError(_ e: Error) -> AppError {
        (e as? AppError) ?? AppError("internal", "\(e)")
    }

    /// Refreshes the node list now and then every `every` seconds while the app runs.
    public func startAutoRefresh(every: TimeInterval = 30 * 60) -> Task<Void, Never> {
        Task { [weak self] in
            while !Task.isCancelled {
                if let self, self.settings.onboarded { try? await self.refresh() }
                try? await Task.sleep(nanoseconds: UInt64(every * 1e9))
            }
        }
    }

    /// Onboarding step 1: checks the enterprise code and keeps its nodes; returns the node count.
    @discardableResult
    public func onboardEnterprise(_ code: String) async throws -> Int {
        let c = code.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !c.isEmpty else { throw AppError("invalid_enterprise", "enter an enterprise code") }
        let server = serverOf(settings)
        do {
            let p = try await api.fetchProfiles(base: server, enterprise: c)
            pending = (c, server, p)
            return p.nodes.count
        } catch {
            throw Self.appError(error)
        }
    }

    /// Onboarding step 2: saves the account and finishes.
    public func onboardCredentials(username: String, password: String) async throws {
        let user = username.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !user.isEmpty, !password.isEmpty else { throw AppError("invalid_credentials", "enter the username and password") }
        guard let (code, server, profiles) = pending else { throw AppError("not_onboarded", "enter the enterprise code first") }
        do {
            try credentials.save(enterprise: code, username: user, password: password)
        } catch {
            throw Self.appError(error)
        }
        var s = Settings(server: server)
        s.enterprise = code
        s.username = user
        s = s.applying(profiles, now: clock() / 1000)
        if let m = profiles.migrationBaseURL { s = s.migrating(to: m) }
        try commit(s)
        pending = nil
        refreshError = nil
        publish()
    }

    public func refresh() async throws {
        let s0 = settings
        guard let ent = s0.enterprise else { throw AppError("not_onboarded", "no enterprise") }
        refreshing = true
        publish()
        defer {
            refreshing = false
            publish()
        }
        do {
            let p = try await api.fetchWithFallback(base: serverOf(s0), previous: s0.previousServer, enterprise: ent)
            let cur = settings
            guard cur.enterprise == ent else { return } // signed out meanwhile
            var s = cur.applying(p, now: clock() / 1000)
            if s.server == nil { s.server = serverOf(cur) }
            if let m = p.migrationBaseURL { s = s.migrating(to: m) }
            try commit(s)
            refreshError = nil
            await syncTunnelConfig()
        } catch {
            let e = Self.appError(error)
            if settings.enterprise == ent { refreshError = e }
            throw e
        }
    }

    public func selectNode(_ id: String) async throws {
        guard settings.nodes.contains(where: { $0.id == id }) else { throw AppError("no_node", "unknown node") }
        if settings.selectedNode != id {
            var s = settings
            s.selectedNode = id
            try commit(s)
            await syncTunnelConfig()
        }
    }

    /// The configuration for the selected node with the saved account, or nil.
    private func selectedConfig() -> TunnelConfig? {
        let s = settings
        guard let ent = s.enterprise, let user = s.username,
              let n = s.nodes.first(where: { $0.id == s.selectedNode }) else { return nil }
        return TunnelConfig(profile: n.config, node: Node(id: n.id, name: n.name), username: user,
                            passwordAccount: passwordAccount(enterprise: ent, username: user), usage: usageTarget)
    }

    /// Where usage is reported, when the enterprise takes reports.
    private var usageTarget: UsageTarget? {
        let s = settings
        guard s.telemetry, let ent = s.enterprise, let user = s.username else { return nil }
        return UsageTarget(server: serverOf(s), enterprise: ent, username: user)
    }

    /// Keeps the system's saved configuration (used by automatic connection) on the selected node.
    private func syncTunnelConfig() async {
        if let c = selectedConfig() { await tunnel.update(c) }
    }

    /// Connects `nodeId` (default: the selected node). Unless `force`, fails
    /// with in_use_elsewhere when another device of the account is on the node.
    public func connect(_ nodeId: String? = nil, force: Bool = false) async throws {
        let (ent, user) = try requireAccount()
        guard let id = nodeId ?? settings.selectedNode else { throw AppError("no_node", "no node selected") }
        guard let node = settings.nodes.first(where: { $0.id == id }) else { throw AppError("no_node", "unknown node") }
        if settings.selectedNode != id {
            var s = settings
            s.selectedNode = id
            try commit(s)
        }
        let password: String
        do {
            password = try credentials.load(enterprise: ent, username: user)
        } catch {
            throw Self.appError(error)
        }
        if let e = validate(ConnectRequest(profile: node.config, username: user, password: password, node: Node(id: node.id, name: node.name))) {
            throw AppError(e.code, e.message)
        }
        if !force, let t = usageTarget, let other = await otherDevice(t, node.id) {
            throw AppError("in_use_elsewhere", "the account is connected to this node on another device", detail: other)
        }
        guard let config = selectedConfig() else { throw AppError("no_node", "no node selected") }
        do {
            try await tunnel.connect(config, autoConnect: settings.autoConnect)
        } catch {
            throw Self.appError(error)
        }
    }

    /// Disconnects; automatic connection is turned off too, or the system would reconnect.
    public func disconnect() async {
        await tunnel.disconnect()
        if settings.autoConnect {
            var s = settings
            s.autoConnect = false
            try? commit(s)
        }
    }

    public func setAutoConnect(_ on: Bool) async throws {
        do {
            try await tunnel.setAutoConnect(on, config: selectedConfig())
        } catch {
            throw Self.appError(error)
        }
        var s = settings
        s.autoConnect = on
        try commit(s)
    }

    public func updatePassword(_ password: String) async throws {
        guard !password.isEmpty else { throw AppError("invalid_credentials", "enter the password") }
        let (ent, user) = try requireAccount()
        do {
            try credentials.save(enterprise: ent, username: user, password: password)
        } catch {
            throw Self.appError(error)
        }
    }

    private var tunnelActive: Bool { [.connecting, .connected, .reconnecting].contains(tunnel.status.state) }

    public func switchAccount(username: String, password: String) async throws {
        let user = username.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !user.isEmpty, !password.isEmpty else { throw AppError("invalid_credentials", "enter the username and password") }
        let (ent, old) = try requireAccount()
        // The running session still uses the old account.
        let reconnect = tunnelActive
        if reconnect { await tunnel.disconnect() }
        do {
            try credentials.save(enterprise: ent, username: user, password: password)
        } catch {
            throw Self.appError(error)
        }
        if old != user { credentials.delete(enterprise: ent, username: old) }
        var s = settings
        s.username = user
        try commit(s)
        await syncTunnelConfig()
        if reconnect { try await connect(nil) }
    }

    public func logout() async {
        if tunnel.status.state != .idle && tunnel.status.state != .failed { await tunnel.disconnect() }
        await tunnel.remove()
        let s = settings
        if let e = s.enterprise, let u = s.username { credentials.delete(enterprise: e, username: u) }
        // Keep a migrated server address: it applies to every enterprise.
        try? commit(Settings(server: s.server))
        pending = nil
        refreshError = nil
        publish()
    }
}
