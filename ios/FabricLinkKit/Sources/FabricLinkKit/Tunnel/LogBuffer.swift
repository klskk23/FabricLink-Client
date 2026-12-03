import Foundation

/// The recent connection log, numbered so the app can page through it and follow new lines.
public final class LogBuffer: @unchecked Sendable {
    public struct Entry: Codable, Equatable, Sendable {
        public let seq: Int64
        public let time: Int64
        public let line: String
    }

    private let max: Int
    private let clock: () -> Int64
    private let lock = NSLock()
    private var entries: [Entry] = []
    private var last: Int64 = 0

    /// Optional mirror of every line (e.g. a file shared with the app).
    public var sink: ((Entry) -> Void)?

    public init(max: Int = 2000, clock: @escaping () -> Int64 = nowMillis) {
        self.max = max
        self.clock = clock
    }

    /// Sequence number of the newest line (0 when empty).
    public var lastSeq: Int64 { lock.withLock { last } }

    public func add(_ line: String) {
        let e: Entry = lock.withLock {
            last += 1
            let e = Entry(seq: last, time: clock(), line: line)
            entries.append(e)
            if entries.count > max { entries.removeFirst(entries.count - max) }
            return e
        }
        sink?(e)
    }

    /// Up to `limit` entries with seq > `after`, oldest first (0 = no limit).
    public func after(_ after: Int64, limit: Int = 0) -> [Entry] {
        lock.withLock {
            let s = entries.filter { $0.seq > after }
            return limit > 0 ? Array(s.prefix(limit)) : s
        }
    }

    /// The last `n` entries.
    public func tail(_ n: Int) -> [Entry] { lock.withLock { Array(entries.suffix(n)) } }
}

/// Milliseconds since the epoch.
public func nowMillis() -> Int64 { Int64(Date().timeIntervalSince1970 * 1000) }
