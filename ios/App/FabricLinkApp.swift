import FabricLinkKit
import SwiftUI

@main
struct FabricLinkApp: App {
    @StateObject private var model: AppModel
    @Environment(\.scenePhase) private var phase
    @State private var refresher: Task<Void, Never>?

    init() {
        let dir = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        let tunnel = VPNController()
        _model = StateObject(wrappedValue: AppModel(
            api: ClientAPI(),
            store: SettingsStore(url: dir.appendingPathComponent("settings.json")),
            credentials: KeychainCredentials(keychain: Keychain(accessGroup: AppInfo.keychainGroup)),
            tunnel: tunnel,
            defaultServer: AppInfo.defaultServer ?? "https://api.example.com"))
    }

    var body: some Scene {
        WindowGroup {
            RootView()
                .environmentObject(model)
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
