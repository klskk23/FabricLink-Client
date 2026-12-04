import CryptoKit
import Foundation

/// Where and as whom usage is reported (set when the enterprise asks for reports).
public struct UsageTarget: Codable, Equatable, Sendable {
    public var server: String
    public var enterprise: String
    public var username: String
    public init(server: String, enterprise: String, username: String) {
        self.server = server; self.enterprise = enterprise; self.username = username
    }
}

/// This device as the server lists it. `systemID` makes a reinstall register as
/// the same device; it is only sent hashed.
public struct UsageDevice: Sendable {
    public var name: String
    public var platform: String
    public var osVersion: String
    public var clientVersion: String
    public var systemID: String
    public init(name: String, platform: String, osVersion: String, clientVersion: String, systemID: String) {
        self.name = name; self.platform = platform; self.osVersion = osVersion; self.clientVersion = clientVersion; self.systemID = systemID
    }
}

/// Another device of the same account on a node; `startedAt` in epoch ms.
public struct UsageConflict: Equatable, Sendable {
    public let name: String
    public let platform: String
    public let startedAt: Int64
}

/// HTTP POST of a JSON body (blocking); returns the status and the response body.
public protocol UsageHTTP: Sendable {
    func post(_ url: String, token: String?, json: Data) throws -> (Int, Data)
}

/// Where device ids and tokens are kept (the shared keychain in the app and extension).
public protocol UsageDeviceStore: Sendable {
    func load() -> [String: [String: String]]
    func save(_ all: [String: [String: String]])
}

/// Reports VPN usage to the FabricLink server for enterprises that ask for it,
/// like the desktop service and Android: a session event when the tunnel comes
/// up or goes down, and per-minute traffic uploaded every 5 minutes. Data waits
/// in memory (at most 24 hours) while the server is unreachable. Failures are
/// only logged; reporting never affects the tunnel.
public final class UsageReporter: @unchecked Sendable {
    public static let uploadEveryMs: Int64 = 5 * 60_000
    public static let eventDelayMs: Int64 = 3_000
    public static let maxQueue = 24 * 60
    public static let kickPollsMs: [Int64] = [0, 3_000, 6_000]
    static let maxEvents = 200
    static let maxPerUpload = 26 * 60

    struct Event { let t: Int64, k: String, s: String, node: String?, ip: String?, u: String? }
    struct Minute { let s: String, t: Int64, m: [Int64] }

    private let status: () -> TunnelStatus
    private let target: () -> UsageTarget?
    private let http: UsageHTTP
    private let device: UsageDevice
    private let store: UsageDeviceStore
    private let clock: () -> Int64
    private let log: (String) -> Void
    private let allowHTTP: Bool

    private let lock = NSLock()
    /// Serializes registration (load, register, save) and forgetting.
    private let credLock = NSLock()
    private var current: UsageTarget?
    private var off = false
    private var key: String?
    private var minStart: Int64 = 0
    private var baseRx: Int64 = 0, baseTx: Int64 = 0, lastRx: Int64 = 0, lastTx: Int64 = 0
    private var peakRx: Int64 = 0, peakTx: Int64 = 0
    private var events: [Event] = []
    private var minutes: [Minute] = []
    private var due: Int64 = 0 // epoch ms of the next upload; 0 = none

    public init(status: @escaping () -> TunnelStatus, target: @escaping () -> UsageTarget?, http: UsageHTTP,
                device: UsageDevice, store: UsageDeviceStore, clock: @escaping () -> Int64 = nowMillis,
                log: @escaping (String) -> Void = { _ in }, allowHTTP: Bool = false) {
        self.status = status
        self.target = target
        self.http = http
        self.device = device
        self.store = store
        self.clock = clock
        self.log = log
        self.allowHTTP = allowHTTP
    }

    var queuedMinutes: Int { lock.withLock { minutes.count } }
    public var isOff: Bool { lock.withLock { off } }

