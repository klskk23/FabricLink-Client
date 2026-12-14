#!/bin/bash
# Builds and runs the tunnel core's end-to-end test (needs root for utun).
#   ios/e2e/run.sh <profile.ovpn> <creds.txt> <target>
# <target>: an IPv4 address on the node's side that answers ping (the test
# node does not forward traffic to the internet). The profile gets
# pull-filters so only the target goes through the tunnel (the machine keeps
# its own connection). Needs ios/ovpn3/out (ios/ovpn3/build.sh).
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
work=$(mktemp -d); trap 'rm -rf "$work"' EXIT
{ cat "$1"; printf '\npull-filter ignore "redirect-gateway"\npull-filter ignore "block-outside-dns"\nroute %s 255.255.255.255\n' "$3"; } > "$work/profile.ovpn"
cp "$2" "$work/creds.txt"
chmod 600 "$work"/*
swift build -c release --package-path "$here" 2>&1 | grep -E "error|warning:" || true
bin=$(swift build -c release --package-path "$here" --show-bin-path)/fl-tunnel-e2e
sudo "$bin" "$work/profile.ovpn" "$work/creds.txt" "$3"
