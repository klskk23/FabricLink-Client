#!/bin/bash
# Builds libovpn3.so for the given ABIs plus the SWIG Java bindings.
# Run inside fabriclink-spike/android-build with the spike dir mounted at /w.
set -euo pipefail
OVPN3_REF=${OVPN3_REF:-cff0fa4205c2d88dcb59c695f41c89fea2f254c7}
ABIS=${ABIS:-"x86_64 arm64-v8a"}
cd /w
if [ ! -d build/openvpn3 ]; then
  git clone -q https://github.com/OpenVPN/openvpn3.git build/openvpn3
fi
git -C build/openvpn3 checkout -q "$OVPN3_REF"
for abi in $ABIS; do
  case $abi in x86_64) triplet=x64-android;; arm64-v8a) triplet=arm64-android;; *) echo "bad abi $abi"; exit 1;; esac
  cmake -S jni -B build/$abi -G Ninja \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_TOOLCHAIN_FILE=$VCPKG_ROOT/scripts/buildsystems/vcpkg.cmake \
    -DVCPKG_CHAINLOAD_TOOLCHAIN_FILE=$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake \
    -DVCPKG_TARGET_TRIPLET=$triplet -DVCPKG_OVERLAY_PORTS=/w/build/openvpn3/deps/vcpkg-ports \
    -DANDROID_ABI=$abi -DANDROID_PLATFORM=26 -DANDROID_STL=c++_static \
    -DOVPN3_DIR=/w/build/openvpn3
  cmake --build build/$abi
  mkdir -p out/jniLibs/$abi
  cp build/$abi/libovpn3.so out/jniLibs/$abi/
done
rm -rf out/java && mkdir -p out/java && cp -r build/$(echo $ABIS | cut -d' ' -f1)/java/* out/java/
echo "openvpn3 $OVPN3_REF" > out/VERSION
ls -la out/jniLibs/*
