#!/bin/bash
# Builds the iOS app on a Mac.
#   ios/build.sh sim       build for the simulator (no signing)
#   ios/build.sh device    build signed for a device (Xcode automatic signing)
#   ios/build.sh install   build for and install on the connected iPhone
#   ios/build.sh uitest    UI tests on an iPhone simulator (app in UI test mode)
# Local settings come from ios/build.env (not committed):
#   FL_TEAM_ID=...          Apple team for signing
#   FL_DEFAULT_SERVER=...   built-in client API address (optional)
# Needs Xcode, XcodeGen (XCODEGEN, default xcodegen) and the
# OpenVPN3 xcframework (ios/ovpn3/build.sh).
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
mode=${1:-sim}
[ -f "$here/build.env" ] && . "$here/build.env"
[ -d "$here/ovpn3/out/FLOpenVPN.xcframework" ] || { echo "run ios/ovpn3/build.sh first" >&2; exit 1; }
version=$(sed -nE 's/.*"version": *"([^"]+)".*/\1/p' "$here/../desktop/app/src-tauri/tauri.conf.json" 2>/dev/null | head -1)
"${XCODEGEN:-xcodegen}" generate --spec "$here/project.yml" --quiet
common=(-project "$here/FabricLink.xcodeproj" -scheme FabricLink -derivedDataPath "$here/build/dd"
  MARKETING_VERSION="${version:-0.0.0}" CURRENT_PROJECT_VERSION="${FL_BUILD_NUMBER:-1}"
  FL_DEFAULT_SERVER="${FL_DEFAULT_SERVER:-}")
case $mode in
  sim)
    xcodebuild "${common[@]}" -destination 'generic/platform=iOS Simulator' -configuration Debug \
      CODE_SIGNING_ALLOWED=NO build -quiet
    ;;
  uitest)
    # UI tests on the first available iPhone simulator.
    sim=$(xcrun simctl list devices available | awk -F '[()]' '/iPhone/ {print $2; exit}')
    [ -n "$sim" ] || { echo "no iPhone simulator" >&2; exit 1; }
    xcodebuild "${common[@]}" -destination "id=$sim" -configuration Debug \
      CODE_SIGNING_ALLOWED=NO -resultBundlePath "$here/build/uitest-$(date +%s).xcresult" test -quiet
    ;;
  device|install)
    : "${FL_TEAM_ID:?set FL_TEAM_ID in ios/build.env}"
    dest='generic/platform=iOS'
    register=()
    if [ "$mode" = install ]; then
      # The first physical device, by cable or paired over the network (the list also has simulators).
      dev=$(xcrun devicectl list devices 2>/dev/null | awk '/physical/ && (/ connected / || /available \(paired\)/) {for (i = 1; i < NF; i++) if ($(i+1) == "(UDID)") {print $i; exit}}')
      [ -n "$dev" ] || { echo "no device connected" >&2; exit 1; }
      # Building for the device registers it with the team when needed.
      dest="id=$dev"
      register=(-allowProvisioningDeviceRegistration)
    fi
    xcodebuild "${common[@]}" -destination "$dest" -configuration Debug \
      DEVELOPMENT_TEAM="$FL_TEAM_ID" -allowProvisioningUpdates "${register[@]}" build -quiet
    if [ "$mode" = install ]; then
      xcrun devicectl device install app --device "$dev" "$here/build/dd/Build/Products/Debug-iphoneos/FabricLink.app"
    fi
    ;;
  *) echo "usage: $0 sim|uitest|device|install" >&2; exit 2 ;;
esac
