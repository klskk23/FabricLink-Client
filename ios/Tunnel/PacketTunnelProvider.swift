import FabricLinkKit
import Foundation
import Network
import NetworkExtension
import os

/// The packet tunnel: runs OpenVPN3 Core under the tunnel supervisor and
/// answers the app's status and log requests.
final class PacketTunnelProvider: NEPacketTunnelProvider, @unchecked Sendable {
    private let log = LogBuffer()
    private let session = UUID().uuidString
    private let infoLock = NSLock()
    private var info = TunnelInfo()
    private lazy var supervisor = TunnelSupervisor(log: log)
    private lazy var bridge = PacketBridge(flow: packetFlow)
    private let pathMonitor = NWPathMonitor()
    private let networks = NetworkChangeTracker()
    private let lock = NSLock()
    private var startCompletion: ((Error?) -> Void)?
    private var stopping = false
    private lazy var marker = FailureMarker(store: Keychain(accessGroup: AppInfo.keychainGroup))
    private var markerKey = ""
    private var usage: UsageReporter?
    private var usageTimer: DispatchSourceTimer?
    private let usageQueue = DispatchQueue(label: "fabriclink.usage")
    private let oslog = Logger(subsystem: "com.fancywan.fabriclink.tunnel", category: "tunnel")

    override func startTunnel(options: [String: NSObject]?, completionHandler: @escaping (Error?) -> Void) {
        guard let proto = protocolConfiguration as? NETunnelProviderProtocol,
              let cfg = TunnelConfig(providerConfiguration: proto.providerConfiguration) else {
            completionHandler(TunnelError("invalid_request", "missing tunnel configuration").nsError)
            return
        }
        guard let password = Keychain(accessGroup: AppInfo.keychainGroup).get(cfg.passwordAccount) else {
            completionHandler(TunnelError("no_credentials", "no saved password").nsError)
            return
        }
        // A permanent failure of this profile, account and password is not retried
        // by a system-started (on-demand) connection; connecting from the app clears it.
        markerKey = FailureMarker.key(profile: cfg.profile, username: cfg.username, password: password)
        if let e = marker.failure(for: markerKey) {
            log.add("fabriclink: not connecting: the last attempt failed with \(e.code); connect from the app to try again")
            completionHandler(e.nsError)
            return
        }
        lock.withLock { startCompletion = completionHandler }
        supervisor.onStatus = { [weak self] st in self?.statusChanged(st) }
        log.sink = { [oslog] e in oslog.log("\(e.line, privacy: .public)") }
        startUsage(cfg)
        let req = ConnectRequest(profile: cfg.profile, username: cfg.username, password: password, node: cfg.node)
        let version = "FabricLink \(AppInfo.version) iOS"
        if let e = supervisor.connect(req, factory: { [unowned self] r, l in
            OpenVPNEngine(req: r, listener: l, provider: self, bridge: bridge, guiVersion: version) { [weak self] i in
                guard let self else { return }
                self.infoLock.withLock { self.info = i }
            }
        }) {
            finishStart(e.nsError)
            return
        }
        pathMonitor.pathUpdateHandler = { [weak self] path in self?.pathChanged(path) }
        pathMonitor.start(queue: DispatchQueue(label: "fabriclink.path"))
    }

    override func stopTunnel(with reason: NEProviderStopReason, completionHandler: @escaping () -> Void) {
        log.add("fabriclink: stopping (reason \(reason.rawValue))")
        lock.withLock { stopping = true }
        pathMonitor.cancel()
        // Off the provider's queue, which delivers the tunnel settings' completion.
        DispatchQueue.global().async { [self] in
            supervisor.disconnect()
            _ = supervisor.waitIdle(timeout: 8)
            // Report the session's end before the extension goes away (best effort, at most 3 s).
            usageTimer?.cancel()
            if let u = usage {
                let done = DispatchSemaphore(value: 0)
                usageQueue.async {
                    u.step()
                    u.upload()
                    done.signal()
                }
                _ = done.wait(timeout: .now() + 3)
            }
            completionHandler()
        }
    }

    override func handleAppMessage(_ messageData: Data, completionHandler: ((Data?) -> Void)?) {
        guard let req = try? JSONDecoder().decode(ProviderRequest.self, from: messageData) else {
            completionHandler?(nil)
            return
        }
        switch req {
        case .status:
            completionHandler?(try? JSONEncoder().encode(supervisor.status))
        case .logs(let after):
            completionHandler?(try? JSONEncoder().encode(ProviderLogs(session: session, entries: log.after(after, limit: 500))))
        case .tunnelInfo:
            completionHandler?(try? JSONEncoder().encode(infoLock.withLock { info }))
        }
    }

    private func statusChanged(_ st: TunnelStatus) {
        switch st.state {
        case .connected:
            finishStart(nil)
        case .failed:
            let failure = st.error ?? TunnelError("openvpn_error", "connection failed")
            marker.record(failure, key: markerKey)
            let e = failure.nsError(log: ProviderLogs(session: session, entries: log.tail(100)))
            if !finishStart(e) { cancelTunnelWithError(e) }
        case .idle:
            finishStart(TunnelError("not_connected", "disconnected").nsError)
        case .reconnecting:
            reasserting = true
        default:
            break
        }
        if st.state == .connected { reasserting = false }
    }

    /// Usage reports and the take-over check, for enterprises that take reports.
    private func startUsage(_ cfg: TunnelConfig) {
        guard let target = cfg.usage else { return }
        let keychain = Keychain(accessGroup: AppInfo.keychainGroup)
        let u = UsageReporter(status: { [supervisor] in supervisor.status }, target: { target },
                              http: URLSessionUsageHTTP(timeout: 10),
                              device: DeviceInfo.usageDevice(systemID: systemID(keychain), clientVersion: AppInfo.version),
                              store: KeychainUsageStore(keychain: keychain), log: { [log] in log.add($0) })
        usage = u
        supervisor.takeOverCheck = { [weak self] node, lost in
            u.tookOver(node: node.id, lostAt: lost, stopped: { self?.lock.withLock { self?.stopping } ?? true }).map {
                TunnelError("in_use_elsewhere", "the account connected to this node on another device", detail: $0.name)
            }
        }
        let t = DispatchSource.makeTimerSource(queue: usageQueue)
        t.schedule(deadline: .now() + 1, repeating: 1)
        t.setEventHandler { if u.step() { u.upload() } }
        t.resume()
        usageTimer = t
    }

    /// Completes startTunnel once; false when it was already completed.
    @discardableResult
    private func finishStart(_ error: Error?) -> Bool {
        let c: ((Error?) -> Void)? = lock.withLock {
            let c = startCompletion
            startCompletion = nil
            return c
        }
        c?(error)
        return c != nil
    }

    /// Reconnects at once when the underlying network changes (e.g. Wi-Fi to cellular).
    private func pathChanged(_ path: Network.NWPath) {
        let iface = path.status == .satisfied ? path.availableInterfaces.first(where: { $0.type != .other })?.name : nil
        if lock.withLock({ networks.update(iface) }) { supervisor.networkChanged() }
    }
}
