#!/bin/bash
# Assembles the macOS package.
# Usage: build-pkg.sh <FabricLink.app> <bin-dir> <openvpn-dir> <version> <out.pkg>
#   bin-dir:     fabriclink-service, flctl (universal, signed)
#   openvpn-dir: openvpn, licenses/ (from build-openvpn.sh)
set -euo pipefail
app=$1; bin=$2; ovpn=$3; version=$4; out=$5
here=$(cd "$(dirname "$0")" && pwd)
work=$(mktemp -d); trap 'rm -rf "$work"' EXIT
libexec="$work/root/Library/FabricLink"
mkdir -p "$work/root/Applications" "$libexec/licenses" "$work/root/Library/LaunchDaemons" "$work/scripts"
ditto "$app" "$work/root/Applications/FabricLink.app"
install -m 0755 "$bin/fabriclink-service" "$bin/flctl" "$libexec/"
[ -f "$bin/fabriclink-dns-snapshot" ] && install -m 0755 "$bin/fabriclink-dns-snapshot" "$libexec/"
install -m 0755 "$ovpn/openvpn" "$libexec/openvpn"
cp "$ovpn"/licenses/* "$libexec/licenses/"
# All third-party components and their licences (GPL: OpenVPN is distributed).
cp "$here/../../app/licenses/THIRD-PARTY-NOTICES.txt" "$libexec/licenses/"
install -m 0755 "$here/uninstall.sh" "$libexec/uninstall.sh"
# Code signatures: Developer ID when FL_SIGN_APP names one (CI), ad-hoc
# otherwise. The service checks them on its callers. Not notarized (D17).
sign=(--sign -)
[ -n "${FL_SIGN_APP:-}" ] && sign=(--sign "$FL_SIGN_APP" --timestamp)
for f in "$libexec"/openvpn "$libexec"/fabriclink-service "$libexec"/flctl "$libexec"/fabriclink-dns-snapshot; do
  [ -f "$f" ] && codesign --force "${sign[@]}" --options runtime "$f"
done
install -m 0644 "$here/com.fancywan.fabriclink.service.plist" "$work/root/Library/LaunchDaemons/"
install -m 0755 "$here/preinstall" "$here/postinstall" "$work/scripts/"
pkgbuild --analyze --root "$work/root" "$work/components.plist" >/dev/null
/usr/libexec/PlistBuddy -c "Set :0:BundleIsRelocatable false" "$work/components.plist"
pkgsign=()
[ -n "${FL_SIGN_INSTALLER:-}" ] && pkgsign=(--sign "$FL_SIGN_INSTALLER" --timestamp)
pkgbuild --root "$work/root" --component-plist "$work/components.plist" --scripts "$work/scripts" \
  --identifier com.fancywan.fabriclink --version "$version" --install-location / --ownership recommended \
  "${pkgsign[@]}" "$out"
