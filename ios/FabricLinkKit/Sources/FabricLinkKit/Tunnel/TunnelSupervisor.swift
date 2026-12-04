import Foundation

/// Runs at most one tunnel. OpenVPN3 Core reconnects by itself after network
/// errors; on top of that the supervisor restarts the session with backoff when
/// `run()` returns without a fatal error, and gives up on fatal ones
/// (AUTH_FAILED is never retried). Same behaviour as Android's TunnelManager.
public final class TunnelSupervisor: @unchecked Sendable {
    public typealias EngineFactory = (ConnectRequest, EngineListener) throws -> Engine

    private let log: LogBuffer
    private let backoff: (Int) -> Int64
    private let clock: () -> Int64
    private let statsInterval: TimeInterval
    private let stopTimeout: TimeInterval
    private let lock = NSLock()
    private var _status: TunnelStatus
    private var session: Session? // guarded by lock
    private let ticker = DispatchQueue(label: "fabriclink.stats")
    private let checker = DispatchQueue(label: "fabriclink.takeover")
    private let notify = DispatchQueue(label: "fabriclink.status")

    /// Every status change, in order, on a private queue.
    public var onStatus: ((TunnelStatus) -> Void)?

    /// Runs when a connected tunnel is lost, while the core's reconnection is
    /// paused (or before restarting it): an error ends the session instead,
    /// because another device of the same account took the node (nodes allow
    /// one client per account). Should return within about ten seconds.
    public var takeOverCheck: ((Node, Int64) -> TunnelError?)?

    public init(log: LogBuffer, backoff: @escaping (Int) -> Int64 = backoffMillis,
                clock: @escaping () -> Int64 = nowMillis, statsInterval: TimeInterval = 1, stopTimeout: TimeInterval = 15) {
        self.log = log
        self.backoff = backoff
        self.clock = clock
        self.statsInterval = statsInterval
        self.stopTimeout = stopTimeout
        _status = TunnelStatus(since: clock())
    }

    public var status: TunnelStatus { lock.withLock { _status } }

    /// Whether a session is running (including while it stops).
    public var active: Bool { lock.withLock { session != nil } }

    /// Starts a tunnel; a running one is stopped first. Returns an error when the request is invalid.
    @discardableResult
    public func connect(_ req: ConnectRequest, factory: @escaping EngineFactory) -> TunnelError? {
        if let e = validate(req) { return e }
        let s: Session = lock.withLock {
            let s = Session(owner: self, req: req, factory: factory, previous: session)
            session = s
            setLocked(TunnelStatus(state: .connecting, node: req.node, since: clock()))
            return s
        }
        s.previous?.requestStop()
        logf("connecting to \"\(req.node.name)\"")
        let t = Thread { [weak self] in self?.run(s) }
        t.name = "fabriclink-tunnel"
        t.start()
        return nil
    }

    /// Stops the tunnel; the state becomes idle once the core has stopped.
    @discardableResult
    public func disconnect() -> TunnelError? {
        let s: Session? = lock.withLock {
            guard let s = session else { return nil }
            var st = _status
            st.state = .disconnecting
            setLocked(st)
            return s
        }
        guard let s else { return TunnelError("not_connected", "no tunnel is running") }
        logf("disconnect requested")
        s.requestStop()
        return nil
    }

    /// The underlying network changed (e.g. Wi-Fi to cellular): reconnect now.
    public func networkChanged() {
        // While the take-over check holds the core paused, a reconnect would
        // resume it; the check's own resume reconnects anyway.
        let e: Engine? = lock.withLock { session.flatMap { $0.stopped || $0.checking ? nil : $0.engine } }
        guard let e else { return }
        logf("network changed; reconnecting")
        e.reconnect()
    }

    /// Waits until the current session (if any) has ended.
    public func waitIdle(timeout: TimeInterval) -> Bool {
        let s: Session? = lock.withLock { session }
        return s?.done.wait(timeout: timeout) ?? true
    }

    func logf(_ line: String) { log.add("fabriclink: \(line)") }

    // MARK: - guarded by lock

    private func setLocked(_ st: TunnelStatus) {
        var st = st
        if st.state != _status.state { st.since = clock() }
        _status = st
        if let cb = onStatus { notify.async { cb(st) } }
    }

