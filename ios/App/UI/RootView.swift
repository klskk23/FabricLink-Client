import FabricLinkKit
import SwiftUI

struct RootView: View {
    @EnvironmentObject private var model: AppModel
    @AppStorage(PrivacyConsent.key) private var consent = ""

    var body: some View {
        if consent != PrivacyConsent.version {
            ConsentView()
        } else if model.state.onboarded {
            TabView {
                ConnectionView().tabItem { Label(L("nav_connection"), systemImage: "shield.lefthalf.filled") }
                DiagnosticsView().tabItem { Label(L("nav_diagnostics"), systemImage: "stethoscope") }
                LogsView().tabItem { Label(L("nav_logs"), systemImage: "list.bullet.rectangle") }
                SettingsView().tabItem { Label(L("nav_settings"), systemImage: "gearshape") }
            }
        } else {
            OnboardingView()
        }
    }
}
