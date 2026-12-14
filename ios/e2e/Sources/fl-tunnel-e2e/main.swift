import Darwin
import FabricLinkKit
import Foundation

// Usage (as root): fl-tunnel-e2e <profile.ovpn> <creds.txt> <target>
// creds.txt: username and password on two lines. <target>: an IPv4 address
// on the node's side that answers ping; the profile should route it into the
// tunnel rather than redirect everything.
// Prints PASS/FAIL lines; never prints credentials, and masks addresses.

setvbuf(stdout, nil, _IOLBF, 0)
let args = CommandLine.arguments
guard args.count == 4, let profile = try? String(contentsOfFile: args[1], encoding: .utf8),
      let creds = try? String(contentsOfFile: args[2], encoding: .utf8) else {
    print("usage: fl-tunnel-e2e <profile.ovpn> <creds.txt> <target>")
    exit(2)
}
let target = args[3]
let lines = creds.components(separatedBy: .newlines)
guard lines.count >= 2 else { print("creds.txt: username and password on two lines"); exit(2) }

func mask(_ s: String) -> String {
    s.replacingOccurrences(of: #"[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+"#, with: "x.x.x.x", options: .regularExpression)
        .replacingOccurrences(of: #"CN=[^ ,]+"#, with: "CN=***", options: .regularExpression)
}

var passed = 0, failed = 0
func check(_ name: String, _ ok: Bool) {
    print("\(ok ? "PASS" : "FAIL") \(name)")
    if ok { passed += 1 } else { failed += 1 }
}

let utun: Utun
do { utun = try Utun() } catch { print("FAIL utun: \(error)"); exit(1) }

let log = LogBuffer()
let sup = TunnelSupervisor(log: log)
let seenLock = NSLock()
var seen: [TunnelState] = []
sup.onStatus = { st in seenLock.withLock { if seen.last != st.state { seen.append(st.state) } } }

func waitFor(_ timeout: TimeInterval, _ cond: () -> Bool) -> Bool {
    let end = Date().addingTimeInterval(timeout)
    while Date() < end {
        if cond() { return true }
        usleep(100_000)
    }
    return cond()
}
func waitState(_ s: TunnelState, _ timeout: TimeInterval) -> Bool { waitFor(timeout) { sup.status.state == s } }
func routedViaTunnel() -> Bool { sh("route -n get \(target)").out.contains("interface: \(utun.name)") }
func pings() -> Bool { sh("ping -c 3 -t 10 \(target)").status == 0 }
func connect(password: String) {
    let req = ConnectRequest(profile: profile, username: lines[0], password: password, node: Node(id: "e2e", name: "e2e"))
    if let e = sup.connect(req, factory: { r, l in MacEngine(req: r, listener: l, utun: utun) }) {
        print("FAIL connect request: \(e.code)")
        exit(1)
    }
}

print("utun: \(utun.name)")
connect(password: lines[1])
check("connects", waitState(.connected, 90))
check("target routed through the tunnel", routedViaTunnel())
check("ping through the tunnel", pings())
check("traffic counted", waitFor(5) { sup.status.rxBytes > 0 })

seenLock.withLock { seen = [] }
sup.networkChanged()
check("network change: reconnects", waitFor(90) { seenLock.withLock { seen.contains(.reconnecting) } && sup.status.state == .connected })
check("ping after reconnecting", pings())

sup.disconnect()
check("disconnects", waitState(.idle, 30) && sup.waitIdle(timeout: 30))

connect(password: "definitely-wrong-password")
check("wrong password fails with auth_failed", waitState(.failed, 60) && sup.status.error?.code == "auth_failed")
let attempts = sup.status.attempt
sleep(5)
check("no retry after an authentication failure", sup.status.state == .failed && sup.status.attempt == attempts)

print("passed \(passed), failed \(failed)")
if failed > 0 {
    print("--- log (tail, addresses and certificate names masked)")
    for e in log.tail(60) { print(mask(e.line)) }
}
exit(failed == 0 ? 0 : 1)
