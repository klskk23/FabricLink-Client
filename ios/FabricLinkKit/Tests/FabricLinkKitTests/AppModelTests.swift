import XCTest
@testable import FabricLinkKit

func apiNode(_ id: String, _ name: String? = nil) -> ProfileNode {
    ProfileNode(id: id, name: name ?? id.uppercased(), type: "openvpn", config: "client\nremote \(id).example.invalid 1194\n", updatedAt: "t")
}

func profiles(_ ent: String, _ nodes: [ProfileNode], migration: String? = nil, telemetry: Bool = false) -> Profiles {
    Profiles(enterprise: ent, nodes: nodes, migrationBaseURL: migration, telemetry: telemetry)
}

/// Answers from `profiles` per enterprise, or throws `error`; records every call.
final class FakeAPI: ProfilesAPI, @unchecked Sendable {
    private let lock = NSLock()
    private var _profiles: [String: Profiles] = [:]
    private var _error: AppError?
    private var _calls: [String] = []
    var calls: [String] { lock.withLock { _calls } }
    func set(_ ent: String, _ p: Profiles) { lock.withLock { _profiles[ent] = p } }
    func fail(_ e: AppError?) { lock.withLock { _error = e } }

    private func answer(_ ent: String, _ call: String) throws -> Profiles {
        try lock.withLock {
            _calls.append(call)
            if let e = _error { throw e }
            guard let p = _profiles[ent] else { throw AppError("enterprise_not_found", "enterprise \(ent) not found") }
            return p
        }
    }
    func fetchProfiles(base: String, enterprise: String) async throws -> Profiles { try answer(enterprise, "fetch \(base) \(enterprise)") }
    func fetchWithFallback(base: String, previous: String?, enterprise: String) async throws -> Profiles {
        try answer(enterprise, "fallback \(base) \(previous ?? "nil") \(enterprise)")
    }
}

final class MemoryCredentials: CredentialStore, @unchecked Sendable {
    private let lock = NSLock()
    private var _map: [String: String] = [:]
    var map: [String: String] { lock.withLock { _map } }
    func clear() { lock.withLock { _map = [:] } }
    func save(enterprise: String, username: String, password: String) throws { lock.withLock { _map["\(enterprise)/\(username)"] = password } }
    func load(enterprise: String, username: String) throws -> String {
        guard let p = lock.withLock({ _map["\(enterprise)/\(username)"] }) else { throw AppError("no_credentials", "no saved password") }
        return p
    }
    func delete(enterprise: String, username: String) { _ = lock.withLock { _map.removeValue(forKey: "\(enterprise)/\(username)") } }
}

/// A tunnel whose state the test drives; connect goes to connecting, disconnect to idle at once.
@MainActor
final class FakeTunnel: TunnelControl {
    var status = TunnelStatus() { didSet { onStatus?(status) } }
    var onStatus: ((TunnelStatus) -> Void)?
    var configs: [TunnelConfig] = []
    var updates: [TunnelConfig] = []
    var disconnects = 0
    var removed = 0
    var autoConnect = false
    var connectError: AppError?

    func connect(_ config: TunnelConfig, autoConnect: Bool) async throws {
        if let e = connectError { throw e }
        configs.append(config)
        self.autoConnect = autoConnect
        status = TunnelStatus(state: .connecting, node: config.node)
    }
    func disconnect() async {
        disconnects += 1
        autoConnect = false
        status = TunnelStatus()
    }
    func setAutoConnect(_ on: Bool, config: TunnelConfig?) async throws { autoConnect = on }
    func update(_ config: TunnelConfig) async { updates.append(config) }
    func remove() async { removed += 1 }

    func set(_ state: TunnelState, error: TunnelError? = nil) {
        var s = status
        s.state = state
        s.error = error
        s.connectedAt = state == .connected ? 1 : nil
        s.tunnelIp = state == .connected ? "10.8.0.6" : nil
        status = s
    }
}

/// Same cases as Android's AppRepositoryTest.
@MainActor
final class AppModelTests: XCTestCase {
    let api = FakeAPI()
    let creds = MemoryCredentials()
    var tunnel: FakeTunnel!
    var file: URL!
    let ent = "Acme0001"
    let def = "https://api.example.com"
    var other: String?
    var asked: [UsageTarget] = []

    override func setUp() async throws {
        tunnel = FakeTunnel()
        file = FileManager.default.temporaryDirectory.appendingPathComponent("fl-\(UUID().uuidString)/settings.json")
    }

    func model() -> AppModel {
        AppModel(api: api, store: SettingsStore(url: file), credentials: creds, tunnel: tunnel, defaultServer: def,
                 clock: { 1_000_000 }, sampleInterval: 0.02, otherDevice: { [unowned self] t, _ in
                     self.asked.append(t)
                     return self.other
                 })
    }

