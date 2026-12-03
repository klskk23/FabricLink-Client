import Foundation

/// Limits shared with the desktop service. Requests outside a range are rejected, not clamped.
public enum Limits {
    public static let pingDefaultCount = 4
    public static let pingMaxCount = 100
    public static let pingDefaultIntervalMs = 1000
    public static let pingMinIntervalMs = 200
    public static let pingMaxIntervalMs = 10_000
    public static let pingDefaultSize = 56
    public static let pingMaxSize = 1400
    public static let pingDefaultTimeoutMs = 2000
    public static let pingMinTimeoutMs = 200
    public static let pingMaxTimeoutMs = 5000
    /// Continuous runs stop here.
    public static let pingMaxDurationMs: Int64 = 10 * 60 * 1000

    public static let traceDefaultHops = 30
    public static let traceMaxHops = 64
    public static let traceProbes = 3
    public static let traceProbeTimeoutMs: Int64 = 1500
    public static let traceMaxDurationMs: Int64 = 3 * 60 * 1000
    public static let traceNameTimeoutMs: Int64 = 1000
    public static let traceProbeSize = 32

    public static let dnsServerTimeoutMs: Int64 = 2000
    public static let dnsSystemTimeoutMs: Int64 = 5000
    public static let dnsMaxServers = 3
    public static let dnsMaxAnswers = 50
    public static let dnsMaxText = 512
    public static let resolveTimeoutMs: Int64 = 3000
    public static let defaultTtl = 64
    public static let maxTargetLength = 253
}

/// Error codes of diagnostics (thrown as `AppError`); the UI maps them to sentences.
public enum DiagCodes {
    public static let invalidRequest = "invalid_request"
    public static let invalidTarget = "invalid_target"
    public static let notFound = "dns_not_found"
    public static let dnsTimeout = "dns_timeout"
    public static let dnsError = "dns_error"
    public static let noAddress = "no_address"
    public static let noTunnelDns = "no_tunnel_dns"
    public static let noSystemDns = "no_system_dns"
    public static let permission = "permission"
    /// Route "tunnel" without a VPN.
    public static let notConnected = "not_connected"
    /// Route "local" without a non-VPN network.
    public static let noLocalNetwork = "no_local_network"
    public static let bindFailed = "bind_failed"
    public static let `internal` = "internal"
}

/// Which network a test uses: the system's routing, or a socket bound to the VPN or to the local network.
public enum Route: String, Sendable, CaseIterable { case auto, tunnel, local }

public enum PathKind: String, Sendable { case tunnel, local, unknown }

/// How traffic to a target left the device; `forced` when the socket was bound to a network.
public struct DiagPath: Equatable, Sendable {
    public var kind: PathKind
    public var iface: String?
    public var forced: Bool
    public init(_ kind: PathKind, iface: String? = nil, forced: Bool = false) {
        self.kind = kind; self.iface = iface; self.forced = forced
    }
}

public enum DnsType: Int, Sendable, CaseIterable {
    case a = 1, ns = 2, cname = 5, ptr = 12, mx = 15, txt = 16, aaaa = 28

    public var code: Int { rawValue }

    /// The record type's mnemonic, e.g. "AAAA".
    public var name: String {
        switch self {
        case .a: return "A"
        case .ns: return "NS"
        case .cname: return "CNAME"
        case .ptr: return "PTR"
        case .mx: return "MX"
        case .txt: return "TXT"
        case .aaaa: return "AAAA"
        }
    }
}

public enum Resolver: String, Sendable { case system, tunnel, custom }

public enum ResolverChoice: String, Sendable, CaseIterable { case system, tunnel, custom, compare }

public struct DnsRequest: Equatable, Sendable {
    public var target: String
    /// Nil: PTR for an IP, else A.
    public var type: DnsType?
    public var resolver: ResolverChoice
    public var server: String
    public var route: Route
    public init(target: String, type: DnsType? = nil, resolver: ResolverChoice = .system, server: String = "", route: Route = .auto) {
        self.target = target; self.type = type; self.resolver = resolver; self.server = server; self.route = route
    }
}

public struct DnsAnswer: Equatable, Sendable {
    public var name: String
    public var type: String
    public var ttl: Int64
    public var value: String
    public init(name: String, type: String, ttl: Int64, value: String) {
        self.name = name; self.type = type; self.ttl = ttl; self.value = value
    }
}

public struct DnsResult: Equatable, Sendable {
    public var resolver: Resolver
    public var server: String
    /// NOERROR, NXDOMAIN, SERVFAIL…; nil on error.
    public var rcode: String?
    public var answers: [DnsAnswer]
    public var durationMs: Double
    public var path: DiagPath
    public var error: AppError?
    public init(resolver: Resolver, server: String, rcode: String?, answers: [DnsAnswer], durationMs: Double, path: DiagPath, error: AppError? = nil) {
        self.resolver = resolver; self.server = server; self.rcode = rcode; self.answers = answers
        self.durationMs = durationMs; self.path = path; self.error = error
    }
}

