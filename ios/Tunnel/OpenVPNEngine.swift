import FabricLinkKit
import FLOpenVPN
import Foundation
import NetworkExtension

/// One OpenVPN3 Core session (FLOpenVPNClient) for the tunnel supervisor.
final class OpenVPNEngine: NSObject, Engine, FLOpenVPNClientDelegate, @unchecked Sendable {
    private let req: ConnectRequest
    private weak var listener: EngineListener?
    private weak var provider: NEPacketTunnelProvider?
    private let bridge: PacketBridge
    private let guiVersion: String
    private let lock = NSLock()
    private var closed = false
    private var client: FLOpenVPNClient!

    init(req: ConnectRequest, listener: EngineListener, provider: NEPacketTunnelProvider, bridge: PacketBridge, guiVersion: String) {
        self.req = req
        self.listener = listener
        self.provider = provider
        self.bridge = bridge
        self.guiVersion = guiVersion
        super.init()
        client = FLOpenVPNClient(delegate: self)
    }

    func run() -> EngineResult {
        if let e = client.loadProfile(req.profile, guiVersion: guiVersion) { return .configError(e) }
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

    func close() {
        lock.withLock { closed = true }
        bridge.detach()
    }

    // MARK: FLOpenVPNClientDelegate (core thread)

    func openVPNClient(_ client: FLOpenVPNClient, establishTunnel settings: FLTunnelSettings) -> Bool {
        guard let provider else { return false }
        if let v4 = settings.addresses.first(where: { !$0.ipv6 }) { listener?.onTunnelAddress(v4.address) }
        let done = DispatchSemaphore(value: 0)
        var failure: Error?
        provider.setTunnelNetworkSettings(NetworkSettings.make(settings)) { error in
            failure = error
            done.signal()
        }
        done.wait()
        if let failure {
            listener?.onLog("fabriclink: tunnel settings rejected: \(failure.localizedDescription)")
            return false
        }
        return true
    }

    func openVPNClient(_ client: FLOpenVPNClient, event name: String, info: String, error: Bool, fatal: Bool) {
        // The packet socket exists once the core has established the tunnel.
        if name == "CONNECTED", client.packetDescriptor >= 0 { bridge.attach(client.packetDescriptor) }
        listener?.onEvent(name: name, error: error, fatal: fatal, info: info)
    }

    func openVPNClient(_ client: FLOpenVPNClient, log line: String) {
        listener?.onLog(line)
    }
}