    func expect(_ code: String, file: StaticString = #filePath, line: UInt = #line, _ fn: () async throws -> Void) async {
        do {
            try await fn()
            XCTFail("expected \(code)", file: file, line: line)
        } catch let e as AppError {
            XCTAssertEqual(e.code, code, file: file, line: line)
        } catch {
            XCTFail("\(error)", file: file, line: line)
        }
    }

    func signIn(_ m: AppModel, user: String = "alice", pw: String = "pw1") async throws {
        try await m.onboardEnterprise(ent)
        try await m.onboardCredentials(username: user, password: pw)
    }

    func testOnboardingChecksTheCodeThenSavesTheAccount() async throws {
        api.set(ent, profiles(ent, [apiNode("a"), apiNode("b")]))
        let m = model()
        await expect("invalid_enterprise") { try await m.onboardEnterprise("  ") }
        await expect("enterprise_not_found") { try await m.onboardEnterprise("Nope") }
        await expect("not_onboarded") { try await m.onboardCredentials(username: "alice", password: "pw") }
        let n = try await m.onboardEnterprise(" \(ent) ")
        XCTAssertEqual(n, 2)
        XCTAssertEqual(api.calls.last, "fetch \(def) \(ent)")
        await expect("invalid_credentials") { try await m.onboardCredentials(username: " ", password: "pw") }
        XCTAssertFalse(m.state.onboarded)
        try await m.onboardCredentials(username: " alice ", password: "pw1")
        let st = m.state
        XCTAssertTrue(st.onboarded)
        XCTAssertEqual(st.enterprise, ent)
        XCTAssertEqual(st.username, "alice")
        XCTAssertEqual(st.nodes.map(\.id), ["a", "b"])
        XCTAssertEqual(st.selectedNode, "a")
        XCTAssertEqual(st.lastRefresh, 1000)
        XCTAssertEqual(try creds.load(enterprise: ent, username: "alice"), "pw1")
        // Persisted: a new process sees the account; the file has no password.
        let saved = SettingsStore(url: file).load()
        XCTAssertTrue(saved.onboarded)
        XCTAssertEqual(saved.server, def)
        XCTAssertFalse(try String(contentsOf: file, encoding: .utf8).contains("pw1"))
    }

    func testRefreshFollowsMigrationAndUsesThePreviousAddressAsFallback() async throws {
        api.set(ent, profiles(ent, [apiNode("a")]))
        let m = model()
        try await signIn(m)
        api.set(ent, profiles(ent, [apiNode("a")], migration: "https://new.example.com"))
        try await m.refresh()
        XCTAssertEqual(api.calls.last, "fallback \(def) nil \(ent)")
        var s = SettingsStore(url: file).load()
        XCTAssertEqual(s.server, "https://new.example.com")
        XCTAssertEqual(s.previousServer, def)
        try await m.refresh()
        XCTAssertEqual(api.calls.last, "fallback https://new.example.com \(def) \(ent)")
        s = SettingsStore(url: file).load()
        XCTAssertEqual(s.server, "https://new.example.com")
    }

    func testRefreshErrorIsShownUntilTheNextSuccess() async throws {
        api.set(ent, profiles(ent, [apiNode("a")]))
        let m = model()
        try await signIn(m)
        api.fail(AppError("network_unreachable", "connect failed"))
        await expect("network_unreachable") { try await m.refresh() }
        XCTAssertEqual(m.state.refreshError?.code, "network_unreachable")
        XCTAssertFalse(m.state.refreshing)
        XCTAssertEqual(m.state.nodes.map(\.id), ["a"]) // cache kept
        api.fail(nil)
        try await m.refresh()
        XCTAssertNil(m.state.refreshError)
    }

    func testRemovedNodesDisappearAndCannotBeConnected() async throws {
        api.set(ent, profiles(ent, [apiNode("a"), apiNode("b")]))
        let m = model()
        try await signIn(m)
        try await m.selectNode("b")
        api.set(ent, profiles(ent, [apiNode("a", "A renamed")]))
        try await m.refresh()
        XCTAssertEqual(m.state.nodes, [NodeItem(id: "a", name: "A renamed")])
        XCTAssertEqual(m.state.selectedNode, "a")
        await expect("no_node") { try await m.connect("b") }
        await expect("no_node") { try await m.connect("zzz") }
        await expect("no_node") { try await m.selectNode("zzz") }
        XCTAssertTrue(tunnel.configs.isEmpty)
        try await m.connect("a")
        XCTAssertEqual(m.state.selectedNode, "a")
        XCTAssertEqual(SettingsStore(url: file).load().selectedNode, "a")
    }

