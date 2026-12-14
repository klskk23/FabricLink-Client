#!/bin/bash
# Builds the iOS app on a Mac.
#   ios/build.sh sim       build for the simulator (no signing)
#   ios/build.sh device    build signed for a device (Xcode automatic signing)
#   ios/build.sh install   build for and install on the connected iPhone
#   ios/build.sh uitest    UI tests on an iPhone simulator (app in UI test mode)
#   ios/build.sh screenshots  App Store screenshots, iPhone medium (6.3",
#                          the required size) and large (6.9"), iPad 13",
#                          English and Chinese (ios/build/screenshots)
#   ios/build.sh release   App Store archive and .ipa (ios/build/release)
#   ios/build.sh upload    upload that archive to App Store Connect (TestFlight)
# Local settings come from ios/build.env (not committed):
#   FL_TEAM_ID=...          Apple team for signing
#   FL_DEFAULT_SERVER=...   built-in client API address (optional)
#   FL_ICP_NUMBER=...       ICP filing number shown in Settings (optional; App Store builds)
#   FL_BUILD_NUMBER=...     build number (CI: the run number; default 1)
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
  FL_DEFAULT_SERVER="${FL_DEFAULT_SERVER:-}" FL_ICP_NUMBER="${FL_ICP_NUMBER:-}")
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
      CODE_SIGNING_ALLOWED=NO -resultBundlePath "$here/build/uitest-$(date +%s).xcresult" \
      -skip-testing:FabricLinkUITests/Screenshots test -quiet
    ;;
  screenshots)
    # iPhone Pro (medium display, 1206x2622: the size App Store Connect
    # requires), iPhone Pro Max (large, 1320x2868) and iPad Pro 13" (2064x2752)
    # simulators, with a clean status bar; files named <order>-<screen>.png.
    out="$here/build/screenshots"
    failed=0
    rm -rf "$out" && mkdir -p "$out"
    xcodebuild "${common[@]}" -destination 'generic/platform=iOS Simulator' -configuration Debug \
      CODE_SIGNING_ALLOWED=NO build-for-testing -quiet
    for device in "iPhone [0-9]+ Pro" "iPhone [0-9]+ Pro Max" "iPad Pro 13-inch"; do
      sim=$(xcrun simctl list devices available | grep -E "^ +$device \(" | tail -1 | grep -oE '[0-9A-F]{8}(-[0-9A-F]{4}){3}-[0-9A-F]{12}')
      [ -n "$sim" ] || { echo "no simulator matching $device" >&2; exit 1; }
      name=$(xcrun simctl list devices available | grep "$sim" | sed -E 's/^ +//; s/ \([0-9A-F-]{36}\).*//')
      xcrun simctl boot "$sim" 2>/dev/null || true
      xcrun simctl bootstatus "$sim" -b >/dev/null
      xcrun simctl status_bar "$sim" override --time 9:41 --dataNetwork wifi --wifiMode active --wifiBars 3 \
        --cellularMode active --cellularBars 4 --batteryState charged --batteryLevel 100
      for lang in en zh-Hans; do
        r="$out/$lang-$sim.xcresult"
        ok=1
        TEST_RUNNER_FL_SHOT_LANG=$lang xcodebuild "${common[@]}" -destination "id=$sim" -configuration Debug \
          CODE_SIGNING_ALLOWED=NO -resultBundlePath "$r" -only-testing:FabricLinkUITests/Screenshots test-without-building -quiet || ok=0
        if [ $ok = 0 ]; then
          echo "screenshots failed on $sim ($lang):"
          xcrun xcresulttool get test-results tests --path "$r" | grep -E '"name" : ".*(:|failed|Failed)' | head -10
          failed=1
        fi
        dir="$out/$name/$lang"; mkdir -p "$dir"
        xcrun xcresulttool export attachments --path "$r" --output-path "$dir"
        # Rename the exported files after the attachment names given by the test.
        python3 - "$dir" <<'PY'
import json, os, re, sys
d = sys.argv[1]
for test in json.load(open(os.path.join(d, "manifest.json"))):
    for a in test["attachments"]:
        m = re.match(r"(\d\d-[a-z]+)", a["suggestedHumanReadableName"])
        if m:
            os.rename(os.path.join(d, a["exportedFileName"]), os.path.join(d, m[1] + ".png"))
