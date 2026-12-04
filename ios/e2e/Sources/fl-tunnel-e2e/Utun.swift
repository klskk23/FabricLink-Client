import Darwin
import Foundation

/// A utun interface: packets carry the same 4-byte address family prefix as
/// the wrapper's socket pair, so the two are bridged byte for byte.
final class Utun {
    let fd: Int32
    let name: String

    init() throws {
        let s = socket(PF_SYSTEM, SOCK_DGRAM, SYSPROTO_CONTROL)
        guard s >= 0 else { throw E2EError("utun socket: errno \(errno) (run as root)") }
        do {
            name = try Self.attach(s)
            fd = s
        } catch {
            close(s)
            throw error
        }
    }

    private static func attach(_ fd: Int32) throws -> String {
        var info = ctl_info()
        withUnsafeMutableBytes(of: &info.ctl_name) { p in
            "com.apple.net.utun_control".utf8CString.withUnsafeBytes { p.copyMemory(from: $0) }
        }
        // CTLIOCGINFO = _IOWR('N', 3, struct ctl_info)
        guard ioctl(fd, 0xc064_4e03, &info) == 0 else { throw E2EError("CTLIOCGINFO: errno \(errno)") }
        var addr = sockaddr_ctl()
        addr.sc_len = UInt8(MemoryLayout<sockaddr_ctl>.size)
        addr.sc_family = UInt8(AF_SYSTEM)
        addr.ss_sysaddr = UInt16(AF_SYS_CONTROL)
        addr.sc_id = info.ctl_id
        addr.sc_unit = 0 // the next free utun
        let r = withUnsafePointer(to: &addr) { p in
            p.withMemoryRebound(to: sockaddr.self, capacity: 1) { connect(fd, $0, socklen_t(MemoryLayout<sockaddr_ctl>.size)) }
        }
        guard r == 0 else { throw E2EError("utun connect: errno \(errno)") }
        var buf = [CChar](repeating: 0, count: 32)
        var len = socklen_t(buf.count)
        guard getsockopt(fd, SYSPROTO_CONTROL, 2 /* UTUN_OPT_IFNAME */, &buf, &len) == 0 else { throw E2EError("utun name: errno \(errno)") }
        return String(cString: buf)
    }

    deinit { close(fd) }

    /// Copies packets between the utun interface and `peer` (the wrapper's end of the socket pair) until either fails.
    func bridge(to peer: Int32) {
        for (from, to) in [(fd, peer), (peer, fd)] {
            let t = Thread {
                var buf = [UInt8](repeating: 0, count: 65536)
                while true {
                    let n = read(from, &buf, buf.count)
                    if n < 0 && (errno == EAGAIN || errno == EINTR) {
                        // The wrapper's end of the socket pair is non-blocking (shared by our dup).
                        var p = pollfd(fd: from, events: Int16(POLLIN), revents: 0)
                        _ = poll(&p, 1, 1000)
                        continue
                    }
                    if n <= 0 { return }
                    _ = write(to, buf, n)
                }
            }
            t.start()
        }
    }
}

struct E2EError: Error, CustomStringConvertible {
    let description: String
    init(_ d: String) { description = d }
}

/// Runs a command; returns its exit status and output.
@discardableResult
func sh(_ cmd: String) -> (status: Int32, out: String) {
    let p = Process()
    p.executableURL = URL(fileURLWithPath: "/bin/sh")
    p.arguments = ["-c", cmd]
    let pipe = Pipe()
    p.standardOutput = pipe
    p.standardError = pipe
    do { try p.run() } catch { return (-1, "\(error)") }
    let data = pipe.fileHandleForReading.readDataToEndOfFile()
    p.waitUntilExit()
    return (p.terminationStatus, String(decoding: data, as: UTF8.self))
}
