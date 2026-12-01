#!/bin/bash
# The app against a real server on the emulator (local only, not in CI):
# onboarding, node list, connect, rates, wrong password and retry, disconnect
# (instrumentation test RealServerFlowTest, Chinese UI); diagnostics (DNS, ping,
# traceroute with their path labels), logs and settings while connected
# (DiagnosticsFlowTest); then always-on: the app
# process is killed, always-on VPN is set and the emulator rebooted; the system
# must start the service and connect with the saved account.
#
#   app-emulator.sh <enterprise code> <credentials.txt> [screenshot dir]
#
# credentials.txt: line 1 username, line 2 password. Build first with
# FABRICLINK_DEFAULT_SERVER set: :app:assembleDebug :app:assembleDebugAndroidTest.
# Runs inside the Android build image with /dev/kvm (AVD $AVD, default "spike").
# Output masks IPv4 addresses and never contains credentials.
set -u
[ $# -ge 2 ] || { echo "usage: $0 <enterprise> <credentials.txt> [shots dir]" >&2; exit 2; }
ENTERPRISE=$1 CREDS=$2 SHOTS=${3:-}
PKG=com.fancywan.fabriclink
ROOT=$(cd "$(dirname "$0")/.." && pwd)
APK=$ROOT/app/build/outputs/apk/debug/app-debug.apk
TEST_APK=$ROOT/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
AVD=${AVD:-spike}
WORK=$(mktemp -d)
FAILS=0
STARTED_EMU=0

cleanup() {
  adb shell run-as $PKG rm -f files/e2e-auth.txt >/dev/null 2>&1
  adb shell settings delete secure always_on_vpn_app >/dev/null 2>&1
  rm -rf "$WORK"
  [ $STARTED_EMU = 1 ] && adb emu kill >/dev/null 2>&1
}
trap cleanup EXIT

mask() { sed -E 's/[0-9]{1,3}(\.[0-9]{1,3}){3}/x.x.x.x/g'; }
ok() { echo "PASS $*" | mask; }
bad() { echo "FAIL $*" | mask; FAILS=$((FAILS + 1)); }
check() { local what=$1; shift; if "$@"; then ok "$what"; else bad "$what"; fi; }
booted() { [ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ]; }
wait_boot() { for _ in $(seq 1 150); do booted && return 0; sleep 2; done; return 1; }
tun_addr() { adb shell ip -o -4 addr show | tr -d '\r' | awk '$2 ~ /^tun[0-9]+$/ {split($4, a, "/"); print a[1]}' | head -1; }
vpn_networks() { adb shell dumpsys connectivity | tr -d '\r' | grep -c 'VPN CONNECTED'; }
e2e_log() { adb logcat -d -v raw -s FLE2E:I | tr -d '\r'; }

if [ "$(adb get-state 2>/dev/null)" != device ]; then
  STARTED_EMU=1
  emulator -avd "$AVD" -no-window -no-audio -no-boot-anim -gpu swiftshader_indirect -no-snapshot -no-metrics >"$WORK/emu.log" 2>&1 &
  wait_boot || { echo "FAIL emulator did not boot"; tail -5 "$WORK/emu.log" | mask; exit 1; }
fi
for _ in $(seq 1 30); do adb shell cmd package list packages >/dev/null 2>&1 && break; sleep 2; done
sleep 10
echo "emulator sdk=$(adb shell getprop ro.build.version.sdk | tr -d '\r')"
adb install -r -g "$APK" >/dev/null || { echo "FAIL install"; exit 1; }
adb install -r -g "$TEST_APK" >/dev/null || { echo "FAIL install test apk"; exit 1; }

# --- a fresh app in Chinese, VPN consent given, account file in private storage
adb shell settings delete secure always_on_vpn_app >/dev/null 2>&1
adb shell pm clear $PKG >/dev/null
adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS
adb shell appops set $PKG ACTIVATE_VPN allow
adb shell cmd locale set-app-locales $PKG --locales zh-CN
tr -d '\r' <"$CREDS" | sed -n 1,2p | adb exec-in "run-as $PKG sh -c 'mkdir -p files && cat > files/e2e-auth.txt'"

echo "--- app flow (instrumentation)"
adb logcat -c
adb shell "am instrument -w -e enterprise '$ENTERPRISE' -e auth e2e-auth.txt -e class $PKG.RealServerFlowTest $PKG.test/androidx.test.runner.AndroidJUnitRunner" \
  | tr -d '\r' >"$WORK/instr.out"
adb shell run-as $PKG rm -f files/e2e-auth.txt
adb logcat -d -v raw -s FLAPP:I | tr -d '\r' | grep '^RESULT' | mask
grep -E '^(OK|FAILURES|Tests run)' "$WORK/instr.out"
check "instrumentation flow passed" grep -q '^OK (1 test)' "$WORK/instr.out"
grep -q '^OK' "$WORK/instr.out" || grep -E 'Exception|Error|at com.fancywan' "$WORK/instr.out" | head -8 | mask
echo "--- diagnostics, logs and settings (instrumentation)"
adb logcat -c
adb shell "am instrument -w -e enterprise '$ENTERPRISE' -e auth e2e-auth.txt -e class $PKG.DiagnosticsFlowTest $PKG.test/androidx.test.runner.AndroidJUnitRunner" \
  | tr -d '\r' >"$WORK/instr2.out"
adb logcat -d -v raw -s FLAPP:I | tr -d '\r' | grep '^RESULT' | mask
grep -E '^(OK|FAILURES|Tests run)' "$WORK/instr2.out"
check "diagnostics flow passed" grep -q '^OK (1 test)' "$WORK/instr2.out"
grep -q '^OK' "$WORK/instr2.out" || grep -E 'Exception|Error|at com.fancywan' "$WORK/instr2.out" | head -8 | mask
if [ -n "$SHOTS" ]; then
  mkdir -p "$SHOTS"
  adb pull /sdcard/Android/data/$PKG/files/shots/. "$SHOTS" >/dev/null && echo "screenshots: $(ls "$SHOTS" | tr '\n' ' ')"
fi

echo "--- always-on after the app process is gone"
adb shell am force-stop $PKG
check "app process stopped" test -z "$(adb shell pidof $PKG | tr -d '\r')"
adb shell settings put secure always_on_vpn_app $PKG
adb shell settings put secure always_on_vpn_lockdown 0
adb reboot
sleep 5
adb wait-for-device
wait_boot || { echo "FAIL emulator did not come back"; exit 1; }
CONNECTED=0
for _ in $(seq 1 90); do
  if [ -n "$(tun_addr)" ] && [ "$(vpn_networks)" -ge 1 ]; then CONNECTED=1; break; fi
  sleep 2
done
check "service started by the system" test "$(adb shell dumpsys activity services $PKG | tr -d '\r' | grep -c FabricVpnService)" -ge 1
check "tun interface up after reboot" test $CONNECTED = 1
echo "tun address: $(tun_addr)" | mask
adb logcat -c
adb shell am start -W -n $PKG/.debug.E2eActivity --es cmd status >/dev/null
for _ in $(seq 1 10); do e2e_log | grep -q '^STATUS' && break; sleep 1; done
e2e_log | grep '^STATUS' | sed -E 's/ (connected_at|rx_rate|tx_rate)=[^ ]*//g' | mask
check "status connected after always-on start" grep -q '^STATUS state=connected' <<<"$(e2e_log)"
adb shell settings delete secure always_on_vpn_app
adb shell am start -W -n $PKG/.debug.E2eActivity --es cmd disconnect >/dev/null
sleep 5
check "disconnected" test -z "$(tun_addr)"

adb logcat -d -b crash | grep -F -B1 -A3 "$PKG" | head -8 | mask
echo "--- result: $([ $FAILS = 0 ] && echo PASS || echo "FAIL ($FAILS)")"
exit $FAILS
