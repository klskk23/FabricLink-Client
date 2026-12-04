import Foundation

/// An error for the UI: a stable `code` (localised) and English detail.
/// `detail` fills in the message (in_use_elsewhere: the other device's name).
public struct AppError: Error, Equatable, Sendable {
    public let code: String
    public let message: String
    public var retryAfterSeconds: Int? = nil
    public var detail: String? = nil
    public init(_ code: String, _ message: String, retryAfterSeconds: Int? = nil, detail: String? = nil) {
        self.code = code; self.message = message; self.retryAfterSeconds = retryAfterSeconds; self.detail = detail
    }
}

public struct ProfileNode: Codable, Equatable, Sendable {
    public let id: String
    public let name: String
    public let type: String
    public let config: String
    public let updatedAt: String
    public init(id: String, name: String, type: String, config: String, updatedAt: String) {
        self.id = id; self.name = name; self.type = type; self.config = config; self.updatedAt = updatedAt
    }
}

public struct Profiles: Equatable, Sendable {
    public let enterprise: String
    public let nodes: [ProfileNode]
    public let migrationBaseURL: String?
    /// Whether this enterprise asks clients to report usage.
    public let telemetry: Bool
    public init(enterprise: String, nodes: [ProfileNode], migrationBaseURL: String?, telemetry: Bool) {
        self.enterprise = enterprise; self.nodes = nodes; self.migrationBaseURL = migrationBaseURL; self.telemetry = telemetry
    }
}

/// Client API (api/openapi.yaml): POST {base}/client/v1/profiles.
/// TLS is verified against the system trust store; there is no way to skip it.
public struct ClientAPI: Sendable {
    let session: URLSession

    public init(session: URLSession = .shared) { self.session = session }

    public func fetchProfiles(base: String, enterprise: String) async throws -> Profiles {
        let root = try Self.normalizeBase(base)
        var req = URLRequest(url: URL(string: "\(root)/client/v1/profiles")!, timeoutInterval: 30)
        req.httpMethod = "POST"
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.setValue("application/json", forHTTPHeaderField: "Accept")
        req.httpBody = try JSONSerialization.data(withJSONObject: ["enterprise": enterprise])
        let (data, resp): (Data, URLResponse)
        do {
            (data, resp) = try await session.data(for: req)
        } catch {
            throw Self.transportError(error)
        }
        let http = resp as? HTTPURLResponse
        let status = http?.statusCode ?? 0
        if (200...299).contains(status) { return try Self.parseProfiles(data) }
        throw Self.errorFor(status: status, body: data, retryAfter: http?.value(forHTTPHeaderField: "Retry-After"))
    }

    /// Fetches from `base`; when it cannot be reached at all (network error)
    /// and a pre-migration address is known, tries that one instead.
    public func fetchWithFallback(base: String, previous: String?, enterprise: String) async throws -> Profiles {
        do {
            return try await fetchProfiles(base: base, enterprise: enterprise)
        } catch let e as AppError where previous != nil && e.code.hasPrefix("network_") {
            return try await fetchProfiles(base: previous!, enterprise: enterprise)
        }
    }

    /// Accepts only https:// base URLs and trims a trailing slash.
    public static func normalizeBase(_ base: String) throws -> String {
        var b = base.trimmingCharacters(in: .whitespacesAndNewlines)
        while b.hasSuffix("/") { b.removeLast() }
        guard let u = URLComponents(string: b), u.scheme == "https", let h = u.host, !h.isEmpty else {
            throw AppError("invalid_server", "not an https URL: \(base)")
        }
        return b
    }

    static func parseProfiles(_ data: Data) throws -> Profiles {
        guard let o = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let ent = o["enterprise"] as? String, let arr = o["nodes"] as? [[String: Any]] else {
            throw AppError("invalid_response", "unexpected response")
        }
        var nodes: [ProfileNode] = []
        for n in arr {
            guard let id = n["id"] as? String, let name = n["name"] as? String, let type = n["type"] as? String,
                  let config = n["config"] as? String, let at = n["updated_at"] as? String else {
                throw AppError("invalid_response", "unexpected response: node fields")
            }
            // Clients ignore tunnel types they do not support.
            if type == "openvpn" { nodes.append(ProfileNode(id: id, name: name, type: type, config: config, updatedAt: at)) }
        }
        let migration = ((o["migration"] as? [String: Any])?["base_url"] as? String).flatMap { try? normalizeBase($0) }
        return Profiles(enterprise: ent, nodes: nodes, migrationBaseURL: migration, telemetry: o["telemetry"] as? Bool ?? false)
    }

    static func errorFor(status: Int, body: Data, retryAfter: String?) -> AppError {
        let detail = (try? JSONSerialization.jsonObject(with: body) as? [String: Any])?["error"] as? [String: Any]
        let code = detail?["code"] as? String
        let message = detail?["message"] as? String ?? ""
        if status == 404 && code == "enterprise_not_found" { return AppError("enterprise_not_found", message) }
        if status == 429 {
            return AppError("source_blocked", message.isEmpty ? "too many requests" : message,
                            retryAfterSeconds: retryAfter.flatMap { Int($0.trimmingCharacters(in: .whitespaces)) })
        }
        if detail != nil { return AppError("server_error", "\(status) \(code ?? ""): \(message)") }
        return AppError("server_error", "HTTP \(status)")
    }

    static func transportError(_ e: Error) -> AppError {
        guard let u = e as? URLError else { return AppError("network_unreachable", "\(e)") }
        switch u.code {
        case .serverCertificateUntrusted, .serverCertificateHasBadDate, .serverCertificateNotYetValid,
             .serverCertificateHasUnknownRoot, .clientCertificateRejected, .secureConnectionFailed:
            return AppError("tls_untrusted", u.localizedDescription)
        case .timedOut:
            return AppError("network_timeout", u.localizedDescription)
        default:
            return AppError("network_unreachable", u.localizedDescription)
        }
    }
}