    /// Takes one sample (call every second); true when an upload is due.
    @discardableResult
    public func step() -> Bool {
        let st = status()
        let now = clock()
        return lock.withLock {
            let up = st.state == .connected
            if up && key == nil {
                let t = target().flatMap { valid($0) ? $0 : nil }
                if t != current { events.removeAll(); minutes.removeAll() }
                current = t
                off = false
                guard let t else { return false }
                let k = Self.newKey()
                key = k
                minStart = now / 60_000 * 60
                baseRx = st.rxBytes; baseTx = st.txBytes; lastRx = st.rxBytes; lastTx = st.txBytes
                peakRx = 0; peakTx = 0
                events.append(Event(t: now / 1000, k: "up", s: k, node: st.node?.id, ip: st.tunnelIp, u: t.username))
                soon(now)
            } else if up {
                if off || current == nil { return false }
                if st.rxBytes < lastRx || st.txBytes < lastTx { baseRx = 0; baseTx = 0 }
                lastRx = st.rxBytes; lastTx = st.txBytes
                peakRx = max(peakRx, st.rxRate); peakTx = max(peakTx, st.txRate)
                let m = now / 60_000 * 60
                if m > minStart { closeMinute(); minStart = m }
            } else if let k = key {
                if !off {
                    closeMinute()
                    events.append(Event(t: now / 1000, k: "down", s: k, node: nil, ip: nil, u: nil))
                    soon(now)
                }
                key = nil
            }
            if due == 0 && !minutes.isEmpty { due = now + Self.uploadEveryMs }
            return due != 0 && now >= due
        }
    }

    private func closeMinute() {
        minutes.append(Minute(s: key!, t: minStart, m: [lastRx - baseRx, lastTx - baseTx, peakRx, peakTx]))
        if minutes.count > Self.maxQueue { minutes.removeFirst(minutes.count - Self.maxQueue) }
        baseRx = lastRx; baseTx = lastTx; peakRx = 0; peakTx = 0
    }

    private func soon(_ now: Int64) {
        let at = now + Self.eventDelayMs
        if due == 0 || at < due { due = at }
    }

    /// Sends what is queued; on failure it is kept for the next period.
    public func upload() {
        let snap: (UsageTarget, [Event], [Minute])? = lock.withLock {
            due = clock() + Self.uploadEveryMs
            guard let t = current else { return nil }
            if off || (events.isEmpty && minutes.isEmpty) {
                if events.isEmpty && minutes.isEmpty { due = 0 }
                return nil
            }
            return (t, Array(events.prefix(Self.maxEvents)), Array(minutes.prefix(Self.maxPerUpload)))
        }
        guard let (t, evs, mins) = snap else { return }
        let code: Int
        do {
            code = try send(t, evs, mins)
        } catch {
            log("usage: upload failed: \(error)")
            return
        }
        lock.withLock {
            if code == 403 {
                log("usage: reporting is off for this enterprise")
                off = true; events.removeAll(); minutes.removeAll(); due = 0
                return
            }
            if code == 429 || code >= 500 || code == 0 {
                log("usage: upload: HTTP \(code)")
                return
            }
            if code >= 400 { log("usage: upload rejected (\(code)); dropping it") }
            guard current == t else { return }
            events.removeFirst(min(evs.count, events.count))
            minutes.removeFirst(min(mins.count, minutes.count))
            if events.isEmpty && minutes.isEmpty { due = 0 }
        }
    }

    private func send(_ t: UsageTarget, _ evs: [Event], _ mins: [Minute]) throws -> Int {
        guard let creds = try credentials(t) else { return 403 }
        var body: [String: Any] = ["device": creds.device, "now": clock() / 1000, "username": t.username,
                                   "client_version": device.clientVersion, "os_version": device.osVersion]
        if !evs.isEmpty {
            body["events"] = evs.map { e -> [String: Any] in
                var o: [String: Any] = ["t": e.t, "k": e.k, "s": e.s]
                if let n = e.node { o["node"] = n }
                if let i = e.ip { o["ip"] = i }
                if let u = e.u { o["u"] = u }
                return o
            }
        }
        if !mins.isEmpty {
            var runs: [[String: Any]] = []
            var runEnd: Int64 = 0
            var runKey = ""
            for m in mins {
                if runs.isEmpty || runKey != m.s || runEnd != m.t {
                    runs.append(["s": m.s, "t": m.t, "m": [[Int64]]()])
                    runKey = m.s
                }
                var r = runs[runs.count - 1]
                r["m"] = (r["m"] as! [[Int64]]) + [m.m]
                runs[runs.count - 1] = r
                runEnd = m.t + 60
            }
            body["samples"] = runs
        }
        let (code, _) = try http.post("\(t.server)/client/v1/telemetry", token: creds.token,
                                      json: try JSONSerialization.data(withJSONObject: body))
        if code == 404 || code == 401 {
            forget(t)
            throw AppError("device_unknown", "device no longer known (HTTP \(code))")
        }
        return code
    }

