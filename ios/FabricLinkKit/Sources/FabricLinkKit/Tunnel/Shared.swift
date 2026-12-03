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
}

public struct ProviderLogs: Codable, Equatable, Sendable {
    public let entries: [LogBuffer.Entry]
    public init(entries: [LogBuffer.Entry]) { self.entries = entries }
}

/// Keys read from Info.plist (filled in from build settings).
public enum AppInfo {
    public static func string(_ key: String) -> String? {
        (Bundle.main.object(forInfoDictionaryKey: key) as? String).flatMap { $0.isEmpty ? nil : $0 }
    }
    public static var keychainGroup: String? { string("FLKeychainGroup") }
    public static var defaultServer: String? { string("FLDefaultServer") }
    public static var version: String { string("CFBundleShortVersionString") ?? "0.0.0" }
}

/// How a TunnelError crosses from the extension to the app: the extension
/// cancels the tunnel with this NSError, the app reads it with
/// fetchLastDisconnectError.
extension TunnelError {
    public static let domain = "com.fancywan.fabriclink.tunnel"

    public var nsError: NSError {
        var info: [String: Any] = ["code": code, "message": message, NSLocalizedDescriptionKey: message]
        if let detail { info["detail"] = detail }
        return NSError(domain: Self.domain, code: 1, userInfo: info)
    }

    public init?(nsError e: Error?) {
        guard let e = e as NSError?, e.domain == Self.domain, let code = e.userInfo["code"] as? String else { return nil }
        self.init(code, e.userInfo["message"] as? String ?? code, detail: e.userInfo["detail"] as? String)
    }
}