public struct DnsResponse: Equatable, Sendable {
    public var target: String
    public var name: String
    public var type: DnsType
    public var results: [DnsResult]
    public init(target: String, name: String, type: DnsType, results: [DnsResult]) {
        self.target = target; self.name = name; self.type = type; self.results = results
    }
}

public enum ProbeStatus: String, Sendable { case reply, timeout, ttlExceeded = "ttl_exceeded", unreachable, error }

public struct ProbeResult: Equatable, Sendable {
    public var status: ProbeStatus
    public var from: String?
    public var rttMs: Double?
    public var ttl: Int?
    public init(_ status: ProbeStatus, from: String? = nil, rttMs: Double? = nil, ttl: Int? = nil) {
        self.status = status; self.from = from; self.rttMs = rttMs; self.ttl = ttl
    }
}

public struct PingRequest: Equatable, Sendable {
    public var target: String
    public var count: Int
    public var continuous: Bool
    public var intervalMs: Int
    public var size: Int
    public var timeoutMs: Int
    public var route: Route
    public init(target: String, count: Int = Limits.pingDefaultCount, continuous: Bool = false, intervalMs: Int = Limits.pingDefaultIntervalMs,
                size: Int = Limits.pingDefaultSize, timeoutMs: Int = Limits.pingDefaultTimeoutMs, route: Route = .auto) {
        self.target = target; self.count = count; self.continuous = continuous; self.intervalMs = intervalMs
        self.size = size; self.timeoutMs = timeoutMs; self.route = route
    }
}

public struct PingReply: Equatable, Sendable {
    public var seq: Int
    public var status: ProbeStatus
    public var rttMs: Double?
    public var ttl: Int?
    public var from: String?
    public init(seq: Int, status: ProbeStatus, rttMs: Double? = nil, ttl: Int? = nil, from: String? = nil) {
        self.seq = seq; self.status = status; self.rttMs = rttMs; self.ttl = ttl; self.from = from
    }
}

public struct TraceRequest: Equatable, Sendable {
    public var target: String
    public var maxHops: Int
    /// Reverse DNS per hop; off by default as on the desktop (it slows every hop down).
    public var resolveNames: Bool
    public var route: Route
    public init(target: String, maxHops: Int = Limits.traceDefaultHops, resolveNames: Bool = false, route: Route = .auto) {
        self.target = target; self.maxHops = maxHops; self.resolveNames = resolveNames; self.route = route
    }
}

public struct TraceProbe: Equatable, Sendable {
    public var status: ProbeStatus
    public var rttMs: Double?
    public var from: String?
    public init(_ status: ProbeStatus, rttMs: Double? = nil, from: String? = nil) {
        self.status = status; self.rttMs = rttMs; self.from = from
    }
}

public struct TraceHop: Equatable, Sendable {
    public var hop: Int
    public var address: String?
    public var hostname: String?
    public var probes: [TraceProbe]
    /// The target answered.
    public var reached: Bool
    public init(hop: Int, address: String?, hostname: String?, probes: [TraceProbe], reached: Bool) {
        self.hop = hop; self.address = address; self.hostname = hostname; self.probes = probes; self.reached = reached
    }
}

/// What a ping or traceroute runs against, known once the target is resolved.
public struct RunInfo: Equatable, Sendable {
    public var target: String
    public var address: String
    public var path: DiagPath
    public init(target: String, address: String, path: DiagPath) {
        self.target = target; self.address = address; self.path = path
    }
}

public enum RunEvent: Equatable, Sendable {
    case started(RunInfo)
    case reply(PingReply)
    case hop(TraceHop)
}

/// Checks ping options against `Limits`; nil when valid.
public func pingProblem(_ req: PingRequest) -> String? {
    if !req.continuous && !(1...Limits.pingMaxCount).contains(req.count) {
        return "count must be between 1 and \(Limits.pingMaxCount)"
    }
    if !(Limits.pingMinIntervalMs...Limits.pingMaxIntervalMs).contains(req.intervalMs) {
        return "interval must be between \(Limits.pingMinIntervalMs) and \(Limits.pingMaxIntervalMs) ms"
    }
    if !(0...Limits.pingMaxSize).contains(req.size) {
        return "size must be between 0 and \(Limits.pingMaxSize)"
    }
    if !(Limits.pingMinTimeoutMs...Limits.pingMaxTimeoutMs).contains(req.timeoutMs) {
        return "timeout must be between \(Limits.pingMinTimeoutMs) and \(Limits.pingMaxTimeoutMs) ms"
    }
    return nil
}
