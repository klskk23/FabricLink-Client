import FabricLinkKit
import SwiftUI

/// Account, automatic connection and version (diagnostics, logs and language follow in S4).
struct SettingsView: View {
    @EnvironmentObject private var model: AppModel
    @State private var switching = false
    @State private var confirmSignOut = false
    @State private var busy = false
    @State private var error: UIError?

    var body: some View {
        NavigationStack {
            Form {
                Section(L("settings_account")) {
                    LabeledContent(L("settings_enterprise"), value: model.state.enterprise ?? "–")
                    LabeledContent(L("settings_username"), value: model.state.username ?? "–")
                    Button(L("settings_switch_account")) { switching = true }
                    Button(busy ? L("settings_signing_out") : L("settings_sign_out"), role: .destructive) { confirmSignOut = true }
                        .disabled(busy)
                        .accessibilityIdentifier("sign-out")
                }
                Section(L("settings_connection")) {
                    Toggle(L("settings_auto_connect"), isOn: Binding(get: { model.state.autoConnect }, set: { on in
                        run($busy, $error) { try await model.setAutoConnect(on) }
                    }))
                    .accessibilityIdentifier("auto-connect")
                    ErrorText(error: error)
                }
                Section {
                    // iOS sets an app's language in the system Settings app.
                    Button {
                        if let u = URL(string: UIApplication.openSettingsURLString) { UIApplication.shared.open(u) }
                    } label: {
                        LabeledContent(L("settings_language"), value: L("settings_language_value"))
                    }
                    .foregroundStyle(.primary)
                }
                Section(L("settings_about")) {
                    LabeledContent(L("settings_version"), value: AppInfo.version)
                    // Required for the China mainland App Store; links to the MIIT filing site.
                    if let icp = AppInfo.icpNumber, let u = URL(string: "https://beian.miit.gov.cn/") {
                        Link(destination: u) { LabeledContent(L("settings_icp"), value: icp) }
                            .foregroundStyle(.primary)
                            .accessibilityIdentifier("icp")
                    }
                }
            }
            .navigationTitle(L("nav_settings"))
            .sheet(isPresented: $switching) { SwitchAccountSheet() }
            .confirmationDialog(L("settings_sign_out_title"), isPresented: $confirmSignOut, titleVisibility: .visible) {
                Button(L("settings_sign_out_confirm"), role: .destructive) {
                    run($busy, $error) { await model.logout() }
                }
                .accessibilityIdentifier("sign-out-confirm")
                Button(L("common_cancel"), role: .cancel) {}
            }
        }
    }
}

private struct SwitchAccountSheet: View {
    @EnvironmentObject private var model: AppModel
    @Environment(\.dismiss) private var dismiss
    @State private var username = ""
    @State private var password = ""
    @State private var busy = false
    @State private var error: UIError?

    var body: some View {
        let active = [.connecting, .connected, .reconnecting].contains(model.state.status.state)
        NavigationStack {
            Form {
                TextField(L("username"), text: $username).textInputAutocapitalization(.never).autocorrectionDisabled()
                PasswordField(title: L("password"), text: $password)
                ErrorText(error: error)
            }
            .navigationTitle(L("settings_switch_title"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button(L("common_cancel")) { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button(busy ? L("settings_switching") : (active ? L("settings_switch_save_reconnect") : L("settings_switch_save"))) {
                        run($busy, $error) {
                            try await model.switchAccount(username: username, password: password)
                            dismiss()
                        }
                    }
                    .disabled(busy || username.trimmingCharacters(in: .whitespaces).isEmpty || password.isEmpty)
                }
            }
            .onAppear { username = model.state.username ?? "" }
        }
    }
}
