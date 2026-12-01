#!/bin/bash
# Builds OpenVPN3 Core's ClientAPI as libovpn3.so (per ABI) plus its SWIG Java
# bindings, with OpenSSL, asio, fmt and lz4 from vcpkg (pinned baseline).
# Needs ANDROID_NDK_HOME, VCPKG_ROOT, cmake, ninja, swig.
#   ovpn3/build.sh [abi ...]     default: arm64-v8a x86_64
# Output: ovpn3/out/jniLibs/<abi>/libovpn3.so, ovpn3/out/java, ovpn3/out/VERSION
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
OVPN3_TAG=release/3.11.8
OVPN3_COMMIT=4f3bdef73245d4ee9e8216c5d65baccc9568f6ef
ABIS=("$@"); [ ${#ABIS[@]} -gt 0 ] || ABIS=(arm64-v8a x86_64)
src="$here/build/openvpn3"
if [ ! -d "$src/.git" ]; then
  git clone -q https://github.com/OpenVPN/openvpn3.git "$src"
fi
git -C "$src" fetch -q --depth 1 origin "$OVPN3_COMMIT" 2>/dev/null || true
git -C "$src" checkout -q "$OVPN3_COMMIT"
[ "$(git -C "$src" rev-parse HEAD)" = "$OVPN3_COMMIT" ] || { echo "openvpn3 checkout mismatch" >&2; exit 1; }
for abi in "${ABIS[@]}"; do
  case $abi in
    arm64-v8a) triplet=arm64-android ;;
    x86_64) triplet=x64-android ;;
    *) echo "unsupported ABI $abi" >&2; exit 1 ;;
  esac
  cmake -S "$here" -B "$here/build/$abi" -G Ninja \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_TOOLCHAIN_FILE="$VCPKG_ROOT/scripts/buildsystems/vcpkg.cmake" \
    -DVCPKG_CHAINLOAD_TOOLCHAIN_FILE="$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake" \
    -DVCPKG_TARGET_TRIPLET=$triplet -DVCPKG_OVERLAY_PORTS="$src/deps/vcpkg-ports" \
    -DVCPKG_MANIFEST_DIR="$here" \
    -DANDROID_ABI=$abi -DANDROID_PLATFORM=26 -DANDROID_STL=c++_static \
    -DOVPN3_DIR="$src"
  cmake --build "$here/build/$abi"
  mkdir -p "$here/out/jniLibs/$abi"
  cp "$here/build/$abi/libovpn3.so" "$here/out/jniLibs/$abi/"
done
rm -rf "$here/out/java" && mkdir -p "$here/out/java"
cp -r "$here/build/${ABIS[0]}/java/"* "$here/out/java/"
echo "openvpn3 $OVPN3_TAG $OVPN3_COMMIT" > "$here/out/VERSION"
ls -la "$here"/out/jniLibs/*
