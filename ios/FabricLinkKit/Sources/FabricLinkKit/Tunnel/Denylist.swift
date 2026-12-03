import Foundation

/// Profile directives that can execute programs, expose control interfaces, or
/// read/write arbitrary local paths. Same rules as the desktop service
/// (desktop/service/internal/profile/denylist.go), Android and the server; keep in sync.
public enum Denylist {
    public struct Violation: Equatable, CustomStringConvertible {
        public let line: Int
        public let directive: String
        public let reason: String
        public var description: String { "line \(line): \(directive) (\(reason))" }
    }

    static let denied: [String: String] = [
        "up": "runs a program", "down": "runs a program", "route-up": "runs a program",
        "route-pre-down": "runs a program", "ipchange": "runs a program", "client-connect": "runs a program",
        "client-disconnect": "runs a program", "learn-address": "runs a program", "tls-verify": "runs a program",
        "auth-user-pass-verify": "runs a program", "plugin": "loads a shared library", "dns-updown": "runs a program",
        "management": "opens a control interface", "management-client": "opens a control interface",
        "management-hold": "control interface", "management-query-passwords": "control interface",
        "config": "reads a local file", "cd": "changes directory", "chroot": "changes root",
        "log": "writes a local file", "log-append": "writes a local file", "writepid": "writes a local file",
        "status": "writes a local file", "tmp-dir": "local path", "daemon": "detaches the process",
        "tls-export-cert": "writes a local file",
    ]

    /// Directives only allowed in inline (<name>...</name>) form.
    static let fileArg: Set<String> = [
        "ca", "cert", "key", "tls-auth", "tls-crypt", "tls-crypt-v2", "dh", "pkcs12", "extra-certs", "secret", "crl-verify",
    ]

    /// Every denied directive in `content`. Inline data blocks (<ca>, <tls-crypt>, ...)
    /// are skipped; <connection> blocks contain directives and are checked like the top level.
    public static func check(_ content: String) -> [Violation] {
        var out: [Violation] = []
        var inline = ""
        for (i, raw) in content.components(separatedBy: "\n").enumerated() { // not split(separator:): "\r\n" is one Character
            let line = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            let n = i + 1
            if !inline.isEmpty {
                if line.lowercased() == "</\(inline)>" { inline = "" }
                continue
            }
            guard let first = line.first, first != "#", first != ";" else { continue }
            if line.hasPrefix("<") && line.hasSuffix(">") {
                let tag = line.trimmingCharacters(in: CharacterSet(charactersIn: "<>/ ")).lowercased()
                if tag != "connection" && !line.hasPrefix("</") { inline = tag }
                continue
            }
            let f = line.split(whereSeparator: { $0 == " " || $0 == "\t" }).map(String.init)
            var name = f[0].lowercased()
            if name.hasPrefix("--") { name.removeFirst(2) }
            if let reason = denied[name] {
                out.append(Violation(line: n, directive: name, reason: reason))
            } else if fileArg.contains(name) && f.count > 1 && !(name == "tls-auth" && f.count == 2 && (f[1] == "0" || f[1] == "1")) {
                out.append(Violation(line: n, directive: name, reason: "references a local file; only inline form is allowed"))
            } else if name == "auth-user-pass" && f.count > 1 {
                out.append(Violation(line: n, directive: name, reason: "references a local credentials file"))
            }
        }
        return out
    }
}