os.remove(os.path.join(d, "manifest.json"))
PY
        rm -rf "$r"
      done
      xcrun simctl shutdown "$sim" || true
    done
    find "$out" -name '*.png' | sort | while read -r f; do
      echo "$f $(sips -g pixelWidth -g pixelHeight "$f" | awk '/pixel/ {printf "%s ", $2}')"
    done
    [ $failed = 0 ]
    ;;
  release|upload)
    # App Store build: archive (Release), export the .ipa (release) or
    # upload it to App Store Connect (upload, after release).
    # Signing: with FL_SIGN_CERT (SHA-1 of FabricLink's own Apple Distribution
    # certificate, in the keychain) and its App Store profiles installed,
    # manual signing with that certificate (CI; the certificate is the one
    # in the ICP filing). Without it, Xcode-managed signing.
    # ASC_KEY_PATH/ASC_KEY_ID/ASC_ISSUER_ID: App Store Connect API key (CI);
    # otherwise the account logged into Xcode.
    : "${FL_TEAM_ID:?set FL_TEAM_ID}"
    auth=(-allowProvisioningUpdates)
    if [ -n "${ASC_KEY_PATH:-}" ]; then
      auth+=(-authenticationKeyPath "$ASC_KEY_PATH" -authenticationKeyID "${ASC_KEY_ID:?}" -authenticationKeyIssuerID "${ASC_ISSUER_ID:?}")
    fi
    app_profile="FabricLink App Store"; tunnel_profile="FabricLink Tunnel App Store"
    if [ -n "${FL_SIGN_CERT:-}" ]; then
      signing=(CODE_SIGN_STYLE=Manual CODE_SIGN_IDENTITY="$FL_SIGN_CERT"
        FL_PROFILE_APP="$app_profile" FL_PROFILE_TUNNEL="$tunnel_profile")
      archive_auth=()
      export_signing="<key>signingStyle</key><string>manual</string>
  <key>signingCertificate</key><string>$FL_SIGN_CERT</string>
  <key>provisioningProfiles</key><dict>
    <key>com.fancywan.fabriclink</key><string>$app_profile</string>
    <key>com.fancywan.fabriclink.tunnel</key><string>$tunnel_profile</string>
  </dict>"
    else
      signing=()
      archive_auth=("${auth[@]}")
      export_signing="<key>signingStyle</key><string>automatic</string>"
    fi
    out="$here/build/release"
    options() { # export options for destination $1 (export or upload)
      cat > "$out/export-$1.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
  <key>method</key><string>app-store-connect</string>
  <key>destination</key><string>$1</string>
  <key>teamID</key><string>$FL_TEAM_ID</string>
  $export_signing
  <key>uploadSymbols</key><true/>
  <key>manageAppVersionAndBuildNumber</key><false/>
</dict></plist>
PLIST
    }
    if [ "$mode" = release ]; then
      rm -rf "$out" && mkdir -p "$out"
      xcodebuild "${common[@]}" -destination 'generic/platform=iOS' -configuration Release \
        DEVELOPMENT_TEAM="$FL_TEAM_ID" ${signing[@]+"${signing[@]}"} ${archive_auth[@]+"${archive_auth[@]}"} -archivePath "$out/FabricLink.xcarchive" archive -quiet
      options export
      xcodebuild -exportArchive -archivePath "$out/FabricLink.xcarchive" -exportOptionsPlist "$out/export-export.plist" \
        -exportPath "$out/ipa" ${archive_auth[@]+"${archive_auth[@]}"} -quiet
      ls -l "$out/ipa"/*.ipa
    else
      [ -d "$out/FabricLink.xcarchive" ] || { echo "run ios/build.sh release first" >&2; exit 1; }
      options upload
      xcodebuild -exportArchive -archivePath "$out/FabricLink.xcarchive" -exportOptionsPlist "$out/export-upload.plist" \
        -exportPath "$out/upload" "${auth[@]}"
    fi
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
      DEVELOPMENT_TEAM="$FL_TEAM_ID" -allowProvisioningUpdates ${register[@]+"${register[@]}"} build -quiet
    if [ "$mode" = install ]; then
      xcrun devicectl device install app --device "$dev" "$here/build/dd/Build/Products/Debug-iphoneos/FabricLink.app"
    fi
    ;;
  *) echo "usage: $0 sim|uitest|screenshots|release|upload|device|install" >&2; exit 2 ;;
esac
