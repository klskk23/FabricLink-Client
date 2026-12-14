#!/bin/bash
# Emulator end-to-end test of the connection core against a real OpenVPN node.
#
#   e2e-emulator.sh <profile.ovpn> <credentials.txt> <target>
#
# credentials.txt: line 1 username, line 2 password. target: an IPv4 address on
# the node's side that answers ping (the test node does not forward traffic to
# the internet). Runs inside the Android build
# image with /dev/kvm (an AVD named $AVD, default "spike", API 35 x86_64) and uses
# the debug APK (debug-only E2eActivity). Unless FULL_TUNNEL=1, the server's
# redirect-gateway is filtered and only the target is routed into the tunnel so the
# emulator keeps its own connectivity. Output never contains addresses, host names
# or credentials: IPv4 addresses are masked and core log lines are not printed.
set -u
[ $# -eq 3 ] || { echo "usage: $0 <profile.ovpn> <credentials.txt> <target>" >&2; exit 2; }
PROFILE=$1 CREDS=$2 TARGET=$3
PKG=com.fancywan.fabriclink
APK=${APK:-$(cd "$(dirname "$0")/.." && pwd)/app/build/outputs/apk/debug/app-debug.apk}
AVD=${AVD:-spike}
WORK=$(mktemp -d)
FAILS=0
STARTED_EMU=0

cleanup() {
  [ -n "${FAKE:-}" ] && kill "$FAKE" 2>/dev/null
  adb shell run-as $PKG rm -rf files/e2e >/dev/null 2>&1
  rm -rf "$WORK"
  [ $STARTED_EMU = 1 ] && adb emu kill >/dev/null 2>&1
}
trap cleanup EXIT

# Masks every IPv4 address.
mask() { sed -E 's/[0-9]{1,3}(\.[0-9]{1,3}){3}/x.x.x.x/g'; }
ok() { echo "PASS $*" | mask; }
bad() {
  echo "FAIL $*" | mask; FAILS=$((FAILS + 1))
  # Annotations are readable without access to the job log.
  [ -n "${GITHUB_ACTIONS:-}" ] && echo "::error::FAIL $*" | mask
  return 0
}
check() { local what=$1; shift; if "$@"; then ok "$what"; else bad "$what"; fi; }
e2e_log() { adb logcat -d -v raw -s FLE2E:I | tr -d '\r'; }
diag_log() { adb logcat -d -v raw -s FLDIAG:I | tr -d '\r'; }
core_log() { adb logcat -d -v raw -s FLE2E-log:D | tr -d '\r'; }
cmd() { adb shell am start -W -n $PKG/.debug.E2eActivity --es cmd "$@" | tr -d '\r' >"$WORK/am.out"; }
wait_for() { # pattern timeout
  for _ in $(seq 1 "$2"); do e2e_log | grep -qE "$1" && return 0; sleep 1; done
  return 1
}
field() { sed -nE "s/.*[ ]$1=([^ ]*).*/\1/p"; }
tun_addr() { adb shell ip -o -4 addr show | tr -d '\r' | awk '$2 ~ /^tun[0-9]+$/ {split($4, a, "/"); print a[1]}' | head -1; }
vpn_networks() { adb shell dumpsys connectivity | tr -d '\r' | grep -c 'VPN CONNECTED'; }

# --- emulator
booted() { [ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ]; }
if [ "$(adb get-state 2>/dev/null)" != device ]; then
  STARTED_EMU=1
  for try in 1 2; do # the emulator occasionally crashes while starting
    emulator -avd "$AVD" -no-window -no-audio -no-boot-anim -gpu swiftshader_indirect -no-snapshot -no-metrics >"$WORK/emu.log" 2>&1 &
    EMU=$!
    for _ in $(seq 1 180); do booted && break; kill -0 $EMU 2>/dev/null || break; sleep 2; done
    booted && break
    echo "emulator start $try failed:"; tail -5 "$WORK/emu.log" | mask
    kill $EMU 2>/dev/null; wait $EMU 2>/dev/null
  done
fi
booted || { echo "FAIL emulator did not boot"; exit 1; }
for _ in $(seq 1 30); do adb shell cmd package list packages >/dev/null 2>&1 && break; sleep 2; done
sleep 10 # let the system settle after boot before launching activities
echo "emulator sdk=$(adb shell getprop ro.build.version.sdk | tr -d '\r') boot_completed=$(adb shell getprop sys.boot_completed | tr -d '\r')"
adb install -r -g "$APK" >/dev/null || { echo "FAIL install"; exit 1; }
APP_UID=$(adb shell pm list packages -U $PKG | tr -d '\r' | sed -nE 's/.*uid:([0-9]+).*/\1/p')

# --- test material (app-private storage; the wrong password is derived here)
cp "$PROFILE" "$WORK/profile.ovpn"
if [ "${FULL_TUNNEL:-0}" != 1 ]; then
  printf '\npull-filter ignore "redirect-gateway"\nroute %s 255.255.255.255\n' "$TARGET" >>"$WORK/profile.ovpn"
fi
tr -d '\r' <"$CREDS" | sed -n 1,2p >"$WORK/creds.txt"
{ sed -n 1p "$WORK/creds.txt"; echo "$(sed -n 2p "$WORK/creds.txt")-wrong"; } >"$WORK/creds-bad.txt"
adb shell am force-stop $PKG
adb shell run-as $PKG mkdir -p files/e2e
for f in profile.ovpn creds.txt creds-bad.txt; do
  adb exec-in "run-as $PKG sh -c 'cat > files/e2e/$f'" <"$WORK/$f"
done
adb shell appops set $PKG ACTIVATE_VPN allow

# Usage reports go to a local stand-in server (the emulator reaches the host's
# loopback as 10.0.2.2); the app reads the target from its settings.
python3 "$(dirname "$0")/fakeserver.py" "$WORK/reports.jsonl" 18080 &
FAKE=$!
python3 - "$WORK/creds.txt" "$WORK/settings.json" <<'PY'
import json, sys
user = open(sys.argv[1]).read().splitlines()[0]
json.dump({"server": "http://10.0.2.2:18080", "enterprise": "IT0001", "username": user, "telemetry": True, "nodes": []}, open(sys.argv[2], "w"))
PY
adb exec-in "run-as $PKG sh -c 'cat > files/settings.json'" <"$WORK/settings.json"

# --- connect
echo "--- connect"
adb logcat -c
cmd connect
if ! wait_for "^CONNECT" 15; then # the first launch after boot is occasionally lost
  echo "connect launch not seen; am start said: $(grep -E 'Status|Error|Warning' "$WORK/am.out" | tr '\n' ' ')"
  cmd connect
fi
wait_for "^CONNECT err=" 15
e2e_log | grep -E "^CONNECT err=" | tail -1
# On a freshly booted emulator the VPN appop is occasionally not applied yet.
if e2e_log | grep -q "^CONNECT err=vpn_permission"; then
  adb shell appops set $PKG ACTIVATE_VPN allow; sleep 3
  adb logcat -c; cmd connect; wait_for "^CONNECT err=" 15
  e2e_log | grep -E "^CONNECT err=" | tail -1
fi
check "connect request accepted" wait_for "CONNECT err=none" 15
if wait_for "STATE state=(connected|failed)" 90; then :; fi
e2e_log | grep -E "^STATE" | sed -E 's/ (connected_at|rx|tx|rx_rate|tx_rate)=[^ ]*//g' | mask
STATE_LINE=$(e2e_log | grep -E "^STATE state=connected" | tail -1)
check "state connected" test -n "$STATE_LINE"
# The monitor first reports the state it found (idle); the core may retry before the first CONNECTED.
check "states went connecting -> connected" grep -qE "^(idle )?connecting (reconnecting )*connected $" <<<"$(e2e_log | grep -E '^STATE' | field state | tr '\n' ' ')"
echo "core events: $(core_log | sed -nE 's/^fabriclink: event ([A-Z_]+).*/\1/p' | tr '\n' ' ')"
STATUS_IP=$(echo "$STATE_LINE" | field ip)
TUN_IP=$(tun_addr)
echo "tun address: ${TUN_IP:-none}" | mask
check "tun interface has the pushed address" test -n "$TUN_IP" -a "$TUN_IP" = "$STATUS_IP"
ROUTE=$(adb shell ip route get "$TARGET" uid "$APP_UID" | tr -d '\r' | head -1)
echo "route: $ROUTE" | mask
check "target routed via tun" grep -qE "dev tun[0-9]+" <<<"$ROUTE"
# The app's own ping (diagnostics engine, app uid) goes through the tunnel and is answered.
cmd ping --es target "$TARGET" --ei count 3
for _ in $(seq 1 20); do diag_log | grep -qE "^DIAG_(DONE|ERROR)" && break; sleep 1; done
diag_log | grep -E "^(PING_START|PING_REPLY|DIAG_ERROR)" | mask
check "app ping goes through the tunnel" grep -qE "^PING_START .*path=tunnel/" <<<"$(diag_log)"
check "app ping answered" grep -qE "^PING_REPLY .*status=REPLY" <<<"$(diag_log)"
PING=$(adb shell ping -c 3 -W 3 "$TARGET" | tr -d '\r' | grep -oE '[0-9]+% packet loss')
echo "shell ping target: $PING"
check "shell ping target answered" test -n "$PING" -a "$PING" != "100% packet loss"
adb shell ping -c 40 -i 0.2 -s 1400 -q "$TARGET" >/dev/null 2>&1
sleep 2
cmd status
wait_for "^STATUS" 10
STATUS=$(e2e_log | grep -E "^STATUS" | tail -1)
RX=$(echo "$STATUS" | field rx) TX=$(echo "$STATUS" | field tx)
echo "bytes rx=$RX tx=$TX rate rx=$(echo "$STATUS" | field rx_rate) tx=$(echo "$STATUS" | field tx_rate)"
check "rx/tx counted" test "${RX:-0}" -gt 0 -a "${TX:-0}" -gt 0
check "connected_at set" test "$(echo "$STATUS" | field connected_at)" != 0
check "VPN network present" test "$(vpn_networks)" -ge 1
check "foreground notification shown" test "$(adb shell dumpsys notification --noredact | tr -d '\r' | grep -c "pkg=$PKG")" -ge 1

# --- disconnect
echo "--- disconnect"
adb logcat -c
cmd disconnect
check "state idle after disconnect" wait_for "STATE state=idle" 30
sleep 3
check "tun interface removed" test -z "$(tun_addr)"
check "VPN network removed" test "$(vpn_networks)" = 0
check "service stopped" test "$(adb shell dumpsys activity services $PKG | tr -d '\r' | grep -c FabricVpnService)" = 0

# --- usage reports
echo "--- usage reports"
sleep 6
check "usage: reports received" test -s "$WORK/reports.jsonl"
check "usage: up and down events" test "$(python3 -c 'import json,sys;print(",".join(e["k"] for l in open(sys.argv[1]) for e in json.loads(l).get("events",[])))' "$WORK/reports.jsonl" 2>/dev/null)" = "up,down"
check "usage: node and tunnel IP in up" test "$(python3 -c 'import json,sys;u=[e for l in open(sys.argv[1]) for e in json.loads(l).get("events",[]) if e["k"]=="up"][0];print(bool(u.get("node")) and bool(u.get("ip")) and bool(u.get("u")))' "$WORK/reports.jsonl" 2>/dev/null)" = True
adb logcat -d -v raw -s FabricLink:I FabricLink:W | tr -d '\r' | grep -E '^usage' | tail -5 | mask
SUM=$(python3 -c 'import json,sys;print(sum(m[0] for l in open(sys.argv[1]) for r in json.loads(l).get("samples",[]) for m in r["m"]))' "$WORK/reports.jsonl" 2>/dev/null || echo 0)
echo "usage: tunnel counted ${RX:-0} bytes received, reports carry $SUM"
check "usage: at least 32 KiB reported" test "${SUM:-0}" -ge 32768
check "usage: reported download matches the tunnel counter (within 16 KiB)" test $(( ${RX:-0} - ${SUM:-0} <= 16384 && ${SUM:-0} - ${RX:-0} <= 16384 )) = 1

# --- wrong password
echo "--- wrong password"
adb logcat -c
cmd connect --es creds creds-bad.txt
if wait_for "STATE state=(failed|connected)" 90; then sleep 10; fi
e2e_log | grep -E "^STATE" | sed -E 's/ (connected_at|rx|tx|rx_rate|tx_rate)=[^ ]*//g' | mask
check "state failed with auth_failed" grep -qE "^STATE state=failed error=auth_failed" <<<"$(e2e_log)"
check "no retry (one session start, one AUTH_FAILED)" test \
  "$(core_log | grep -c 'fabriclink: connecting to')/$(core_log | grep -c 'fabriclink: event AUTH_FAILED')" = 1/1
check "no state change after failed" test "$(e2e_log | grep -E '^STATE' | tail -1 | field state)" = failed
check "no tun interface" test -z "$(tun_addr)"

if [ $FAILS -ne 0 ]; then
  echo "--- events"
  core_log | sed -nE 's/^fabriclink: event ([A-Z_]+).*/\1/p' | uniq -c
fi
adb logcat -d -b crash | grep -F -B1 -A3 "$PKG" | head -8 | mask
if [ $FAILS -ne 0 ] && [ -n "${GITHUB_ACTIONS:-}" ]; then
  { echo "states:"; e2e_log | grep -E "^STATE" | tail -12
    echo "events:"; core_log | sed -nE 's/^fabriclink: event ([A-Z_]+).*/\1/p' | uniq -c | tail -12
    echo "am:"; tail -6 "$WORK/am.out"
    echo "crash:"; adb logcat -d -b crash | grep -F -B1 -A3 "$PKG" | head -8
  } | mask | python3 -c 'import sys;print("::notice title=e2e summary::"+sys.stdin.read().replace("%","%25").replace("\r","").replace("\n","%0A"))'
fi
echo "--- result: $([ $FAILS = 0 ] && echo PASS || echo "FAIL ($FAILS)")"
exit $FAILS