    fileprivate func update(_ s: Session, _ fn: (inout TunnelStatus) -> Void) {
        lock.withLock {
            guard session === s else { return }
            var st = _status
            fn(&st)
            setLocked(st)
        }
    }

    fileprivate func withLock<T>(_ fn: () -> T) -> T { lock.withLock(fn) }

    private func markConnectedLocked(_ s: Session) {
        guard session === s, !s.stopped, s.coreConnected, _status.state != .connected, _status.state != .disconnecting else { return }
        s.reachedConnected = true
        s.armed = true
        var st = _status
        st.state = .connected
        st.connectedAt = st.connectedAt ?? clock()
        st.tunnelIp = s.tunnelIp
        st.attempt = 0
        st.error = nil
        setLocked(st)
        log.add("fabriclink: connected")
    }

    private func tick(_ s: Session, _ engine: Engine) {
        guard let (rx, tx) = engine.stats() else { return }
        let sample = lock.withLock { s.rates.sample(rx: rx, tx: tx, nowMs: clock()) }
        update(s) { st in
            st.rxBytes = rx
            st.txBytes = tx
            if st.state == .connected {
                if let r = sample.rxRate { st.rxRate = r }
                if let t = sample.txRate { st.txRate = t }
            } else {
                st.rxRate = 0
                st.txRate = 0
            }
        }
    }

    // MARK: - session loop

    /// Keeps the session's core running until it is stopped or fails for a reason retrying cannot fix.
    private func run(_ s: Session) {
        var final: TunnelError?
        defer {
            lock.withLock {
                if session === s {
                    session = nil
                    if let f = final {
                        log.add("fabriclink: connection failed: \(f.message)")
                        var st = _status
                        st.state = .failed
                        st.error = f
                        st.connectedAt = nil
                        st.tunnelIp = nil
                        st.rxRate = 0
                        st.txRate = 0
                        setLocked(st)
                    } else {
                        log.add("fabriclink: disconnected")
                        setLocked(TunnelStatus())
                    }
                }
            }
            s.done.signal()
        }
        if let p = s.previous, !p.done.wait(timeout: stopTimeout) {
            logf("the previous tunnel did not stop in time")
        }
        var attempt = 0
        while !s.stopped {
            let engine: Engine
            do {
                engine = try s.factory(s.req, s)
            } catch {
                final = TunnelError("openvpn_error", "\(error)")
                break
            }
            lock.withLock {
                s.engine = engine
                s.coreConnected = false
                s.reachedConnected = false
                s.armed = false
                if s.stopped { engine.stop() }
            }
            let timer = DispatchSource.makeTimerSource(queue: ticker)
            timer.schedule(deadline: .now() + statsInterval, repeating: statsInterval)
            timer.setEventHandler { [weak self] in self?.tick(s, engine) }
            timer.resume()
            let result = engine.run()
            timer.cancel()
            let (fatal, lostConnected): (TunnelError?, Bool) = lock.withLock {
                s.engine = nil
                s.coreConnected = false
                if s.reachedConnected { attempt = 0 }
                return (s.fatal, s.armed)
            }
            engine.close()
            var takenOver: TunnelError?
            if case .configError = result {} else if !s.stopped, fatal == nil, lostConnected, let check = takeOverCheck {
                update(s) { st in
                    if st.state != .disconnecting { st.state = .reconnecting; st.rxRate = 0; st.txRate = 0 }
                }
                takenOver = check(s.req.node, clock())
            }
            if s.stopped { break }
            if case .configError(let msg) = result { final = TunnelError("openvpn_options", msg); break }
            if let f = fatal { final = f; break }
            if let t = takenOver { final = t; break }
            attempt += 1
            let delay = backoff(attempt)
            var msg = ""
            if case .ended(_, let m) = result { msg = m }
            let reason = msg.isEmpty ? "OpenVPN stopped" : "OpenVPN stopped: \(msg)"
            logf("\(reason); reconnecting in \(Double(delay) / 1000)s (attempt \(attempt))")
            let a = attempt
            update(s) { st in
                if st.state != .disconnecting {
                    st.state = .reconnecting
                    st.attempt = a
                    st.error = TunnelError("connection_lost", reason)
                    st.rxRate = 0
                    st.txRate = 0
                }
            }
            if s.awaitStop(ms: delay) { break }
        }
    }

