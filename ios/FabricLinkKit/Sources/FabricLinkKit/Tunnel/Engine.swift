import Foundation

/// One OpenVPN3 Core session as the supervisor sees it (FLOpenVPNClient in the
/// extension, a fake in tests).
public protocol Engine: AnyObject {
    /// Loads the profile and credentials and runs the session until it ends (blocking).
    func run() -> EngineResult
    func stop()
    /// Asks the core to reconnect now (the underlying network changed).
    func reconnect()
    /// Holds the core's reconnection until `resume` (or `stop`).
    func pause(_ reason: String)
    func resume()
    /// Cumulative bytes received and sent, or nil when not available.
    func stats() -> (rx: Int64, tx: Int64)?
    /// Releases the core; called once after `run` returned.
    func close()
}

public enum EngineResult: Equatable {
    /// The profile or credentials were rejected before connecting.
    case configError(String)
    /// The session ended; `error` is the core's error flag.
    case ended(error: Bool, message: String)
}

/// Callbacks from the core, on its thread.
public protocol EngineListener: AnyObject {
    func onEvent(name: String, error: Bool, fatal: Bool, info: String)
    func onLog(_ line: String)
    func onTunnelAddress(_ ipv4: String)
}
