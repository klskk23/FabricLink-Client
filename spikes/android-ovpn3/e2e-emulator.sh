#!/bin/bash
# Emulator e2e for the spike: connect, probe egress through the tunnel, disconnect, check teardown.
# Inside fabriclink-spike/android-build with --device /dev/kvm; profile+creds mounted at /s.
set -u
PKG=com.fancywan.fabriclink.spike
APK=/w/app/build/outputs/apk/debug/app-debug.apk
mask() { sed -E 's/([0-9]+)\.([0-9]+)\.[0-9]+\.[0-9]+/\1.\2.x.x/g'; }
emulator -avd spike -no-window -no-audio -no-boot-anim -gpu swiftshader_indirect -no-snapshot -no-metrics >/tmp/emu.log 2>&1 &
adb wait-for-device
for i in $(seq 1 180); do [ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ] && break; sleep 2; done
echo "boot_completed=$(adb shell getprop sys.boot_completed | tr -d '\r') sdk=$(adb shell getprop ro.build.version.sdk | tr -d '\r')"
adb install -r -g "$APK" >/dev/null && echo "installed"
D=/sdcard/Android/data/$PKG/files
adb shell mkdir -p $D
adb push /s/profile.ovpn $D/profile.ovpn >/dev/null; adb push /s/creds.txt $D/creds.txt >/dev/null
adb shell appops set $PKG ACTIVATE_VPN allow
adb logcat -c
adb shell am start -n $PKG/.MainActivity --es cmd connect >/dev/null
# Accept the system VPN consent dialog (first connect only).
for i in $(seq 1 15); do
  sleep 1
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1
  b=$(adb shell cat /sdcard/ui.xml | grep -oE 'resource-id="android:id/button1"[^>]*bounds="\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]"' | grep -oE '\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]')
  if [ -n "$b" ]; then
    set -- $(echo "$b" | grep -oE '[0-9]+'); adb shell input tap $(( ($1+$3)/2 )) $(( ($2+$4)/2 )); echo "consent accepted"; break
  fi
  adb logcat -d -s FLSPIKE:I | grep -q "tun established" && break
  [ $i = 5 ] && adb shell cat /sdcard/ui.xml | grep -oE '(text|resource-id)="[^"]+"' | sort -u | head -20
done
for i in $(seq 1 60); do adb logcat -d -s FLSPIKE:I | grep -qE "PROBE tcp 8.8.8.8|FATAL" && break; sleep 1; done
echo "--- connect"
adb logcat -d -s FLSPIKE:I | grep -E "EVENT (CONNECTED|DISCONNECTED|AUTH|.*fatal=true)|eval|tun established|PROBE|connect\(\)" | sed -E 's/^.*FLSPIKE: //' | mask
echo "vpn network: $(adb shell dumpsys connectivity | grep -c 'VPN CONNECTED')"
echo "shell ping 1.1.1.1: $(adb shell ping -c 3 -W 3 1.1.1.1 | grep -oE '[0-9]+% packet loss')"
echo "tun iface: $(adb shell ip -o -4 addr | grep -E 'tun[0-9]+' | awk '{print $2, $4}' | mask)"
echo "emulator wan: $(adb shell ip -o -4 addr | grep -E '(eth0|wlan0)' | awk '{print $2, $4}' | mask | tr '\n' ' ')"
echo "--- disconnect"
adb shell am start -n $PKG/.MainActivity --es cmd disconnect >/dev/null
for i in $(seq 1 30); do adb logcat -d -s FLSPIKE:I | grep -q "SERVICE STOPPED" && break; sleep 1; done
adb logcat -d -s FLSPIKE:I | grep -E "stop requested|EVENT DISCONNECTED|connect\(\) returned|SERVICE STOPPED" | sed -E 's/^.*FLSPIKE: //' | mask
sleep 2
echo "vpn network after: $(adb shell dumpsys connectivity | grep -c 'VPN CONNECTED')"
echo "tun iface after: $(adb shell ip -o -4 addr | grep -oE 'tun[0-9]+' | head -1)"
adb shell rm -rf $D
adb logcat -d | grep -E "FATAL EXCEPTION" -A8 | head -20 | mask
adb emu kill >/dev/null 2>&1
