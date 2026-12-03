import Foundation

/// Tunnel states reported to the app; raw values match the desktop service and Android.
public enum TunnelState: String, Codable, Sendable {
    case idle, connecting, connected, reconnecting, disconnecting, failed
}

/// The node being connected (from the client API).
public struct Node: Codable, Equatable, Sendable {
    public let id: String
    public let name: String
    public init(id: String, name: String) { self.id = id; self.name = name }
}

/// An error with a stable code the app maps to a message; `detail` fills it in (a device name).
public struct TunnelError: Codable, Equatable, Error, Sendable {
    public let code: String
    public let message: String
    public let detail: String?
    public init(_ code: String, _ message: String, detail: String? = nil) {
        self.code = code; self.message = message; self.detail = detail
    }
}

extension TunnelError: LocalizedError {
    public var errorDescription: String? { message }
}

/// What the app asks the extension to connect. `description` never includes the password.
public struct ConnectRequest: Equatable, Sendable, CustomStringConvertible {
    public var profile: String
    public var username: String
    public var password: String
    public var node: Node
    public init(profile: String, username: String, password: String, node: Node) {
        self.profile = profile; self.username = username; self.password = password; self.node = node
    }
    public var description: String { "ConnectRequest(node: \(node.name), username: \(username), profile: \(profile.count) chars)" }
}

/// A snapshot of the tunnel. Times are epoch milliseconds; rates are bytes per second.
public struct TunnelStatus: Codable, Equatable, Sendable {
    public var state: TunnelState = .idle
    public var node: Node? = nil
    public var since: Int64 = 0
    public var connectedAt: Int64? = nil
    public var tunnelIp: String? = nil
    public var rxBytes: Int64 = 0
    public var txBytes: Int64 = 0
    public var rxRate: Int64 = 0
    public var txRate: Int64 = 0
    /// Automatic restarts since the tunnel was last up.
    public var attempt: Int = 0
    public var error: TunnelError? = nil
    public init(state: TunnelState = .idle, node: Node? = nil, since: Int64 = 0) {
        self.state = state; self.node = node; self.since = since
    }
}

/// Checks a connect request before anything is started; nil means valid.
public func validate(_ req: ConnectRequest) -> TunnelError? {
    if let v = Denylist.check(req.profile).first {
        return TunnelError("profile_rejected", "profile contains a forbidden directive: \(v)")
    }
    if req.profile.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
        return TunnelError("invalid_request", "profile is empty")
    }
    let bad: (Character) -> Bool = { $0 == "\r" || $0 == "\n" || $0 == "\0" || $0 == "\r\n" }
    if req.username.isEmpty || (req.username + req.password).contains(where: bad) {
        return TunnelError("invalid_request", "username is empty or credentials contain control characters")
    }
    return nil
}
