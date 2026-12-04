#!/bin/bash
# Builds the service and runs the integration test against a real OpenVPN
# server. Usage: run-local.sh <profile.ovpn> <creds.txt>
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
secrets=$(mktemp -d); trap 'rm -rf "$secrets"' EXIT
cp "$1" "$secrets/profile.ovpn"; cp "$2" "$secrets/creds.txt"; chmod 644 "$secrets"/*
(cd "$here/../.." && CGO_ENABLED=0 GOOS=linux go build -o "$here/bin/" ./cmd/fabriclink-service ./cmd/flctl ./test/linux/fakeserver)
docker build -q -t fabriclink-service-it "$here" >/dev/null
docker run --rm --cap-add NET_ADMIN --device /dev/net/tun \
  --sysctl net.ipv6.conf.all.disable_ipv6=0 --sysctl net.ipv6.conf.default.disable_ipv6=0 -v "$secrets:/secrets:ro" fabriclink-service-it
