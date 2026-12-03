import FabricLinkKit
import Foundation

/// The connection log as the app keeps it: the extension's lines, fetched once
/// a second while the tunnel runs (and the last lines of a failed session),
/// at most `max` lines across sessions.
@MainActor
final class LogStore: ObservableObject {
    struct Line: Identifiable, Equatable {
        let id: Int
        let time: Int64
        let text: String
    }

    @Published private(set) var lines: [Line] = []
    private let vpn: VPNController
    private let max: Int
    private var session = ""
    private var cursor: Int64 = 0
    private var next = 1
    private var timer: Timer?
    private var fetching = false

    init(vpn: VPNController, max: Int = 2000) {
        self.vpn = vpn
        self.max = max
        vpn.onFailureLog = { [weak self] l in self?.ingest(l) }
        timer = Timer.scheduledTimer(withTimeInterval: 1, repeats: true) { [weak self] _ in
            MainActor.assumeIsolated { self?.poll() }
        }
    }

    private func poll() {
        guard vpn.running, !fetching else { return }
        fetching = true
        Task {
            defer { fetching = false }
            let after = cursor
            guard let d = await vpn.request(.logs(after: after)),
                  let l = try? JSONDecoder().decode(ProviderLogs.self, from: d) else { return }
            ingest(l)
        }
    }

    /// Adds lines not seen yet (line numbers start again with each session).
    private func ingest(_ l: ProviderLogs) {
        if l.session != session {
            session = l.session
            cursor = 0
        }
        let fresh = l.entries.filter { $0.seq > cursor }
        guard !fresh.isEmpty else { return }
        cursor = fresh.last!.seq
        for e in fresh {
            lines.append(Line(id: next, time: e.time, text: e.line))
            next += 1
        }
        if lines.count > max { lines.removeFirst(lines.count - max) }
    }

    /// Everything, one line each with the local time.
    func text(_ subset: [Line]? = nil) -> String {
        (subset ?? lines).map { "\(clock($0.time)) \($0.text)" }.joined(separator: "\n")
    }
}

/// Local wall-clock time "14:03:27" of epoch milliseconds.
func clock(_ ms: Int64) -> String {
    let f = DateFormatter()
    f.locale = Locale(identifier: "en_US_POSIX")
    f.dateFormat = "HH:mm:ss"
    return f.string(from: Date(timeIntervalSince1970: TimeInterval(ms) / 1000))
}
