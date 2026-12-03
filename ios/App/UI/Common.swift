import SwiftUI

/// A rounded card like the other FabricLink apps' section cards.
struct Card<Content: View>: View {
    @ViewBuilder var content: Content
    var body: some View {
        VStack(alignment: .leading, spacing: 12) { content }
            .padding(16)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(Color(.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 20, style: .continuous))
    }
}

/// An error sentence with the technical message behind "Details".
struct ErrorText: View {
    let error: UIError?
    @State private var open = false
    var body: some View {
        if let e = error {
            VStack(alignment: .leading, spacing: 4) {
                Text(describe(e)).font(.callout).foregroundStyle(.red)
                if !e.message.isEmpty && e.message != describe(e) {
                    Button(open ? L("hide_details") : L("details")) { open.toggle() }.font(.caption)
                    if open { Text(e.message).font(.caption.monospaced()).foregroundStyle(.secondary).textSelection(.enabled) }
                }
            }
            .accessibilityIdentifier("error")
        }
    }
}

/// A password field with a show/hide button.
struct PasswordField: View {
    let title: String
    @Binding var text: String
    @State private var visible = false
    var body: some View {
        HStack {
            Group {
                if visible { TextField(title, text: $text) } else { SecureField(title, text: $text) }
            }
            .textInputAutocapitalization(.never)
            .autocorrectionDisabled()
            .textContentType(.password)
            Button { visible.toggle() } label: {
                Image(systemName: visible ? "eye.slash" : "eye")
            }
            .buttonStyle(.borderless)
            .accessibilityLabel(visible ? L("hide_password") : L("show_password"))
        }
    }
}

/// Runs an async action, turning thrown errors into a UIError.
@MainActor
func run(_ busy: Binding<Bool>, _ failure: Binding<UIError?>, _ action: @escaping () async throws -> Void) {
    guard !busy.wrappedValue else { return }
    busy.wrappedValue = true
    failure.wrappedValue = nil
    Task {
        do {
            try await action()
        } catch {
            failure.wrappedValue = UIError(error)
        }
        busy.wrappedValue = false
    }
}
