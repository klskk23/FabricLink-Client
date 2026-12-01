#!/bin/bash
# Builds a universal (arm64 + x86_64) OpenVPN for macOS 13+ with OpenSSL, LZ4
# and LZO linked statically, plus the licences of all four.
# Usage: build-openvpn.sh <out-dir>   →  <out-dir>/openvpn, <out-dir>/licenses/
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
mkdir -p "$1"; out=$(cd "$1" && pwd)
work=$(mktemp -d); trap 'rm -rf "$work"' EXIT
pin() { sed -n "s/^$1=//p" "$here/openvpn-sources.pin"; }
export MACOSX_DEPLOYMENT_TARGET=13.0
jobs=$(sysctl -n hw.ncpu)

fetch() { # fetch NAME → extracted source dir on stdout
  # NAME_URL may list mirrors; the pinned hash decides what is accepted.
  local urls sha file u
  urls=$(pin "$1_URL"); sha=$(pin "$1_SHA256"); file="$work/$(basename "${urls%% *}")"
  if [ ! -f "$file" ]; then
    for u in $urls; do
      curl -fsSL --retry 5 --retry-all-errors --retry-delay 3 "$u" -o "$file" && break
      echo "download failed: $u" >&2; rm -f "$file"
    done
  fi
  echo "$sha  $file" | shasum -a 256 -c - >&2
  tar -xzf "$file" -C "$work"
  echo "$work/$(tar -tzf "$file" | head -1 | cut -d/ -f1)"
}

build_arch() { # build_arch arm64|x86_64
  local arch=$1 host prefix src cc
  case $arch in arm64) host=aarch64-apple-darwin; ossl=darwin64-arm64-cc ;; x86_64) host=x86_64-apple-darwin; ossl=darwin64-x86_64-cc ;; esac
  prefix="$work/prefix-$arch"; cc="clang -arch $arch"
  mkdir -p "$prefix/lib" "$prefix/include"

  src=$(fetch LZO); (cd "$src" && ./configure -q --host=$host --prefix="$prefix" --disable-shared --enable-static CC="$cc" && make -s -j"$jobs" && make -s install); rm -rf "$src"
  src=$(fetch LZ4); (cd "$src" && make -s -C lib -j"$jobs" liblz4.a CC="$cc" && cp lib/liblz4.a "$prefix/lib/" && cp lib/lz4.h lib/lz4hc.h lib/lz4frame.h "$prefix/include/"); rm -rf "$src"
  src=$(fetch OPENSSL); (cd "$src" && ./Configure $ossl no-shared no-tests no-docs no-apps --prefix="$prefix" --libdir=lib -mmacosx-version-min=$MACOSX_DEPLOYMENT_TARGET >/dev/null && make -s -j"$jobs" && make -s install_sw); rm -rf "$src"
  rm -f "$prefix"/lib/*.dylib   # link the static archives
  src=$(fetch OPENVPN)
  (cd "$src" && ./configure -q --host=$host CC="$cc" \
      OPENSSL_CFLAGS="-I$prefix/include" OPENSSL_LIBS="-L$prefix/lib -lssl -lcrypto" \
      LZO_CFLAGS="-I$prefix/include" LZO_LIBS="-L$prefix/lib -llzo2" \
      LZ4_CFLAGS="-I$prefix/include" LZ4_LIBS="-L$prefix/lib -llz4" \
      LDFLAGS="-L$prefix/lib" CPPFLAGS="-I$prefix/include" \
      --enable-lzo --enable-lz4 --disable-pkcs11 --disable-plugins --disable-plugin-auth-pam --disable-plugin-down-root \
    && make -s -j"$jobs")
  cp "$src/src/openvpn/openvpn" "$work/openvpn-$arch"
  rm -rf "$src"
}

build_arch arm64
build_arch x86_64
lipo -create -output "$out/openvpn" "$work/openvpn-arm64" "$work/openvpn-x86_64"
lipo -info "$out/openvpn"

# Only system libraries may be linked dynamically.
# (Library lines are indented; per-architecture headers are not.)
otool -L "$out/openvpn"
if otool -L "$out/openvpn" | grep -E '^\s' | grep -vE '^\s+(/usr/lib/|/System/Library/)'; then
  echo "unexpected dynamic libraries" >&2; exit 1
fi

mkdir -p "$out/licenses"
src=$(fetch OPENVPN); cp "$src/COPYING" "$out/licenses/OpenVPN-COPYING.txt"; cp "$src/COPYRIGHT.GPL" "$out/licenses/OpenVPN-COPYRIGHT.GPL.txt" 2>/dev/null || true
src=$(fetch OPENSSL); cp "$src/LICENSE.txt" "$out/licenses/OpenSSL-LICENSE.txt"
src=$(fetch LZ4); cp "$src/LICENSE" "$out/licenses/LZ4-LICENSE.txt"
src=$(fetch LZO); cp "$src/COPYING" "$out/licenses/LZO-COPYING.txt"
"$out/openvpn" --version | head -1 || true
