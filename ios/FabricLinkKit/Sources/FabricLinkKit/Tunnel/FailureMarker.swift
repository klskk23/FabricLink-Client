import CryptoKit
import Foundation

/// Failures that retrying with the same profile and credentials cannot fix.
public let permanentFailures: Set<String> = [
    "auth_failed", "unsupported_auth", "in_use_elsewhere", "profile_rejected", "openvpn_options", "no_credentials",
]

/// Where the marker is kept (the shared keychain; memory in tests).
public protocol MarkerStore: Sendable {
    func get(_ account: String) -> String?
    func set(_ value: String, for account: String) throws
    func delete(_ account: String)
}

extension Keychain: MarkerStore {}

/// Remembers a permanent failure of a profile, account and password, so a
/// system-started connection (on demand) with the same ones fails at once
/// instead of retrying a wrong password or kicking another device again.
/// Connecting from the app clears it.
public struct FailureMarker: Sendable {
    static let account = "permanent-failure"
    let store: MarkerStore

    public init(store: MarkerStore) { self.store = store }

    struct Saved: Codable {
        let key: String
        let error: TunnelError
    }

    public static func key(profile: String, username: String, password: String) -> String {
        SHA256.hash(data: Data("\(profile)\u{0}\(username)\u{0}\(password)".utf8)).map { String(format: "%02x", $0) }.joined()
    }

    /// Records `error` for `key` when it is a permanent failure.
    public func record(_ error: TunnelError, key: String) {
        guard permanentFailures.contains(error.code), let d = try? JSONEncoder().encode(Saved(key: key, error: error)),
              let s = String(data: d, encoding: .utf8) else { return }
        try? store.set(s, for: Self.account)
    }

    /// The recorded failure for `key`, if any.
    public func failure(for key: String) -> TunnelError? {
        guard let s = store.get(Self.account), let saved = try? JSONDecoder().decode(Saved.self, from: Data(s.utf8)),
              saved.key == key else { return nil }
        return saved.error
    }

    public func clear() { store.delete(Self.account) }
}
