import Darwin
import FabricLinkKit
import FLOpenVPN
import Foundation

/// The extension's OpenVPNEngine with a utun interface in place of the packet
/// tunnel provider: settings go to ifconfig/route, packets to the utun.
final class MacEngine: NSObject, Engine, FLOpenVPNClientDelegate, @unchecked Sendable {
    private let req: ConnectRequest
    private weak var listener: EngineListener?
    private let utun: Utun
    private let lock = NSLock()
    private var closed = false
    private var bridged = false
    private var client: FLOpenVPNClient!

    init(req: ConnectRequest, listener: EngineListener, utun: Utun) {
        self.req = req
        self.listener = listener
        self.utun = utun
        super.init()
        client = FLOpenVPNClient(delegate: self)
    }

    func run() -> EngineResult {
        if let e = client.loadProfile(req.profile, guiVersion: "FabricLink iOS e2e") { return .configError(e) }
        if let e = client.provideUsername(req.username, password: req.password) { return .configError(e) }
        let r = client.connect()
        return .ended(error: r.error, message: [r.status, r.message].filter { !$0.isEmpty }.joined(separator: ": "))
    }

    private func ifOpen(_ fn: () -> Void) { lock.withLock { if !closed { fn() } } }
    func stop() { ifOpen { client.stop() } }
    func reconnect() { ifOpen { client.reconnect(after: 0) } }
    func pause(_ reason: String) { ifOpen { client.pause(reason) } }
    func resume() { ifOpen { client.resume() } }
    func stats() -> (rx: Int64, tx: Int64)? { lock.withLock { closed ? nil : (client.bytesIn, client.bytesOut) } }
    func close() { lock.withLock { closed = true } }

    // MARK: FLOpenVPNClientDelegate (core thread)

    func openVPNClient(_ client: FLOpenVPNClient, establishTunnel s: FLTunnelSettings) -> Bool {
        for a in s.addresses where !a.ipv6 {
            listener?.onTunnelAddress(a.address)
            let r = sh("ifconfig \(utun.name) inet \(a.address) \(a.address) netmask \(mask(a.prefixLength)) up")
            if r.status != 0 { listener?.onLog("e2e: ifconfig failed: \(r.out)"); return false }
        }
        for r in s.routes where !r.ipv6 {
            // Already present after a reconnect with the same settings.
            sh("route -q -n add -net \(r.address)/\(r.prefixLength) -interface \(utun.name)")
        }
        if s.rerouteIPv4 { listener?.onLog("e2e: redirect-gateway ignored (the test routes single addresses)") }
        return true
    }

    func openVPNClient(_ client: FLOpenVPNClient, event name: String, info: String, error: Bool, fatal: Bool) {
        if name == "CONNECTED", client.packetDescriptor >= 0 {
            let attach: Bool = lock.withLock { let b = !bridged; bridged = true; return b }
            if attach {
                // Our own copy: the bridge ends when the session's socket pair is gone.
                let peer = dup(client.packetDescriptor)
                if peer >= 0 { utun.bridge(to: peer) }
            }
        }
        listener?.onEvent(name: name, error: error, fatal: fatal, info: info)
    }

    func openVPNClient(_ client: FLOpenVPNClient, log line: String) { listener?.onLog(line) }

    private func mask(_ prefix: Int) -> String {
        let p = max(0, min(32, prefix))
        let m: UInt32 = p == 0 ? 0 : ~UInt32(0) << UInt32(32 - p)
        return [24, 16, 8, 0].map { String((m >> UInt32($0)) & 0xff) }.joined(separator: ".")
    }
}
