import Foundation
import Security

/// Generic passwords in the keychain group shared by the app and the tunnel
/// extension, readable after the first unlock (the tunnel may start before the
/// app is opened) and never migrated to another device.
public struct Keychain: Sendable {
    public let service: String
    public let accessGroup: String?

    public init(service: String = "com.fancywan.fabriclink", accessGroup: String?) {
        self.service = service
        self.accessGroup = accessGroup
    }

    private func query(_ account: String) -> [String: Any] {
        var q: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
        ]
        if let g = accessGroup { q[kSecAttrAccessGroup as String] = g }
        return q
    }

    public func set(_ value: String, for account: String) throws {
        let data = Data(value.utf8)
        let q = query(account)
        let attrs: [String: Any] = [
            kSecValueData as String: data,
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
        ]
        var st = SecItemUpdate(q as CFDictionary, attrs as CFDictionary)
        if st == errSecItemNotFound {
            st = SecItemAdd(q.merging(attrs) { $1 } as CFDictionary, nil)
        }
        guard st == errSecSuccess else { throw AppError("keychain", "keychain write failed (\(st))") }
    }

    public func get(_ account: String) -> String? {
        var q = query(account)
        q[kSecReturnData as String] = true
        q[kSecMatchLimit as String] = kSecMatchLimitOne
        var out: CFTypeRef?
        guard SecItemCopyMatching(q as CFDictionary, &out) == errSecSuccess, let d = out as? Data else { return nil }
        return String(data: d, encoding: .utf8)
    }

    public func delete(_ account: String) {
        SecItemDelete(query(account) as CFDictionary)
    }
}
