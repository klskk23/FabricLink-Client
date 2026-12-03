import FabricLinkKit
import Foundation

/// A localised string (Localizable.strings; keys shared with the Android app).
func L(_ key: String) -> String { NSLocalizedString(key, comment: "") }

func L(_ key: String, _ args: CVarArg...) -> String {
    String(format: NSLocalizedString(key, comment: ""), locale: .current, arguments: args)
}

/// An error as the UI shows it: a code for the localised sentence and the technical detail.
struct UIError: Equatable, Identifiable {
    let code: String
    let message: String
    var retryAfterSeconds: Int?
    var detail: String?
    var id: String { code + message }

    init(_ e: AppError) { code = e.code; message = e.message; retryAfterSeconds = e.retryAfterSeconds; detail = e.detail }
    init(_ e: TunnelError) { code = e.code; message = e.message; detail = e.detail }
    init(_ e: Error) {
        self.init((e as? AppError) ?? AppError("internal", "\(e)"))
    }
}

private let errorKeys: Set<String> = [
    "enterprise_not_found", "tls_untrusted", "network_timeout", "network_unreachable", "invalid_server",
    "invalid_response", "server_error", "not_onboarded", "no_node", "node_offline", "no_credentials", "keychain",
    "storage", "invalid_enterprise", "invalid_credentials", "auth_failed", "unsupported_auth", "openvpn_options",
    "openvpn_error", "connection_lost", "not_connected", "invalid_request", "vpn_permission", "internal",
    "invalid_target", "dns_not_found", "dns_timeout", "dns_error", "no_address", "no_tunnel_dns", "no_system_dns",
    "permission", "no_local_network", "bind_failed",
]

/// A localised sentence for `e` (same rules as the Android app).
func describe(_ e: UIError) -> String {
    switch e.code {
    case "source_blocked":
        if let s = e.retryAfterSeconds { return L("err_source_blocked", max(1, (s + 59) / 60)) }
        return L("err_source_blocked_later")
    case "profile_rejected":
        return L("err_profile_rejected", rejectedDirective(e.message))
    case "in_use_elsewhere":
        if let d = e.detail, !d.isEmpty { return L("err_in_use_elsewhere", d) }
        return L("err_in_use_elsewhere_generic")
    default:
        if errorKeys.contains(e.code) { return L("err_\(e.code)") }
        return L("err_unknown", e.message.isEmpty ? e.code : e.message)
    }
}

/// The forbidden directive named in a profile_rejected message ("...: line 3: up (runs a program)").
func rejectedDirective(_ message: String) -> String {
    guard let r = message.range(of: #":\s*line \d+:\s*(\S+)"#, options: .regularExpression) else { return message }
    return String(message[r]).components(separatedBy: ":").last?.trimmingCharacters(in: .whitespaces)
        .components(separatedBy: " ").first ?? message
}

/// 1536 → "1.5 KB" (binary multiples, as on the desktop and Android).
func formatBytes(_ n: Int64) -> String {
    let units = ["B", "KB", "MB", "GB", "TB"]
    var v = Double(max(0, n))
    var i = 0
    while v >= 1024 && i < units.count - 1 { v /= 1024; i += 1 }
    let digits = i == 0 || v >= 100 ? 0 : v >= 10 ? 1 : 2
    return String(format: "%.\(digits)f %@", v, units[i])
}

func formatRate(_ bps: Int64) -> String { formatBytes(bps) + "/s" }

/// Seconds → "05:07" or "1:05:07".
func formatDuration(_ seconds: Int64) -> String {
    let s = max(0, seconds)
    let h = s / 3600, m = (s % 3600) / 60, sec = s % 60
    return h > 0 ? String(format: "%d:%02d:%02d", h, m, sec) : String(format: "%02d:%02d", m, sec)
}

/// A "nice" axis maximum at or above `v` (1, 2, 5 × 10^n), at least 1 KB/s.
func niceMax(_ v: Int64) -> Int64 {
    if v <= 1024 { return 1024 }
    let exp = pow(10, floor(log10(Double(v))))
    for m in [1.0, 2, 5, 10] where m * exp >= Double(v) { return Int64(m * exp) }
    return Int64(10 * exp)
}
