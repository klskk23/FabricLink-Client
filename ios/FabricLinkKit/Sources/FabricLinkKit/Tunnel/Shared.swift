import Foundation

/// What the app stores in the VPN configuration (providerConfiguration) for
/// the extension. The password stays in the shared keychain under `passwordAccount`.
public struct TunnelConfig: Codable, Equatable, Sendable {
    public var profile: String
    public var node: Node
    public var username: String
    public var passwordAccount: String
    /// Where to report usage; nil when the enterprise does not take reports.
    public var usage: UsageTarget?

    public init(profile: String, node: Node, username: String, passwordAccount: String, usage: UsageTarget? = nil) {
        self.profile = profile; self.node = node; self.username = username; self.passwordAccount = passwordAccount; self.usage = usage
    }

    public static let key = "config"

    public func providerConfiguration() throws -> [String: Any] {
        [Self.key: try JSONEncoder().encode(self)]
    }

    public init?(providerConfiguration: [String: Any]?) {
        guard let d = providerConfiguration?[Self.key] as? Data,
              let c = try? JSONDecoder().decode(TunnelConfig.self, from: d) else { return nil }
        self = c
    }
}

/// Messages from the app to the running extension (sendProviderMessage).
public enum ProviderRequest: Codable, Equatable, Sendable {
    case status
    /// Log lines with seq > after.
    case logs(after: Int64)
    /// The network settings the tunnel applied (for diagnostics).
    case tunnelInfo
}

public struct ProviderLogs: Codable, Equatable, Sendable {
    /// Changes with every start of the extension (its line numbers start again).
    public let session: String
    public let entries: [LogBuffer.Entry]
    public init(session: String, entries: [LogBuffer.Entry]) { self.session = session; self.entries = entries }
}

/// A route the tunnel applied; `excluded` routes leave the tunnel.
public struct TunnelRoute: Codable, Equatable, Sendable {
    public let address: String
    public let prefixLength: Int
    public let excluded: Bool
    public init(address: String, prefixLength: Int, excluded: Bool) {
        self.address = address; self.prefixLength = prefixLength; self.excluded = excluded
    }
}

/// The tunnel's network settings as diagnostics need them.
public struct TunnelInfo: Codable, Equatable, Sendable {
    public var addresses: [String] = []
    public var routes: [TunnelRoute] = []
    public var dns: [String] = []
    public init(addresses: [String] = [], routes: [TunnelRoute] = [], dns: [String] = []) {
        self.addresses = addresses; self.routes = routes; self.dns = dns
    }
}

/// Keys read from Info.plist (filled in from build settings).
public enum AppInfo {
    public static func string(_ key: String) -> String? {
        (Bundle.main.object(forInfoDictionaryKey: key) as? String).flatMap { $0.isEmpty ? nil : $0 }
    }
    public static var keychainGroup: String? { string("FLKeychainGroup") }
    public static var defaultServer: String? { string("FLDefaultServer") }
    /// The ICP filing number (China mainland App Store), set at build time.
    public static var icpNumber: String? { string("FLICPNumber") }
    public static var version: String { string("CFBundleShortVersionString") ?? "0.0.0" }
}

/// How a TunnelError crosses from the extension to the app: the extension
/// cancels the tunnel with this NSError, the app reads it with
/// fetchLastDisconnectError.
extension TunnelError {
    public static let domain = "com.fancywan.fabriclink.tunnel"

    public var nsError: NSError { nsError(log: nil) }

    /// With the last log lines of the session, so the app can show them after the extension stopped.
    public func nsError(log: ProviderLogs?) -> NSError {
        var info: [String: Any] = ["code": code, "message": message, NSLocalizedDescriptionKey: message]
        if let detail { info["detail"] = detail }
        if let log, let d = try? JSONEncoder().encode(log) { info["log"] = d }
        return NSError(domain: Self.domain, code: 1, userInfo: info)
    }

    /// The log lines a failure carried, if any.
    public static func log(of e: Error?) -> ProviderLogs? {
        guard let e = e as NSError?, e.domain == domain, let d = e.userInfo["log"] as? Data else { return nil }
        return try? JSONDecoder().decode(ProviderLogs.self, from: d)
    }

    public init?(nsError e: Error?) {
        guard let e = e as NSError?, e.domain == Self.domain, let code = e.userInfo["code"] as? String else { return nil }
        self.init(code, e.userInfo["message"] as? String ?? code, detail: e.userInfo["detail"] as? String)
    }
}
