#!/bin/bash
# Runs inside the test container. /secrets holds profile.ovpn, creds.txt
# (username, password) and target (an address on the node's side that answers
# ping; the test node does not forward traffic to the internet); none is ever
# printed. Addresses in output are masked.
set -uo pipefail
mask() { sed -E 's/[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+/x.x.x.x/g'; }
pass=0; fail=0
check() { # check <name> <command...>
  local name=$1; shift
  if "$@"; then echo "PASS $name"; pass=$((pass+1)); else echo "FAIL $name"; fail=$((fail+1)); fi
}
as() { local u=$1; shift; setpriv --reuid="$u" --regid="$u" --clear-groups "$@"; }
# code: exit status and the error code (first stderr line) of a flctl call
code() { local u=$1; shift; as "$u" flctl "$@" >/dev/null 2>/tmp/err; echo "$? $(head -1 /tmp/err)"; }
wait_state() { as alice flctl wait "$@" | mask; }

mkdir -p /work && cp /secrets/profile.ovpn /work/profile.ovpn
# Keep the container's own default route; route 1.1.1.1 (diagnostics path
# labels) and the ping target through the tunnel.
target=$(head -1 /secrets/target)
printf 'pull-filter ignore "redirect-gateway"\npull-filter ignore "block-outside-dns"\nroute 1.1.1.1 255.255.255.255\nroute %s 255.255.255.255\n' "$target" >> /work/profile.ovpn
cp /secrets/creds.txt /work/creds.txt
{ head -1 /secrets/creds.txt; echo "definitely-wrong-password"; } > /work/wrong.txt
cp /work/profile.ovpn /work/denied.ovpn && echo "up /bin/sh" >> /work/denied.ovpn
chmod 644 /work/*

# A real system has a machine id (the device fingerprint's source); the
# minimal container image does not.
[ -s /etc/machine-id ] || head -c 16 /dev/urandom | od -An -tx1 | tr -d ' \n' > /etc/machine-id
FABRICLINK_OPENVPN=/usr/sbin/openvpn fabriclink-service serve >/tmp/service.log 2>&1 &
for i in $(seq 1 50); do [ -S /var/run/fabriclink-service.sock ] && break; sleep 0.1; done

r=$(code 65534 status)
check "nobody is rejected" test "$r" = "3 forbidden"
check "denied directive is refused" test "$(code alice connect /work/denied.ovpn /work/creds.txt)" = "3 profile_rejected"

# A dual-stack network: a global IPv6 address and default route on a dummy
# interface (the servers push no IPv6). Connected, IPv6 must go into the
# tunnel and be refused there, not leave through this network.
v6=2606:4700:4700::1111
ip link add dummy0 type dummy && ip link set dummy0 up && ip -6 addr add 2001:db8:1::2/64 dev dummy0 nodad &&
  ip -6 route add default via 2001:db8:1::1 dev dummy0
check "ipv6: local route before connecting" bash -c "ip -6 route get $v6 | grep -q 'dev dummy0'"

as alice flctl connect /work/profile.ovpn /work/creds.txt >/dev/null
check "alice connects" wait_state connected 60
check "ipv6: placeholder address on tun0" bash -c "ip -6 addr show dev tun0 | grep -q 'fd3c:1e5a:9b47::2/64'"
check "ipv6: routed into the tunnel" bash -c "ip -6 route get $v6 | grep -q 'dev tun0'"
check "ipv6: refused at once (no route)" bash -c "timeout 5 ping -6 -c 1 -W 3 $v6 2>&1 | grep -q 'Destination unreachable'"
st=$(as alice flctl status)
check "status reports tunnel" test "$(jq -r '.is_owner and (.tunnel_ip|length>0) and .interface=="tun0" and .driver=="tun"' <<<"$st")" = true
check "route 1.1.1.1 via tun0" bash -c "ip route get 1.1.1.1 | grep -q 'dev tun0'"
check "ping through tunnel" bash -c "ip route get $target | grep -q 'dev tun0' && ping -c 3 -W 3 -q $target >/dev/null"
sleep 2
st=$(as alice flctl status)
check "traffic counted" test "$(jq -r '.rx_bytes > 0 and .tx_bytes > 0' <<<"$st")" = true

# Diagnostics label the path: 1.1.1.1 is routed into the tunnel, 9.9.9.9 is not.
lat=$(as alice flctl call diag.latency '{"hosts":["1.1.1.1","9.9.9.9"]}')
check "diag: tunnel path" test "$(jq -r '.results[]|select(.host=="1.1.1.1")|.path' <<<"$lat")" = tunnel
check "diag: local path" test "$(jq -r '.results[]|select(.host=="9.9.9.9")|.path' <<<"$lat")" = local
check "diag: targets list the server" test "$(as alice flctl call diag.targets | jq '[.targets[]?]|length>0')" = true
check "diag: bob gets no targets" test "$(as bob flctl call diag.targets | jq '[.targets[]?]|length')" = 0

bst=$(as bob flctl status)
check "bob sees in use, no details" test "$(jq -r '(.is_owner|not) and .owner.name=="alice" and .node==null and .tunnel_ip==null' <<<"$bst")" = true
check "bob cannot disconnect" test "$(code bob disconnect)" = "3 forbidden"
check "bob cannot connect" test "$(code bob connect /work/profile.ovpn /work/creds.txt)" = "3 busy"

pkill -9 -x openvpn
check "reports reconnecting after OpenVPN is killed" wait_state reconnecting 15
check "reconnects" wait_state connected 90
check "route 1.1.1.1 via tun0 again" bash -c "ip route get 1.1.1.1 | grep -q 'dev tun0'"
check "ping after reconnect" bash -c "ping -c 3 -W 3 -q $target >/dev/null"

as alice flctl disconnect >/dev/null
check "disconnects" wait_state idle 30
check "route removed" bash -c "! ip route get 1.1.1.1 | grep -q 'dev tun0'"
check "ipv6: local route again after disconnecting" bash -c "ip -6 route get $v6 | grep -q 'dev dummy0'"
check "no OpenVPN left" bash -c "! pgrep -x openvpn"
check "run dir empty" bash -c "[ -z \"\$(ls -A /run/fabriclink)\" ]"

as alice flctl connect /work/profile.ovpn /work/wrong.txt >/dev/null
out=$(as alice flctl wait failed 60 | mask)
check "wrong password fails" test "$(jq -r .error.code <<<"$out")" = auth_failed
sleep 5
check "no retry after auth failure" test "$(grep -c 'reconnecting in' /tmp/service.log)" = 1

# Usage reports: a local stand-in server receives the session and its
# per-minute traffic, which must match the tunnel's own byte counter.
fakeserver /tmp/reports.jsonl >/tmp/fakeserver.log 2>&1 &
sleep 0.5
FLCTL_TELEMETRY='{"server":"http://127.0.0.1:18080","enterprise":"IT0001"}' as alice flctl connect /work/profile.ovpn /work/creds.txt >/dev/null
check "connects with usage reporting" wait_state connected 60
rx0=$(as alice flctl status | jq '.rx_bytes')
ping -c 40 -i 0.2 -s 1400 -q "$target" >/dev/null 2>&1
# Let a minute boundary pass so at least one full minute is closed.
sleep $(( 62 - $(date +%S | sed 's/^0//') ))
ping -c 40 -i 0.2 -s 1400 -q "$target" >/dev/null 2>&1
sleep 2
rx=$(as alice flctl status | jq '.rx_bytes')
as alice flctl disconnect >/dev/null
check "disconnects after reporting" wait_state idle 30
sleep 6
check "usage: reports received" test -s /tmp/reports.jsonl
check "usage: up and down events" test "$(jq -rs '[.[].events[]?.k] | join(",")' /tmp/reports.jsonl)" = "up,down"
check "usage: node and tunnel IP in up" test "$(jq -rs '[.[].events[]? | select(.k=="up")][0] | (.node=="flctl" and (.ip|length>0) and (.u|length>0))' /tmp/reports.jsonl)" = true
sum=$(jq -s '[.[].samples[]?.m[][0]] | add // 0' /tmp/reports.jsonl)
minutes=$(jq -s '[.[].samples[]?.m[]] | length' /tmp/reports.jsonl)
check "usage: at least two minutes reported ($minutes)" test "$minutes" -ge 2
# Reports start at the first sample after connecting, so compare with the
# counter's growth since then (the handshake before it is not reported).
grown=$(( rx - rx0 ))
echo "usage: tunnel counted $grown bytes received since connecting, reports carry $sum"
check "usage: at least 64 KiB reported" test "$sum" -ge 65536
check "usage: reported download matches the tunnel counter (within 8 KiB)" test $(( grown - sum <= 8192 && sum - grown <= 8192 )) = 1

# A reinstall (device credentials gone) registers with the same fingerprint.
rm -f /var/lib/fabriclink/devices.json
FLCTL_TELEMETRY='{"server":"http://127.0.0.1:18080","enterprise":"IT0001"}' as alice flctl connect /work/profile.ovpn /work/creds.txt >/dev/null
check "reconnects for the fingerprint check" wait_state connected 60
sleep 5
check "usage: registered twice with the same 64-digit fingerprint" test "$(jq -rs '[.[].fingerprint] | (length==2 and .[0]==.[1] and (.[0]|length)==64)' /tmp/reports.jsonl.reg)" = true
tgt='{"telemetry":{"server":"http://127.0.0.1:18080","enterprise":"IT0001","username":"x"},"node":"flctl"}'
check "usage.conflicts answers" test "$(as alice flctl call usage.conflicts "$tgt" | jq '.devices|length')" = 0

# A soft restart (SIGUSR1, like ping-restart) with nobody else: held for the
# check, then reconnected in the same process.
pid=$(pgrep -x openvpn)
pkill -USR1 -x openvpn
sleep 2
check "soft restart: reconnects" wait_state connected 60
check "soft restart: same OpenVPN process" test "$(pgrep -x openvpn)" = "$pid"

# Another device of the account takes the node over: no reconnect, a reason.
touch /tmp/reports.jsonl.takeover
pkill -USR1 -x openvpn
out=$(as alice flctl wait failed 40 | mask)
check "take-over (soft restart): stops with in_use_elsewhere" test "$(jq -r '.error.code + " " + .error.details.device' <<<"$out")" = "in_use_elsewhere OTHER-PC"
check "take-over (soft restart): OpenVPN stopped" bash -c "! pgrep -x openvpn"
FLCTL_TELEMETRY='{"server":"http://127.0.0.1:18080","enterprise":"IT0001"}' as alice flctl connect /work/profile.ovpn /work/creds.txt >/dev/null
check "connects again (the check is not before connecting here)" wait_state connected 60
pkill -9 -x openvpn
out=$(as alice flctl wait failed 40 | mask)
check "take-over (OpenVPN exit): stops with in_use_elsewhere" test "$(jq -r '.error.code' <<<"$out")" = "in_use_elsewhere"
check "take-over (OpenVPN exit): no OpenVPN restarted" bash -c "! pgrep -x openvpn"
rm -f /tmp/reports.jsonl.takeover

echo "passed $pass, failed $fail"
if [ "$fail" != 0 ]; then
  echo "--- service log (tail, addresses and certificate names masked)"
  tail -40 /tmp/service.log | mask | sed -E 's/CN=[^ ,]+/CN=***/g'
fi
[ "$fail" = 0 ]
