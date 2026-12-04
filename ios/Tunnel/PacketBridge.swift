import Darwin
import FabricLinkKit
import Foundation
import NetworkExtension

/// Moves packets between the system's packet flow and the core's socket pair.
/// Each datagram on the socket carries a 4-byte address family prefix (utun framing).
final class PacketBridge: @unchecked Sendable {
    private let flow: NEPacketTunnelFlow
    private let queue = DispatchQueue(label: "fabriclink.packets")
    private var fd: Int32 = -1 // guarded by queue; our duplicate
    private var fdSource: Int32 = -1 // the core's descriptor it duplicates
    private var source: DispatchSourceRead?
    private var reading = false
    private var reject = false // guarded by queue

    /// Answer IPv6 from the system with "no route" instead of passing it to the core.
    var rejectIPv6: Bool {
        get { queue.sync { reject } }
        set { queue.sync { reject = newValue } }
    }

    init(flow: NEPacketTunnelFlow) { self.flow = flow }

    /// Starts forwarding to and from `fd` (the core's current socket pair end).
    func attach(_ fd: Int32) {
        queue.sync {
            guard fd != self.fdSource else { return }
            source?.cancel()
            // Our own copy: the core closes its descriptor when its session ends,
            // possibly before the read source has finished cancelling.
            let mine = dup(fd)
            guard mine >= 0 else { return }
            self.fdSource = fd
            self.fd = mine
            let src = DispatchSource.makeReadSource(fileDescriptor: mine, queue: queue)
            src.setEventHandler { [weak self] in self?.drainSocket() }
            src.setCancelHandler { close(mine) }
            src.resume()
            source = src
            if !reading {
                reading = true
                readFlow()
            }
        }
    }

    /// Stops forwarding (the core's session ended).
    func detach() {
        queue.sync {
            source?.cancel()
            source = nil
            fd = -1
            fdSource = -1
        }
    }

    private func readFlow() {
        flow.readPackets { [weak self] packets, protocols in
            guard let self else { return }
            self.queue.async {
                if self.fd >= 0 {
                    var replies: [Data] = []
                    for (p, proto) in zip(packets, protocols) {
                        if self.reject && proto.int32Value == AF_INET6 {
                            if let r = Ipv6Reject.reply(to: [UInt8](p)) { replies.append(Data(r)) }
                            continue
                        }
                        self.send(p, family: proto.int32Value)
                    }
                    if !replies.isEmpty {
                        self.flow.writePackets(replies, withProtocols: replies.map { _ in NSNumber(value: AF_INET6) })
                    }
                }
                self.readFlow()
            }
        }
    }

    private func send(_ packet: Data, family: Int32) {
        var header = UInt32(bitPattern: family).bigEndian
        var buf = Data(bytes: &header, count: 4)
        buf.append(packet)
        _ = buf.withUnsafeBytes { Darwin.send(fd, $0.baseAddress, $0.count, 0) }
    }

    private func drainSocket() {
        var packets: [Data] = []
        var families: [NSNumber] = []
        var buf = [UInt8](repeating: 0, count: 65536)
        while true {
            let n = buf.withUnsafeMutableBytes { recv(fd, $0.baseAddress, $0.count, 0) }
            if n <= 4 { break }
            let family = buf.withUnsafeBytes { UInt32(bigEndian: $0.load(as: UInt32.self)) }
            packets.append(Data(buf[4..<n]))
            families.append(NSNumber(value: family))
            if packets.count >= 64 {
                flow.writePackets(packets, withProtocols: families)
                packets.removeAll(keepingCapacity: true)
                families.removeAll(keepingCapacity: true)
            }
        }
        if !packets.isEmpty { flow.writePackets(packets, withProtocols: families) }
    }
}