    /// The device id and token for `t`, registering first; nil when the server has reporting off.
    private func credentials(_ t: UsageTarget) throws -> (device: String, token: String)? {
        credLock.lock()
        defer { credLock.unlock() }
        var all = store.load()
        let k = Self.credKey(t)
        if let c = all[k], let d = c["device"], let tok = c["token"] { return (d, tok) }
        var reg: [String: Any] = ["enterprise": t.enterprise, "username": t.username, "name": device.name,
                                  "platform": device.platform, "os_version": device.osVersion,
                                  "client_version": device.clientVersion]
        if let fp = Self.fingerprint(device.systemID, t) { reg["fingerprint"] = fp }
        let (code, raw) = try http.post("\(t.server)/client/v1/devices", token: nil, json: try JSONSerialization.data(withJSONObject: reg))
        if code == 403 { return nil }
        guard code == 201, let o = try? JSONSerialization.jsonObject(with: raw) as? [String: Any],
              let id = o["device"] as? String, let tok = o["token"] as? String else {
            throw AppError("server_error", "register: HTTP \(code)")
        }
        all[k] = ["device": id, "token": tok]
        store.save(all)
        return (id, tok)
    }

    /// Where reports go now, or nil when this enterprise does not take them.
    public func currentTarget() -> UsageTarget? { target().flatMap { valid($0) ? $0 : nil } }

    /// The other devices of `t`'s account connected to `node` now (nodes allow
    /// one client per account). Blocking; empty when reporting is off.
    public func conflicts(_ t: UsageTarget, node: String) throws -> [UsageConflict] {
        guard valid(t), !node.isEmpty, let creds = try credentials(t) else { return [] }
        let body: [String: Any] = ["device": creds.device, "node": node, "username": t.username]
        let (code, raw) = try http.post("\(t.server)/client/v1/conflicts", token: creds.token, json: try JSONSerialization.data(withJSONObject: body))
        if code == 404 || code == 401 {
            forget(t)
            throw AppError("device_unknown", "device no longer known (HTTP \(code))")
        }
        guard code == 200, let o = try? JSONSerialization.jsonObject(with: raw) as? [String: Any],
              let list = o["devices"] as? [[String: Any]] else { return [] }
        return list.map {
            UsageConflict(name: $0["name"] as? String ?? "", platform: $0["platform"] as? String ?? "",
                          startedAt: Self.parseTime($0["started_at"] as? String))
        }
    }

    /// The device that connected to `node` as this account around `lostAt` (when
    /// the tunnel was lost), or nil. Polls for up to ~6 s: a device that just
    /// connected reports so ~3 s after it is up.
    public func tookOver(node: String, lostAt: Int64, sleep: (Int64) -> Void = { Thread.sleep(forTimeInterval: Double($0) / 1000) },
                         stopped: () -> Bool = { false }) -> UsageConflict? {
        guard let t = currentTarget(), !isOff else { return nil }
        let start = clock()
        for at in Self.kickPollsMs {
            let wait = at - (clock() - start)
            if wait > 0 { sleep(wait) }
            if stopped() { return nil }
            do {
                if let c = try conflicts(t, node: node).first(where: { $0.startedAt > lostAt - 2 * 60_000 }) { return c }
            } catch {
                log("usage: take-over check: \(error)")
            }
        }
        return nil
    }