    func testAnotherDeviceOnTheNodeNeedsForce() async throws {
        api.set(ent, profiles(ent, [apiNode("a")]))
        let m = model()
        try await signIn(m)
        other = "Pixel 8"
        // Without usage reports there is nothing to ask.
        try await m.connect()
        XCTAssertTrue(asked.isEmpty)
        XCTAssertNil(tunnel.configs.last?.usage)
        tunnel.configs = []
        api.set(ent, profiles(ent, [apiNode("a")], telemetry: true))
        try await m.refresh()
        do {
            try await m.connect()
            XCTFail("expected in_use_elsewhere")
        } catch let e as AppError {
            XCTAssertEqual(e.code, "in_use_elsewhere")
            XCTAssertEqual(e.detail, "Pixel 8")
        }
        XCTAssertTrue(tunnel.configs.isEmpty)
        XCTAssertEqual(asked, [UsageTarget(server: def, enterprise: ent, username: "alice")])
        try await m.connect(force: true)
        XCTAssertEqual(tunnel.configs.map(\.node.id), ["a"])
        XCTAssertEqual(tunnel.configs.last?.usage, UsageTarget(server: def, enterprise: ent, username: "alice"))
    }

    func testConnectUsesTheCachedConfigAndTheSavedPassword() async throws {
        api.set(ent, profiles(ent, [apiNode("a"), apiNode("b")]))
        let m = model()
        try await signIn(m)
        try await m.connect()
        let c = try XCTUnwrap(tunnel.configs.first)
        XCTAssertEqual(c.profile, apiNode("a").config)
        XCTAssertEqual(c.username, "alice")
        XCTAssertEqual(c.passwordAccount, passwordAccount(enterprise: ent, username: "alice"))
        XCTAssertEqual(c.node, Node(id: "a", name: "A"))
        XCTAssertEqual(m.state.status.state, .connecting)
        // A forbidden directive is refused before the system is involved.
        api.set(ent, profiles(ent, [apiNode("a"), ProfileNode(id: "b", name: "B", type: "openvpn", config: "client\nup /bin/sh\n", updatedAt: "t")]))
        try await m.refresh()
        await expect("profile_rejected") { try await m.connect("b") }
        XCTAssertEqual(tunnel.configs.count, 1)
    }

    func testMissingPasswordIsReported() async throws {
        api.set(ent, profiles(ent, [apiNode("a")]))
        let m = model()
        try await signIn(m)
        creds.clear()
        await expect("no_credentials") { try await m.connect() }
    }

    func testAuthFailedThenNewPasswordAndRetry() async throws {
        api.set(ent, profiles(ent, [apiNode("a")]))
        let m = model()
        try await signIn(m)
        try await m.connect()
        tunnel.set(.failed, error: TunnelError("auth_failed", "the server rejected the username or password"))
        XCTAssertEqual(m.state.status.error?.code, "auth_failed")
        await expect("invalid_credentials") { try await m.updatePassword("") }
        try await m.updatePassword("pw2")
        try await m.connect("a")
        XCTAssertEqual(tunnel.configs.count, 2)
        XCTAssertEqual(try creds.load(enterprise: ent, username: "alice"), "pw2")
    }

    func testSwitchAccountWhileConnectedReconnectsWithTheNewAccount() async throws {
        api.set(ent, profiles(ent, [apiNode("a"), apiNode("b")]))
        let m = model()
        try await signIn(m)
        try await m.connect("b")
        tunnel.set(.connected)
        await expect("invalid_credentials") { try await m.switchAccount(username: "bob", password: "") }
        try await m.switchAccount(username: " bob ", password: "pw-bob")
        XCTAssertEqual(tunnel.disconnects, 1)
        XCTAssertEqual(m.state.username, "bob")
        XCTAssertEqual(creds.map, ["\(ent)/bob": "pw-bob"])
        XCTAssertEqual(tunnel.configs.count, 2)
        XCTAssertEqual(tunnel.configs.last?.username, "bob")
        XCTAssertEqual(tunnel.configs.last?.node.id, "b")
        XCTAssertEqual(SettingsStore(url: file).load().username, "bob")
    }

    func testSwitchAccountWhileIdleOnlySaves() async throws {
        api.set(ent, profiles(ent, [apiNode("a")]))
        let m = model()
        try await signIn(m)
        try await m.switchAccount(username: "alice", password: "pw-new")
        XCTAssertEqual(tunnel.disconnects, 0)
        XCTAssertTrue(tunnel.configs.isEmpty)
        XCTAssertEqual(try creds.load(enterprise: ent, username: "alice"), "pw-new")
    }

