import FabricLinkKit
import SwiftUI

/// Privacy notice shown once before first use (App Review 5.4; PIPL), in every
/// region. Raising `version` (the policy's effective date) shows it again.
enum PrivacyConsent {
    static let version = "2026-12-16"
    static let key = "privacyConsent"

    /// The policy page on the built-in server, in the app's language.
    static var policyURL: URL? {
        guard let base = AppInfo.defaultServer else { return nil }
        let zh = Bundle.main.preferredLocalizations.first?.hasPrefix("zh") ?? false
        return URL(string: base.trimmingCharacters(in: CharacterSet(charactersIn: "/")) + (zh ? "/privacy" : "/privacy/en"))
    }
}

struct ConsentView: View {
    @AppStorage(PrivacyConsent.key) private var accepted = ""

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 20) {
                HStack(spacing: 12) {
                    Image("Brand").resizable().frame(width: 44, height: 44)
                    Text(L("consent_title")).font(.title2.bold())
                }
                .padding(.top, 24)
                Card {
                    Text(L("consent_intro"))
                    item("person.crop.circle", L("consent_account"))
                    item("iphone", L("consent_device"))
                    item("point.3.connected.trianglepath.dotted", L("consent_connection"))
                    item("server.rack", L("consent_node_logs"))
                    item("hand.raised", L("consent_not_collected"))
                    if let url = PrivacyConsent.policyURL {
                        Link(L("consent_policy"), destination: url).accessibilityIdentifier("consent-policy")
                    }
                }
                Button { accepted = PrivacyConsent.version } label: {
                    Text(L("consent_agree")).frame(maxWidth: .infinity)
                }
                .accessibilityIdentifier("consent-agree")
                .buttonStyle(.borderedProminent).controlSize(.large)
            }
            .padding(24)
            .frame(maxWidth: 520)
            .frame(maxWidth: .infinity)
        }
        .background(Color(.systemGroupedBackground))
    }

    private func item(_ icon: String, _ text: String) -> some View {
        Label { Text(text).font(.callout) } icon: { Image(systemName: icon).foregroundStyle(.tint) }
    }
}