    private func forget(_ t: UsageTarget) {
        credLock.lock()
        defer { credLock.unlock() }
        var all = store.load()
        all.removeValue(forKey: Self.credKey(t))
        store.save(all)
    }

    private func valid(_ t: UsageTarget) -> Bool {
        guard let u = URLComponents(string: t.server), let host = u.host, !host.isEmpty, u.user == nil,
              !t.enterprise.isEmpty, !t.username.isEmpty else { return false }
        return u.scheme == "https" || (u.scheme == "http" && (allowHTTP || host == "127.0.0.1" || host == "localhost"))
    }

    static func newKey() -> String {
        (0..<8).map { _ in String(format: "%02x", UInt8.random(in: 0...255)) }.joined()
    }

    /// One device per server, enterprise and VPN account.
    static func credKey(_ t: UsageTarget) -> String {
        SHA256.hash(data: Data("\(t.server)\u{0}\(t.enterprise)\u{0}\(t.username)".utf8)).prefix(16).map { String(format: "%02x", $0) }.joined()
    }

    /// SHA-256 of the system id, server, enterprise and VPN username, each followed by a newline (same as the other clients).
    public static func fingerprint(_ systemID: String, _ t: UsageTarget) -> String? {
        guard !systemID.isEmpty else { return nil }
        return SHA256.hash(data: Data("\(systemID)\n\(t.server)\n\(t.enterprise)\n\(t.username)\n".utf8)).map { String(format: "%02x", $0) }.joined()
    }

    static func parseTime(_ s: String?) -> Int64 {
        guard let s else { return 0 }
        let f = ISO8601DateFormatter()
        f.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        if let d = f.date(from: s) { return Int64(d.timeIntervalSince1970 * 1000) }
        f.formatOptions = [.withInternetDateTime]
        return f.date(from: s).map { Int64($0.timeIntervalSince1970 * 1000) } ?? 0
    }
}

/// UsageHTTP over URLSession (blocking; for the extension's and the app's background calls).
public struct URLSessionUsageHTTP: UsageHTTP {
    let timeout: TimeInterval
    public init(timeout: TimeInterval = 15) { self.timeout = timeout }

    public func post(_ url: String, token: String?, json: Data) throws -> (Int, Data) {
        guard let u = URL(string: url) else { throw AppError("invalid_server", "bad URL") }
        var req = URLRequest(url: u, timeoutInterval: timeout)
        req.httpMethod = "POST"
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        if let token { req.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization") }
        req.httpBody = json
        final class Result: @unchecked Sendable {
            var out: (Int, Data)?
            var failure: Error?
        }
        let r = Result()
        let done = DispatchSemaphore(value: 0)
        URLSession.shared.dataTask(with: req) { data, resp, error in
            if let error { r.failure = error } else { r.out = ((resp as? HTTPURLResponse)?.statusCode ?? 0, data ?? Data()) }
            done.signal()
        }.resume()
        done.wait()
        if let f = r.failure { throw f }
        return r.out ?? (0, Data())
    }
}

/// Device credentials as one JSON item in the shared keychain.
public struct KeychainUsageStore: UsageDeviceStore {
    let keychain: Keychain
    public init(keychain: Keychain) { self.keychain = keychain }
    static let account = "usage-devices"

    public func load() -> [String: [String: String]] {
        guard let s = keychain.get(Self.account), let d = s.data(using: .utf8),
              let o = try? JSONDecoder().decode([String: [String: String]].self, from: d) else { return [:] }
        return o
    }

    public func save(_ all: [String: [String: String]]) {
        guard let d = try? JSONEncoder().encode(all), let s = String(data: d, encoding: .utf8) else { return }
        try? keychain.set(s, for: Self.account)
    }
}

/// A random id for this phone, kept in its keychain (not migrated to another
/// device, kept across reinstalls): the fingerprint's system id.
public func systemID(_ keychain: Keychain) -> String {
    if let id = keychain.get("system-id"), !id.isEmpty { return id }
    let id = UUID().uuidString.lowercased()
    try? keychain.set(id, for: "system-id")
    return keychain.get("system-id") ?? id
}
