import FabricLinkKit
import SwiftUI

@main
struct FabricLinkApp: App {
    @StateObject private var model: AppModel
    @StateObject private var logs: LogStore
    @StateObject private var diag: DiagnosticsModel
    @Environment(\.scenePhase) private var phase
    @State private var refresher: Task<Void, Never>?

    init() {
        let dir = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        let tunnel = VPNController()
        _logs = StateObject(wrappedValue: LogStore(vpn: tunnel))
        _diag = StateObject(wrappedValue: DiagnosticsModel(vpn: tunnel))
        let keychain = Keychain(accessGroup: AppInfo.keychainGroup)
        // Asks before connecting whether another device of the account is on the node (at most 3 s).
        #if DEBUG
        if UITestMode.on {
            _model = StateObject(wrappedValue: UITestMode.model())
            return
        }
        #endif
        let usage = UsageReporter(status: { TunnelStatus() }, target: { nil }, http: URLSessionUsageHTTP(timeout: 3),
                                  device: DeviceInfo.usageDevice(systemID: systemID(keychain), clientVersion: AppInfo.version),
                                  store: KeychainUsageStore(keychain: keychain))
        _model = StateObject(wrappedValue: AppModel(
            api: ClientAPI(),
            store: SettingsStore(url: dir.appendingPathComponent("settings.json")),
            credentials: KeychainCredentials(keychain: Keychain(accessGroup: AppInfo.keychainGroup)),
            tunnel: tunnel,
            defaultServer: AppInfo.defaultServer ?? "https://api.example.com",
            otherDevice: { target, node in
                await Task.detached { (try? usage.conflicts(target, node: node))?.first?.name }.value
            }))
    }

    var body: some Scene {
        WindowGroup {
            RootView()
                .environmentObject(model)
                .environmentObject(logs)
                .environmentObject(diag)
                .tint(Color("AccentColor"))
        }
        .onChange(of: phase) { p in
            // Refresh the node list while the app is in front (at once, then every 30 minutes).
            if p == .active, refresher == nil {
                refresher = model.startAutoRefresh()
            } else if p != .active {
                refresher?.cancel()
                refresher = nil
            }
        }
    }
}