    // MARK: - Session

    fileprivate final class Session: EngineListener {
        unowned let owner: TunnelSupervisor
        let req: ConnectRequest
        let factory: EngineFactory
        let previous: Session?
        let done = Latch()
        private let stopSignal = Latch()
        private let stopLock = NSLock()
        private var _stopped = false
        var stopped: Bool { stopLock.withLock { _stopped } }
        // The following are guarded by the owner's lock.
        var engine: Engine?
        var fatal: TunnelError?
        var coreConnected = false
        var reachedConnected = false
        var tunnelIp: String?
        var checking = false
        /// Connected since the last take-over check: the next loss is checked.
        /// Not re-armed by the core's own retries (resume() starts one with a
        /// RECONNECTING event), only by connecting again.
        var armed = false
        let rates = RateMeter()

        init(owner: TunnelSupervisor, req: ConnectRequest, factory: @escaping EngineFactory, previous: Session?) {
            self.owner = owner
            self.req = req
            self.factory = factory
            self.previous = previous
        }

        func requestStop() {
            let (first, e): (Bool, Engine?) = owner.withLock {
                let first = stopLock.withLock { () -> Bool in
                    let f = !_stopped
                    _stopped = true
                    return f
                }
                return (first, engine)
            }
            guard first else { return }
            stopSignal.signal()
            e?.stop()
        }

        /// Waits up to `ms`; true when the session was stopped meanwhile.
        func awaitStop(ms: Int64) -> Bool { stopSignal.wait(timeout: TimeInterval(ms) / 1000) }

        func onEvent(name: String, error: Bool, fatal: Bool, info: String) {
            let i = info.trimmingCharacters(in: .whitespacesAndNewlines)
            owner.logf(i.isEmpty ? "event \(name)" : "event \(name): \(i)")
            switch classifyEvent(name, fatal: fatal, info: info) {
            case .connected:
                owner.withLock {
                    coreConnected = true
                    owner.markConnectedLocked(self)
                }
            case .reconnecting:
                let check = owner.takeOverCheck
                let e: Engine? = owner.withLock {
                    coreConnected = false
                    owner.updateLocked(self) { st in
                        if st.state != .disconnecting {
                            st.state = .reconnecting; st.error = nil; st.rxRate = 0; st.txRate = 0
                        }
                    }
                    if check != nil && armed && !checking && !stopped {
                        checking = true
                        armed = false
                        return engine
                    }
                    return nil
                }
                if let e, let check { checkTakeOver(e, check) }
            case .fatal(let err):
                owner.withLock { if self.fatal == nil { self.fatal = err } }
            case .none:
                break
            }
        }

        /// Pauses the core's reconnection while asking whether another device took the node.
        private func checkTakeOver(_ e: Engine, _ check: @escaping (Node, Int64) -> TunnelError?) {
            let lost = owner.clock()
            owner.checker.async { [self] in
                e.pause("take-over check")
                let err = check(req.node, lost)
                let stop: Bool = owner.withLock {
                    checking = false
                    if err != nil && !stopped && fatal == nil { fatal = err }
                    return err != nil
                }
                if stop {
                    owner.logf(err!.message)
                    e.stop()
                } else {
                    e.resume()
                }
            }
        }

        func onLog(_ line: String) {
            owner.log.add(line.trimmingCharacters(in: .whitespacesAndNewlines))
        }

        func onTunnelAddress(_ ipv4: String) { owner.withLock { tunnelIp = ipv4 } }
    }

    fileprivate func updateLocked(_ s: Session, _ fn: (inout TunnelStatus) -> Void) {
        guard session === s else { return }
        var st = _status
        fn(&st)
        setLocked(st)
    }
}

/// A one-shot signal others can wait for.
final class Latch: @unchecked Sendable {
    private let cond = NSCondition()
    private var set = false

    func signal() {
        cond.lock()
        set = true
        cond.broadcast()
        cond.unlock()
    }

    /// True once signalled; false after `timeout` seconds.
    func wait(timeout: TimeInterval) -> Bool {
        let deadline = Date(timeIntervalSinceNow: timeout)
        cond.lock()
        defer { cond.unlock() }
        while !set {
            if !cond.wait(until: deadline) { return set }
        }
        return true
    }
}
