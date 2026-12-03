import Foundation

/// A node from the client API, kept between refreshes.
public struct CachedNode: Codable, Equatable, Sendable {
    public var id: String
    public var name: String
    public var type: String
    public var config: String
    public var updatedAt: String

    enum CodingKeys: String, CodingKey {
        case id, name, type, config
        case updatedAt = "updated_at"
    }
}

/// Settings and the node cache. The VPN password is in the keychain.
public struct Settings: Codable, Equatable, Sendable {
    /// Client API base URL in use (after any migration).
    public var server: String?
    /// The address before the last migration; tried when the new one is unreachable.
    public var previousServer: String?
    public var enterprise: String?
    public var username: String?
    public var selectedNode: String?
    public var nodes: [CachedNode] = []
    /// Unix seconds of the last successful refresh.
    public var lastRefresh: Int64?
    /// The enterprise asks for usage reports (from the last refresh).
    public var telemetry = false
    /// Keep the VPN connected (on-demand rules).
    public var autoConnect = false

    public init(server: String? = nil) { self.server = server }

    enum CodingKeys: String, CodingKey {
        case server, enterprise, username, nodes, telemetry
        case previousServer = "previous_server"
        case selectedNode = "selected_node"
        case lastRefresh = "last_refresh"
        case autoConnect = "auto_connect"
    }

    public init(from d: Decoder) throws {
        let c = try d.container(keyedBy: CodingKeys.self)
        server = try c.decodeIfPresent(String.self, forKey: .server)
        previousServer = try c.decodeIfPresent(String.self, forKey: .previousServer)
        enterprise = try c.decodeIfPresent(String.self, forKey: .enterprise)
        username = try c.decodeIfPresent(String.self, forKey: .username)
        selectedNode = try c.decodeIfPresent(String.self, forKey: .selectedNode)
        nodes = try c.decodeIfPresent([CachedNode].self, forKey: .nodes) ?? []
        lastRefresh = try c.decodeIfPresent(Int64.self, forKey: .lastRefresh)
        telemetry = try c.decodeIfPresent(Bool.self, forKey: .telemetry) ?? false
        autoConnect = try c.decodeIfPresent(Bool.self, forKey: .autoConnect) ?? false
    }

    public var onboarded: Bool { enterprise != nil && username != nil }

    /// Replaces the node list with the server's: order, content and membership
    /// follow the server, so removed nodes disappear. Nodes keep their id, so a
    /// renamed node stays selected.
    public func applying(_ p: Profiles, now: Int64) -> Settings {
        var s = self
        s.nodes = p.nodes.map { CachedNode(id: $0.id, name: $0.name, type: $0.type, config: $0.config, updatedAt: $0.updatedAt) }
        s.selectedNode = selectedNode.flatMap { sel in s.nodes.contains { $0.id == sel } ? sel : nil } ?? s.nodes.first?.id
        s.lastRefresh = now
        s.telemetry = p.telemetry
        return s
    }

    /// Follows a migration directive: later requests go to the new address.
    public func migrating(to baseURL: String) -> Settings {
        guard server != baseURL else { return self }
        var s = self
        s.previousServer = server
        s.server = baseURL
        return s
    }
}

/// Settings in one JSON file, written atomically.
public struct SettingsStore: Sendable {
    public let url: URL
    public init(url: URL) { self.url = url }

    public func load() -> Settings {
        guard let d = try? Data(contentsOf: url), let s = try? JSONDecoder().decode(Settings.self, from: d) else { return Settings() }
        return s
    }

    public func save(_ s: Settings) throws {
        try FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
        let enc = JSONEncoder()
        enc.outputFormatting = .sortedKeys
        #if os(iOS)
        try enc.encode(s).write(to: url, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
        #else
        try enc.encode(s).write(to: url, options: .atomic)
        #endif
    }
}

/// Saved VPN passwords, per enterprise and username.
public protocol CredentialStore: Sendable {
    func save(enterprise: String, username: String, password: String) throws
    /// Throws no_credentials when there is none.
    func load(enterprise: String, username: String) throws -> String
    func delete(enterprise: String, username: String)
}

/// The keychain account the extension reads the password from.
public func passwordAccount(enterprise: String, username: String) -> String { "vpn:\(enterprise):\(username)" }

/// Passwords in the keychain group shared with the tunnel extension.
public struct KeychainCredentials: CredentialStore {
    let keychain: Keychain
    public init(keychain: Keychain) { self.keychain = keychain }

    public func save(enterprise: String, username: String, password: String) throws {
        try keychain.set(password, for: passwordAccount(enterprise: enterprise, username: username))
    }

    public func load(enterprise: String, username: String) throws -> String {
        guard let p = keychain.get(passwordAccount(enterprise: enterprise, username: username)) else {
            throw AppError("no_credentials", "no saved password")
        }
        return p
    }

    public func delete(enterprise: String, username: String) {
        keychain.delete(passwordAccount(enterprise: enterprise, username: username))
    }
}
