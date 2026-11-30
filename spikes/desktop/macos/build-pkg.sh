#!/bin/bash
# Builds an ad-hoc signed pkg that installs the spike service as a launchd daemon.
# Usage: build-pkg.sh <fabriclink-service binary> <openvpn binary path on target> <out.pkg>
set -euo pipefail
svc=$1; openvpn=$2; out=$3
here=$(cd "$(dirname "$0")" && pwd)
work=$(mktemp -d)
mkdir -p "$work/root/usr/local/libexec/fabriclink" "$work/root/Library/LaunchDaemons" "$work/scripts"
install -m 0755 "$svc" "$work/root/usr/local/libexec/fabriclink/fabriclink-service"
codesign --force -s - "$work/root/usr/local/libexec/fabriclink/fabriclink-service"
sed "s|@OPENVPN@|$openvpn|" "$here/com.fancywan.fabriclink.service.plist" > "$work/root/Library/LaunchDaemons/com.fancywan.fabriclink.service.plist"
install -m 0755 "$here/postinstall" "$work/scripts/postinstall"
pkgbuild --root "$work/root" --scripts "$work/scripts" --identifier com.fancywan.fabriclink.pkg \
  --version 0.0.1 --install-location / "$out"
rm -rf "$work"
