#!/bin/bash
# Usage inside container: probe.sh <logfile> <ready-pattern>
# Waits for the tunnel, then checks tunnel address, peer reachability and egress via tunnel.
log=$1; pat=$2
for i in $(seq 1 40); do grep -q "$pat" "$log" && break; sleep 1; done
grep -q "$pat" "$log" || { echo "RESULT: tunnel not established"; grep -E "AUTH_FAILED|ERROR|error" "$log" | head -5; exit 1; }
sleep 2
dev=$(ip -o -4 addr | awk '/tun/{print $2; exit}')
echo "tun device: ${dev:-none}"
peer=$(ip -o -4 addr show dev "$dev" | grep -oE 'peer [0-9.]+' | cut -d' ' -f2)
gw=$(ip route show 0.0.0.0/1 | awk '{print $3; exit}')
for t in $peer $gw; do echo "ping tunnel gateway: $(ping -c 3 -W 2 "$t" | grep -oE '[0-9]+% packet loss')"; break; done
echo "egress route for 1.1.1.1: $(ip route get 1.1.1.1 | grep -oE 'dev [a-z0-9]+')"
echo "ping 1.1.1.1 via tunnel: $(ping -c 3 -W 3 1.1.1.1 | grep -oE '[0-9]+% packet loss')"
