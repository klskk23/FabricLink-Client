import Darwin
import dnssd
import FabricLinkKit
import Foundation

/// BSD socket and dnssd helpers for diagnostics. Sockets can be bound to one
/// interface (IP_BOUND_IF / IPV6_BOUND_IF): a socket bound to Wi-Fi or
/// cellular leaves outside the VPN, one bound to the tunnel goes through it.
enum DarwinNet {
    struct Interface {
        let name: String
        let index: UInt32
        let addresses: [String]
    }

    /// The interfaces that are up, with their addresses.
    static func interfaces() -> [Interface] {
        var head: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&head) == 0, let first = head else { return [] }
        defer { freeifaddrs(head) }
        var byName: [String: [String]] = [:]
        var order: [String] = []
        for p in sequence(first: first, next: { $0.pointee.ifa_next }) {
            let a = p.pointee
            guard (a.ifa_flags & UInt32(IFF_UP)) != 0, let sa = a.ifa_addr else { continue }
            let name = String(cString: a.ifa_name)
            if byName[name] == nil { byName[name] = []; order.append(name) }
            if let s = string(sa) { byName[name]!.append(s) }
        }
        return order.map { Interface(name: $0, index: if_nametoindex($0), addresses: byName[$0] ?? []) }
    }

    /// The numeric address of a sockaddr (IPv4 or IPv6), or nil.
    static func string(_ sa: UnsafePointer<sockaddr>) -> String? {
        var buf = [CChar](repeating: 0, count: Int(NI_MAXHOST))
        let len = sa.pointee.sa_family == sa_family_t(AF_INET6) ? MemoryLayout<sockaddr_in6>.size : MemoryLayout<sockaddr_in>.size
        guard [sa_family_t(AF_INET), sa_family_t(AF_INET6)].contains(sa.pointee.sa_family),
              getnameinfo(sa, socklen_t(len), &buf, socklen_t(buf.count), nil, 0, NI_NUMERICHOST) == 0 else { return nil }
        return String(cString: buf).components(separatedBy: "%").first
    }

    /// A sockaddr for `address` (4 or 16 bytes) and `port`.
    static func sockaddr(_ address: [UInt8], port: UInt16) -> (sockaddr_storage, socklen_t) {
        var ss = sockaddr_storage()
        if address.count == 4 {
            var sin = sockaddr_in()
            sin.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
            sin.sin_family = sa_family_t(AF_INET)
            sin.sin_port = port.bigEndian
            withUnsafeMutableBytes(of: &sin.sin_addr) { $0.copyBytes(from: address) }
            withUnsafeBytes(of: &sin) { src in withUnsafeMutableBytes(of: &ss) { $0.copyMemory(from: src) } }
            return (ss, socklen_t(MemoryLayout<sockaddr_in>.size))
        }
        var sin6 = sockaddr_in6()
        sin6.sin6_len = UInt8(MemoryLayout<sockaddr_in6>.size)
        sin6.sin6_family = sa_family_t(AF_INET6)
        sin6.sin6_port = port.bigEndian
        withUnsafeMutableBytes(of: &sin6.sin6_addr) { $0.copyBytes(from: address) }
        withUnsafeBytes(of: &sin6) { src in withUnsafeMutableBytes(of: &ss) { $0.copyMemory(from: src) } }
        return (ss, socklen_t(MemoryLayout<sockaddr_in6>.size))
    }

    /// Binds `fd` to the interface `index` (0: no binding).
    static func bind(_ fd: Int32, to index: UInt32, v6: Bool) throws {
        guard index != 0 else { return }
        var i = index
        let r = v6 ? setsockopt(fd, IPPROTO_IPV6, IPV6_BOUND_IF, &i, socklen_t(MemoryLayout<UInt32>.size))
                   : setsockopt(fd, IPPROTO_IP, IP_BOUND_IF, &i, socklen_t(MemoryLayout<UInt32>.size))
        if r != 0 { throw AppError("bind_failed", "binding the socket to the network failed: errno \(errno)") }
    }

    /// Waits until `fd` is readable (or writable); false on timeout.
    static func wait(_ fd: Int32, write: Bool = false, timeoutMs: Int) -> Bool {
        var p = pollfd(fd: fd, events: Int16(write ? POLLOUT : POLLIN), revents: 0)
        let deadline = Date(timeIntervalSinceNow: Double(timeoutMs) / 1000)
        while true {
            let left = Int32(max(0, deadline.timeIntervalSinceNow * 1000))
            let n = poll(&p, 1, left)
            if n > 0 { return true }
            if n == 0 || (n < 0 && errno != EINTR) { return false }
        }
    }

    /// One DNS query over UDP to port 53 of `server`; the reply with `id`.
    static func udpExchange(server: [UInt8], query: [UInt8], id: Int, ifIndex: UInt32, timeoutMs: Int) throws -> [UInt8] {
        let v6 = server.count == 16
        let fd = socket(v6 ? AF_INET6 : AF_INET, SOCK_DGRAM, IPPROTO_UDP)
        guard fd >= 0 else { throw AppError("internal", "socket: errno \(errno)") }
        defer { close(fd) }
        try bind(fd, to: ifIndex, v6: v6)
        var (ss, len) = sockaddr(server, port: 53)
        let sent = withUnsafePointer(to: &ss) { p in
            p.withMemoryRebound(to: Darwin.sockaddr.self, capacity: 1) { sendto(fd, query, query.count, 0, $0, len) }
        }
        guard sent == query.count else { throw AppError("dns_error", "sending the query failed: errno \(errno)") }
        let deadline = Date(timeIntervalSinceNow: Double(timeoutMs) / 1000)
        var buf = [UInt8](repeating: 0, count: 65535)
        while true {
            let left = Int(deadline.timeIntervalSinceNow * 1000)
            guard left > 0, wait(fd, timeoutMs: left) else { throw AppError("dns_timeout", "no answer from the DNS server") }
            let n = recv(fd, &buf, buf.count, 0)
            if n >= 2 && (Int(buf[0]) << 8 | Int(buf[1])) == id { return Array(buf[0..<n]) }
        }
    }

    /// One DNS query over TCP to port 53 of `server` (for truncated UDP answers).
    static func tcpExchange(server: [UInt8], query: [UInt8], ifIndex: UInt32, timeoutMs: Int) throws -> [UInt8] {
        let v6 = server.count == 16
        let fd = socket(v6 ? AF_INET6 : AF_INET, SOCK_STREAM, IPPROTO_TCP)
        guard fd >= 0 else { throw AppError("internal", "socket: errno \(errno)") }
        defer { close(fd) }
        try bind(fd, to: ifIndex, v6: v6)
        _ = fcntl(fd, F_SETFL, fcntl(fd, F_GETFL) | O_NONBLOCK)
        var (ss, len) = sockaddr(server, port: 53)
        let r = withUnsafePointer(to: &ss) { p in p.withMemoryRebound(to: Darwin.sockaddr.self, capacity: 1) { connect(fd, $0, len) } }
        if r != 0 && errno != EINPROGRESS { throw AppError("dns_error", "connecting failed: errno \(errno)") }
        guard wait(fd, write: true, timeoutMs: timeoutMs) else { throw AppError("dns_timeout", "no answer from the DNS server") }
        let framed = [UInt8(query.count >> 8), UInt8(query.count & 0xff)] + query
        guard send(fd, framed, framed.count, 0) == framed.count else { throw AppError("dns_error", "sending the query failed") }
        var out: [UInt8] = []
        var buf = [UInt8](repeating: 0, count: 4096)
        let deadline = Date(timeIntervalSinceNow: Double(timeoutMs) / 1000)
        while out.count < 2 || out.count < 2 + (Int(out[0]) << 8 | Int(out[1])) {
            let left = Int(deadline.timeIntervalSinceNow * 1000)
            guard left > 0, wait(fd, timeoutMs: left) else { throw AppError("dns_timeout", "no answer from the DNS server") }
            let n = recv(fd, &buf, buf.count, 0)
            if n <= 0 { throw AppError("dns_error", "the DNS server closed the connection") }
            out += buf[0..<n]
        }
        return Array(out[2..<(2 + (Int(out[0]) << 8 | Int(out[1])))])
    }

    /// The host name of `address` (reverse DNS), or nil.
    static func reverseName(_ address: [UInt8]) -> String? {
        var (ss, len) = sockaddr(address, port: 0)
        var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
        let r = withUnsafePointer(to: &ss) { p in
            p.withMemoryRebound(to: Darwin.sockaddr.self, capacity: 1) { getnameinfo($0, len, &host, socklen_t(host.count), nil, 0, NI_NAMEREQD) }
        }
        return r == 0 ? String(cString: host) : nil
    }
}

