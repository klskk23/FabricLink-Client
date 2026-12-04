#!/bin/bash
# Builds the iOS app on a Mac.
#   ios/build.sh sim       build for the simulator (no signing)
#   ios/build.sh device    build signed for a device (Xcode automatic signing)
#   ios/build.sh install   build for and install on the connected iPhone
#   ios/build.sh uitest    UI tests on an iPhone simulator (app in UI test mode)
#   ios/build.sh release   App Store archive and .ipa (ios/build/release)
#   ios/build.sh upload    upload that archive to App Store Connect (TestFlight)
# Local settings come from ios/build.env (not committed):
#   FL_TEAM_ID=...          Apple team for signing
#   FL_DEFAULT_SERVER=...   built-in client API address (optional)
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
  *) echo "usage: $0 sim|uitest|release|upload|device|install" >&2; exit 2 ;;
esac
