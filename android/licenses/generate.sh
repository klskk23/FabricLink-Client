#!/bin/bash
# Regenerates app/src/main/assets/THIRD-PARTY-NOTICES.txt (bundled in the APK)
# after dependency changes: the release runtime libraries with the licences
# from their POMs and jars, and what libovpn3.so links (OpenVPN 3 Core, the
# vcpkg packages, the NDK's libc++). Needs a built ovpn3/ (ovpn3/build.sh) and
# ANDROID_NDK_HOME; run it in the Android build image like the Gradle build:
#   docker run ... -v $PWD:/w -w /w fabriclink-android-build licenses/generate.sh
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd)
cd "$root"
[ -f ovpn3/out/VERSION ] && [ -d ovpn3/build/openvpn3 ] || { echo "build ovpn3 first (ovpn3/build.sh)" >&2; exit 1; }
deps=$(mktemp)
trap 'rm -f "$deps"' EXIT
./gradlew --no-daemon -q :app:dependencies --configuration releaseRuntimeClasspath >"$deps"
python3 licenses/notices.py "$deps" "${GRADLE_USER_HOME:-$HOME/.gradle}/caches" ovpn3 "$ANDROID_NDK_HOME" \
  app/src/main/assets/THIRD-PARTY-NOTICES.txt