/// dnssd queries: the system resolver, optionally on one interface only.
enum SystemDNS {
    struct Record {
        let type: UInt16
        let ttl: UInt32
        let rdata: [UInt8]
    }

    struct Answer {
        /// NOERROR, NXDOMAIN; nil when the resolver failed.
        let rcode: String?
        let records: [Record]
    }

    private final class Query: @unchecked Sendable {
        var records: [Record] = []
        var rcode: String?
        var error: Int32 = 0
        var done = false
        let lock = NSLock()
        let cont: CheckedContinuation<Answer, Error>
        var ref: DNSServiceRef?
        init(_ c: CheckedContinuation<Answer, Error>) { cont = c }

        /// Completes the query once; true for the call that did (it releases the context).
        @discardableResult
        func finish() -> Bool {
            let first: Bool = lock.withLock { let f = !done; done = true; return f }
            guard first else { return false }
            if let r = ref { DNSServiceRefDeallocate(r) }
            if error != 0 && rcode == nil && records.isEmpty {
                cont.resume(throwing: AppError(error == Int32(kDNSServiceErr_Timeout) ? "dns_timeout" : "dns_error", "dnssd error \(error)"))
            } else {
                cont.resume(returning: Answer(rcode: rcode ?? "NOERROR", records: records))
            }
            return true
        }
    }

