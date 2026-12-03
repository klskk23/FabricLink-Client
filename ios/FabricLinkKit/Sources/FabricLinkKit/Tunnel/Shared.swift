import Foundation

/// What the app stores in the VPN configuration (providerConfiguration) for
/// the extension. The password stays in the shared keychain under `passwordAccount`.
public struct TunnelConfig: Codable, Equatable, Sendable {
    public var profile: String
    public var node: Node
    public var username: String
    public var passwordAccount: String

    public init(profile: String, node: Node, username: String, passwordAccount: String) {
        self.profile = profile; self.node = node; self.username = username; self.passwordAccount = passwordAccount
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
    public static var appGroup: String? { string("FLAppGroup") }
    public static var defaultServer: String? { string("FLDefaultServer") }
    public static var version: String { string("CFBundleShortVersionString") ?? "0.0.0" }
}