    func testLogoutDisconnectsForgetsTheAccountAndKeepsAMigratedServer() async throws {
        api.set(ent, profiles(ent, [apiNode("a")], migration: "https://new.example.com"))
        let m = model()
        try await signIn(m)
        try await m.connect()
        tunnel.set(.connected)
        await m.logout()
        XCTAssertEqual(tunnel.disconnects, 1)
        XCTAssertEqual(tunnel.removed, 1)
        XCTAssertTrue(creds.map.isEmpty)
        XCTAssertFalse(m.state.onboarded)
        XCTAssertTrue(m.state.nodes.isEmpty)
        XCTAssertEqual(SettingsStore(url: file).load(), Settings(server: "https://new.example.com"))
        // The next onboarding uses the migrated address.
        try await m.onboardEnterprise(ent)
        XCTAssertEqual(api.calls.last, "fetch https://new.example.com \(ent)")
    }

    func testAutoConnectFollowsTheSelectedNodeAndManualDisconnectTurnsItOff() async throws {
        api.set(ent, profiles(ent, [apiNode("a"), apiNode("b")]))
        let m = model()
        try await signIn(m)
        try await m.setAutoConnect(true)
        XCTAssertTrue(tunnel.autoConnect)
        XCTAssertTrue(m.state.autoConnect)
        try await m.selectNode("b")
        XCTAssertEqual(tunnel.updates.last?.node.id, "b")
        // A refresh keeps the saved configuration current.
        api.set(ent, profiles(ent, [apiNode("a"), ProfileNode(id: "b", name: "B", type: "openvpn", config: "client\nremote new 1194\n", updatedAt: "t2")]))
        try await m.refresh()
        XCTAssertEqual(tunnel.updates.last?.profile, "client\nremote new 1194\n")
        try await m.connect()
        XCTAssertTrue(tunnel.autoConnect)
        await m.disconnect()
        XCTAssertFalse(tunnel.autoConnect)
        XCTAssertFalse(m.state.autoConnect)
        XCTAssertFalse(SettingsStore(url: file).load().autoConnect)
    }

    func testAPermanentFailureTurnsAutoConnectOff() async throws {
        api.set(ent, profiles(ent, [apiNode("a")]))
        let m = model()
        try await signIn(m)
        try await m.setAutoConnect(true)
        try await m.connect()
        tunnel.set(.failed, error: TunnelError("connection_lost", "x"))
        try await Task.sleep(nanoseconds: 50_000_000)
        XCTAssertTrue(m.state.autoConnect)
        tunnel.set(.failed, error: TunnelError("auth_failed", "x"))
        try await Task.sleep(nanoseconds: 50_000_000)
        XCTAssertFalse(m.state.autoConnect)
        XCTAssertFalse(tunnel.autoConnect)
    }

    func testAutoRefreshAtStartAndPeriodically() async throws {
        api.set(ent, profiles(ent, [apiNode("a")]))
        let m = model()
        let t = m.startAutoRefresh(every: 0.1)
        defer { t.cancel() }
        try await Task.sleep(nanoseconds: 50_000_000)
        XCTAssertTrue(api.calls.isEmpty) // not onboarded: nothing to refresh
        try await signIn(m)
        let before = api.calls.count
        // At least two more refreshes (polled: CI machines are slow).
        let deadline = Date().addingTimeInterval(5)
        while api.calls.count < before + 2 && Date() < deadline { try await Task.sleep(nanoseconds: 20_000_000) }
        XCTAssertGreaterThanOrEqual(api.calls.count, before + 2)
    }

    func testRatesAreSampledWhileConnected() async throws {
        api.set(ent, profiles(ent, [apiNode("a")]))
        let m = model()
        try await signIn(m)
        try await m.connect()
        try await Task.sleep(nanoseconds: 100_000_000)
        XCTAssertTrue(m.samples.isEmpty)
        tunnel.set(.connected)
        var s = tunnel.status
        s.rxRate = 2048
        s.txRate = 512
        tunnel.status = s
        let first = Date().addingTimeInterval(5)
        while m.samples.isEmpty && Date() < first { try await Task.sleep(nanoseconds: 20_000_000) }
        XCTAssertFalse(m.samples.isEmpty)
        XCTAssertEqual(m.samples.last, RateSample(rx: 2048, tx: 512))
        // The window fills up and stays at chartSeconds (polled: CI machines are slow).
        let deadline = Date().addingTimeInterval(10)
        while m.samples.count < chartSeconds && Date() < deadline { try await Task.sleep(nanoseconds: 50_000_000) }
        try await Task.sleep(nanoseconds: 200_000_000)
        XCTAssertEqual(m.samples.count, chartSeconds)
        await m.disconnect()
        XCTAssertTrue(m.samples.isEmpty)
    }
}