    /// Records of `name` with `type` from the system resolver (`ifIndex` 0: the default, e.g. the VPN's DNS).
    static func query(_ name: String, type: UInt16, ifIndex: UInt32, timeoutMs: Int) async throws -> Answer {
        let queue = DispatchQueue(label: "fabriclink.dnssd")
        return try await withCheckedThrowingContinuation { cont in
            let q = Query(cont)
            let ctx = Unmanaged.passRetained(q).toOpaque()
            var ref: DNSServiceRef?
            let flags = DNSServiceFlags(kDNSServiceFlagsTimeout | kDNSServiceFlagsReturnIntermediates)
            let err = DNSServiceQueryRecord(&ref, flags, ifIndex, name, type, UInt16(kDNSServiceClass_IN), { _, flags, _, err, _, rrtype, _, rdlen, rdata, ttl, ctx in
                let q = Unmanaged<Query>.fromOpaque(ctx!).takeUnretainedValue()
                if err == kDNSServiceErr_NoError {
                    if (flags & DNSServiceFlags(kDNSServiceFlagsAdd)) != 0, let rdata, rdlen > 0 {
                        q.records.append(Record(type: rrtype, ttl: ttl, rdata: Array(UnsafeRawBufferPointer(start: rdata, count: Int(rdlen)))))
                    } else if rdlen == 0 {
                        q.rcode = "NOERROR" // negative answer: the name exists without this type
                    }
                } else if err == kDNSServiceErr_NoSuchRecord {
                    q.rcode = q.rcode ?? "NOERROR"
                } else if err == kDNSServiceErr_NoSuchName {
                    q.rcode = "NXDOMAIN"
                } else {
                    q.error = err
                }
                if (flags & DNSServiceFlags(kDNSServiceFlagsMoreComing)) == 0 && (err != kDNSServiceErr_NoError || !q.records.isEmpty || q.rcode != nil) {
                    if q.finish() { Unmanaged<Query>.fromOpaque(ctx!).release() }
                }
            }, ctx)
            guard err == kDNSServiceErr_NoError, let ref else {
                q.error = err
                if q.finish() { Unmanaged<Query>.fromOpaque(ctx).release() }
                return
            }
            q.ref = ref
            DNSServiceSetDispatchQueue(ref, queue)
            queue.asyncAfter(deadline: .now() + .milliseconds(timeoutMs)) {
                q.lock.withLock { if !q.done { q.error = Int32(kDNSServiceErr_Timeout) } }
                if q.finish() { Unmanaged.passUnretained(q).release() }
            }
        }
    }
}
