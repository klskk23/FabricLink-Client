import FabricLinkKit
import SwiftUI

struct RootView: View {
    @EnvironmentObject private var model: AppModel

    var body: some View {
        if model.state.onboarded {
            TabView {
                ConnectionView().tabItem { Label(L("nav_connection"), systemImage: "shield.lefthalf.filled") }
                SettingsView().tabItem { Label(L("nav_settings"), systemImage: "gearshape") }
            }
        } else {
            OnboardingView()
        }
    }
}
