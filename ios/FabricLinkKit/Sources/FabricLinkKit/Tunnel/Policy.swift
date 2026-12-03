import Foundation

/// Wait before automatic restart `attempt` (1-based): 1 s, 2 s, 4 s ... at most 30 s, in milliseconds.
public func backoffMillis(_ attempt: Int) -> Int64 {
    min(Int64(1000) << Int64(min(max(attempt - 1, 0), 5)), 30_000)
}

/// What an OpenVPN3 Core event means for the tunnel state.
public enum EventEffect: Equatable {
    case none
    case connected
    case reconnecting
    /// The core stops and retrying cannot help.
    case fatal(TunnelError)
}

/// Maps an OpenVPN3 ClientAPI event (name, fatal flag, info text).
public func classifyEvent(_ name: String, fatal: Bool, info: String) -> EventEffect {
    switch name {
    case "CONNECTED": return .connected
    case "RECONNECTING": return .reconnecting
    default: break
    }
    if !fatal { return .none } // includes non-fatal errors: the core reconnects by itself
    switch name {
    case "AUTH_FAILED": return .fatal(TunnelError("auth_failed", "the server rejected the username or password"))
    case "DYNAMIC_CHALLENGE": return .fatal(TunnelError("unsupported_auth", "the server asked for unsupported credentials: \(name)"))
    default:
        let i = info.trimmingCharacters(in: .whitespacesAndNewlines)
        return .fatal(TunnelError("openvpn_error", i.isEmpty ? name : "\(name): \(i)"))
    }
}

/// Turns cumulative byte counters into rates, measured over at least `minWindowMs`
/// (same rule as the desktop service and Android).
public final class RateMeter {
    public struct Sample: Equatable {
        public let rxBytes: Int64, txBytes: Int64
        public let rxRate: Int64?, txRate: Int64?
    }

    private let minWindowMs: Int64
    private var lastAt: Int64 = -1
    private var lastRx: Int64 = 0
    private var lastTx: Int64 = 0

    public init(minWindowMs: Int64 = 500) { self.minWindowMs = minWindowMs }

    /// Rates are nil when this sample does not close a window (keep the previous rates).
    public func sample(rx: Int64, tx: Int64, nowMs: Int64) -> Sample {
        if lastAt < 0 || rx < lastRx || tx < lastTx {
            lastAt = nowMs; lastRx = rx; lastTx = tx
            return Sample(rxBytes: rx, txBytes: tx, rxRate: nil, txRate: nil)
        }
        let dt = nowMs - lastAt
        if dt < minWindowMs { return Sample(rxBytes: rx, txBytes: tx, rxRate: nil, txRate: nil) }
        let rr = (rx - lastRx) * 1000 / dt
        let tr = (tx - lastTx) * 1000 / dt
        lastAt = nowMs; lastRx = rx; lastTx = tx
        return Sample(rxBytes: rx, txBytes: tx, rxRate: rr, txRate: tr)
    }

    public func reset() { lastAt = -1 }
}

/// Decides when the underlying (non-VPN) network changed so the session
/// should reconnect at once instead of waiting for keepalive timeouts.
public final class NetworkChangeTracker {
    private var current: String?
    private var seen = false

    public init() {}

    /// Feed the current network (nil when none). Returns true to reconnect.
    public func update(_ network: String?) -> Bool {
        let prev = current
        let hadOne = seen
        current = network
        guard let network else { return false }
        seen = true
        return hadOne && network != prev
    }
}
