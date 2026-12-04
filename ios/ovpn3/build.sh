#!/bin/bash
# Builds FLOpenVPN.xcframework: OpenVPN3 Core's ClientAPI with the
# Objective-C wrapper, merged with OpenSSL and lz4 from vcpkg (pinned
# baseline), for iPhone (arm64), the simulator (arm64) and macOS (arm64,
# used only by the tunnel core's end-to-end test).
# Needs Xcode and VCPKG_ROOT (a bootstrapped vcpkg checkout); vcpkg fetches
# cmake and ninja itself when they are missing.
# Output: ios/ovpn3/out/FLOpenVPN.xcframework, ios/ovpn3/out/VERSION
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
OVPN3_TAG=release/3.11.8
OVPN3_COMMIT=4f3bdef73245d4ee9e8216c5d65baccc9568f6ef
: "${VCPKG_ROOT:?set VCPKG_ROOT}"
src="$here/build/openvpn3"
if [ ! -d "$src/.git" ]; then
  git clone -q https://github.com/OpenVPN/openvpn3.git "$src"
fi
git -C "$src" fetch -q --depth 1 origin "$OVPN3_COMMIT" 2>/dev/null || true
git -C "$src" checkout -q "$OVPN3_COMMIT"
[ "$(git -C "$src" rev-parse HEAD)" = "$OVPN3_COMMIT" ] || { echo "openvpn3 checkout mismatch" >&2; exit 1; }

tool() { # path to a tool, fetched by vcpkg when not installed
  command -v "$1" 2>/dev/null || "$VCPKG_ROOT/vcpkg" fetch "$1" --x-stderr-status 2>/dev/null | tail -1
}
CMAKE=$(tool cmake); NINJA=$(tool ninja)

libs=()
for sdk in iphoneos iphonesimulator macosx; do
  case $sdk in
    iphoneos) triplet=arm64-ios-fl; sys=(-DCMAKE_SYSTEM_NAME=iOS -DCMAKE_OSX_DEPLOYMENT_TARGET=16.0) ;;
    iphonesimulator) triplet=arm64-ios-simulator-fl; sys=(-DCMAKE_SYSTEM_NAME=iOS -DCMAKE_OSX_DEPLOYMENT_TARGET=16.0) ;;
    # macOS: only for the tunnel core's end-to-end test (ios/e2e), not shipped.
    macosx) triplet=arm64-osx-fl; sys=(-DCMAKE_OSX_DEPLOYMENT_TARGET=13.0) ;;
  esac
  b="$here/build/$sdk"
  "$CMAKE" -S "$here" -B "$b" -G Ninja -DCMAKE_MAKE_PROGRAM="$NINJA" \
    -DCMAKE_BUILD_TYPE=Release \
    "${sys[@]}" -DCMAKE_OSX_SYSROOT=$sdk -DCMAKE_OSX_ARCHITECTURES=arm64 \
    -DCMAKE_TOOLCHAIN_FILE="$VCPKG_ROOT/scripts/buildsystems/vcpkg.cmake" \
    -DVCPKG_TARGET_TRIPLET=$triplet -DVCPKG_OVERLAY_TRIPLETS="$here/triplets" \
    -DVCPKG_OVERLAY_PORTS="$src/deps/vcpkg-ports" -DVCPKG_MANIFEST_DIR="$here" \
    -DVCPKG_INSTALLED_DIR="$here/build/vcpkg_installed" \
    -DOVPN3_DIR="$src" >/dev/null
  "$CMAKE" --build "$b"
  inst="$here/build/vcpkg_installed/$triplet/lib"
  libtool -static -o "$b/libFLOpenVPNAll.a" "$b/libFLOpenVPN.a" "$inst/libssl.a" "$inst/libcrypto.a" "$inst/liblz4.a" 2>/dev/null
  libs+=(-library "$b/libFLOpenVPNAll.a" -headers "$b/include")
  rm -rf "$b/include" && mkdir -p "$b/include/FLOpenVPN"
  cp "$here/src/FLOpenVPN.h" "$here/src/module.modulemap" "$b/include/FLOpenVPN/"
done
rm -rf "$here/out" && mkdir -p "$here/out"
xcodebuild -create-xcframework "${libs[@]}" -output "$here/out/FLOpenVPN.xcframework" >/dev/null
echo "openvpn3 $OVPN3_TAG $OVPN3_COMMIT" > "$here/out/VERSION"
ls -la "$here/out/FLOpenVPN.xcframework"
