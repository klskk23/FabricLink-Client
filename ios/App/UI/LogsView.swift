import SwiftUI
import UIKit

/// The connection log: search, copy, and following the newest line.
struct LogsView: View {
    @EnvironmentObject private var logs: LogStore
    @State private var query = ""
    @State private var follow = true
    @State private var copied = false

    var body: some View {
        let shown = query.isEmpty ? logs.lines : logs.lines.filter { $0.text.localizedCaseInsensitiveContains(query) }
        NavigationStack {
            Group {
                if logs.lines.isEmpty {
                    Text(L("logv_empty")).foregroundStyle(.secondary).frame(maxWidth: .infinity, maxHeight: .infinity)
                } else if shown.isEmpty {
                    Text(L("logv_no_match")).foregroundStyle(.secondary).frame(maxWidth: .infinity, maxHeight: .infinity)
                } else {
                    ScrollViewReader { proxy in
                        List(shown) { l in
                            Text("\(clock(l.time)) \(l.text)")
                                .font(.caption.monospaced())
                                .textSelection(.enabled)
                                .listRowInsets(EdgeInsets(top: 2, leading: 12, bottom: 2, trailing: 12))
                                .id(l.id)
                        }
                        .listStyle(.plain)
                        .onChange(of: logs.lines.last?.id) { _ in
                            if follow, query.isEmpty, let last = shown.last { proxy.scrollTo(last.id, anchor: .bottom) }
                        }
                        .onAppear { if let last = shown.last { proxy.scrollTo(last.id, anchor: .bottom) } }
                        .safeAreaInset(edge: .bottom) {
                            HStack {
                                Text(L("logv_line_count", shown.count, logs.lines.count)).font(.caption).foregroundStyle(.secondary)
                                Spacer()
                                Toggle(follow ? L("logv_following") : L("logv_paused"), isOn: $follow)
                                    .toggleStyle(.button).font(.caption)
                                if !follow {
                                    Button(L("logv_jump_latest")) {
                                        if let last = shown.last { proxy.scrollTo(last.id, anchor: .bottom) }
                                    }
                                    .font(.caption)
                                }
                            }
                            .padding(.horizontal, 12).padding(.vertical, 6)
                            .background(.bar)
                        }
                    }
                }
            }
            .navigationTitle(L("logv_title"))
            .navigationBarTitleDisplayMode(.inline)
            .searchable(text: $query, prompt: L("logv_search"))
            .toolbar {
                ToolbarItem(placement: .primaryAction) {
                    Button {
                        UIPasteboard.general.string = logs.text()
                        copied = true
                    } label: {
                        Label(L("logv_copy_all"), systemImage: "doc.on.doc")
                    }
                    .disabled(logs.lines.isEmpty)
                }
            }
            .alert(L("logv_copied"), isPresented: $copied) { Button("OK", role: .cancel) {} }
        }
    }
}
