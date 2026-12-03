import SwiftUI

@main
struct FabricLinkApp: App {
    @StateObject private var vpn = VPNController()

    var body: some Scene {
        WindowGroup {
            ContentView().environmentObject(vpn)
        }
    }
}
