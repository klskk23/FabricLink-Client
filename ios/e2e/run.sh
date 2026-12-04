#!/bin/bash
# Builds and runs the tunnel core's end-to-end test (needs root for utun).
#   ios/e2e/run.sh <profile.ovpn> <creds.txt>
# The profile gets pull-filters so only 1.1.1.1 goes through the tunnel (the
# machine keeps its own connection). Needs ios/ovpn3/out (ios/ovpn3/build.sh).
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
work=$(mktemp -d); trap 'rm -rf "$work"' EXIT
{ cat "$1"; printf '\npull-filter ignore "redirect-gateway"\npull-filter ignore "block-outside-dns"\nroute 1.1.1.1 255.255.255.255\n'; } > "$work/profile.ovpn"
cp "$2" "$work/creds.txt"
chmod 600 "$work"/*
swift build -c release --package-path "$here" 2>&1 | grep -E "error|warning:" || true
bin=$(swift build -c release --package-path "$here" --show-bin-path)/fl-tunnel-e2e
sudo "$bin" "$work/profile.ovpn" "$work/creds.txt"
