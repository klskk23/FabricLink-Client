#!/bin/bash
# Removes FabricLink. Run as root:
#   sudo /Library/FabricLink/uninstall.sh
# Saved VPN passwords stay in the user's keychain (Keychain Access → "FabricLink").
set -u
[ "$(id -u)" = 0 ] || { echo "run with sudo" >&2; exit 1; }
# Stopping the service disconnects and restores DNS.
launchctl bootout system/com.fancywan.fabriclink.service 2>/dev/null || true
for i in $(seq 1 30); do pgrep -qx fabriclink-service || break; sleep 1; done
console=$(stat -f %Su /dev/console)
pkill -x FabricLink 2>/dev/null || true
rm -f /Library/LaunchDaemons/com.fancywan.fabriclink.service.plist /var/run/fabriclink-service.sock
rm -rf /Applications/FabricLink.app "/Library/Application Support/FabricLink" /Library/Logs/FabricLink /var/run/fabriclink
if [ -n "$console" ] && [ "$console" != root ]; then
  home=$(dscl . -read "/Users/$console" NFSHomeDirectory 2>/dev/null | awk '{print $2}')
  [ -n "$home" ] && rm -f "$home/Library/LaunchAgents/FabricLink.plist"
fi
pkgutil --forget com.fancywan.fabriclink >/dev/null 2>&1 || true
rm -rf /Library/FabricLink
echo "FabricLink removed."
