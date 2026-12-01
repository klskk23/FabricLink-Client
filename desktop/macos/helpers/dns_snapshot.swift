// fabriclink-dns-snapshot: installed beside the service executable as
// /Library/FabricLink/fabriclink-dns-snapshot (root-owned, not group/other
// writable). The service runs it without arguments and reads one JSON line:
// {"generation": <hex CFDate bits of Setup: LastUpdated>,
//  "servers": {"Setup:/Network/Service/<id>/DNS": {present, values, dictionary}}}
import Foundation
import SystemConfiguration
import Darwin

// A single dynamic-store snapshot keeps the publication generation and DNS
// dictionaries consistent. scutil's text output rounds LastUpdated to seconds.
// This helper only reads state; all DNS writes remain in the journalled service.
struct DNSValue: Encodable {
    let present: Bool
    let values: [String]
    let dictionary: Bool
}

struct Snapshot: Encodable {
    let generation: String
    let servers: [String: DNSValue]
}

enum SnapshotError: Error { case unavailable, invalid }

func readSnapshot() throws -> Snapshot {
    guard let store = SCDynamicStoreCreate(
        kCFAllocatorDefault, "fabriclink.dns-snapshot" as CFString, nil, nil),
        let raw = SCDynamicStoreCopyMultiple(
            store, ["Setup:"] as CFArray,
            ["^Setup:/Network/Service/[^/]+/DNS$"] as CFArray) as? [String: Any],
        let setup = raw["Setup:"] as? [String: Any],
        let updated = setup["LastUpdated"] as? Date else {
        throw SnapshotError.unavailable
    }
    let timestamp = updated.timeIntervalSinceReferenceDate
    guard timestamp.isFinite else { throw SnapshotError.invalid }
    var servers: [String: DNSValue] = [:]
    for (key, value) in raw where key != "Setup:" {
        guard let dictionary = value as? [String: Any] else {
            throw SnapshotError.invalid
        }
        if let addresses = dictionary["ServerAddresses"] {
            guard let values = addresses as? [String] else {
                throw SnapshotError.invalid
            }
            servers[key] = DNSValue(present: true, values: values, dictionary: true)
        } else {
            servers[key] = DNSValue(present: false, values: [], dictionary: true)
        }
    }
    return Snapshot(generation: String(timestamp.bitPattern, radix: 16), servers: servers)
}

guard CommandLine.arguments.count == 1 else {
    FileHandle.standardError.write(Data("Usage: fabriclink-dns-snapshot\n".utf8))
    exit(64)
}
do {
    let encoder = JSONEncoder()
    encoder.outputFormatting = [.sortedKeys]
    var data = try encoder.encode(readSnapshot())
    data.append(0x0A)
    FileHandle.standardOutput.write(data)
} catch {
    FileHandle.standardError.write(Data("Unable to read macOS DNS publication state.\n".utf8))
    exit(1)
}
