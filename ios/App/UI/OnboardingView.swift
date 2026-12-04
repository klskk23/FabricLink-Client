import FabricLinkKit
import SwiftUI

/// Two steps: the enterprise code (checked against the server), then the VPN account.
struct OnboardingView: View {
    @EnvironmentObject private var model: AppModel
    @State private var step = 1
    @State private var code = ""
    @State private var nodeCount = 0
    @State private var username = ""
    @State private var password = ""
    @State private var busy = false
    @State private var error: UIError?
    @FocusState private var focus: Field?
    enum Field { case code, user, password }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 20) {
                HStack(spacing: 12) {
                    Image("Brand").resizable().frame(width: 44, height: 44)
                    VStack(alignment: .leading) {
                        Text(L("onboarding_welcome")).font(.headline)
                        Text(L("onboarding_step", step, 2)).font(.subheadline).foregroundStyle(.secondary)
                    }
                }
                .padding(.top, 24)
                if step == 1 { enterpriseStep } else { accountStep }
            }
            .padding(24)
            .frame(maxWidth: 520)
            .frame(maxWidth: .infinity)
        }
        .background(Color(.systemGroupedBackground))
        .onAppear { focus = .code }
    }

    private var enterpriseStep: some View {
        Card {
            Text(L("onboarding_enterprise_title")).font(.title2.bold())
            TextField(L("onboarding_enterprise"), text: $code)
                .textInputAutocapitalization(.never).autocorrectionDisabled()
                .textFieldStyle(.roundedBorder)
                .focused($focus, equals: .code)
                .submitLabel(.next)
                .onSubmit(next)
                .accessibilityIdentifier("enterprise-code")
            ErrorText(error: error)
            Button(action: next) {
                Text(busy ? L("onboarding_checking") : L("onboarding_next")).frame(maxWidth: .infinity)
            }
            .accessibilityIdentifier("onboarding-next")
            .buttonStyle(.borderedProminent).controlSize(.large)
            .disabled(busy || code.trimmingCharacters(in: .whitespaces).isEmpty)
        }
    }

    private var accountStep: some View {
        Card {
            Text(L("onboarding_account_title")).font(.title2.bold())
            Text(String.localizedStringWithFormat(L("onboarding_summary"), code.trimmingCharacters(in: .whitespaces), nodeCount))
                .font(.subheadline).foregroundStyle(.secondary)
            TextField(L("username"), text: $username)
                .textInputAutocapitalization(.never).autocorrectionDisabled()
                .textContentType(.username)
                .textFieldStyle(.roundedBorder)
                .focused($focus, equals: .user)
                .submitLabel(.next)
                .onSubmit { focus = .password }
                .accessibilityIdentifier("username")
            PasswordField(title: L("password"), text: $password)
                .textFieldStyle(.roundedBorder)
                .focused($focus, equals: .password)
                .submitLabel(.done)
                .onSubmit(finish)
            ErrorText(error: error)
            HStack {
                Button(L("common_back")) {
                    step = 1
                    error = nil
                }
                .disabled(busy)
                Spacer()
                Button(action: finish) {
                    Text(busy ? L("onboarding_saving") : L("onboarding_finish")).frame(minWidth: 120)
                }
                .accessibilityIdentifier("onboarding-finish")
                .buttonStyle(.borderedProminent).controlSize(.large)
                .disabled(busy || username.trimmingCharacters(in: .whitespaces).isEmpty || password.isEmpty)
            }
        }
    }

    private func next() {
        run($busy, $error) {
            nodeCount = try await model.onboardEnterprise(code)
            step = 2
            focus = .user
        }
    }

    private func finish() {
        run($busy, $error) { try await model.onboardCredentials(username: username, password: password) }
    }
}
