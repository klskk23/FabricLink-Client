#!/bin/bash
# Runs inside the test container. /secrets holds profile.ovpn and creds.txt
# (username, password); neither is ever printed. Addresses in output are masked.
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
# Keep the container's own default route; route one test address through the tunnel.
printf 'pull-filter ignore "redirect-gateway"\npull-filter ignore "block-outside-dns"\nroute 1.1.1.1 255.255.255.255\n' >> /work/profile.ovpn
cp /secrets/creds.txt /work/creds.txt
{ head -1 /secrets/creds.txt; echo "definitely-wrong-password"; } > /work/wrong.txt
cp /work/profile.ovpn /work/denied.ovpn && echo "up /bin/sh" >> /work/denied.ovpn
chmod 644 /work/*

FABRICLINK_OPENVPN=/usr/sbin/openvpn fabriclink-service serve >/tmp/service.log 2>&1 &
for i in $(seq 1 50); do [ -S /var/run/fabriclink-service.sock ] && break; sleep 0.1; done

r=$(code 65534 status)
check "nobody is rejected" test "$r" = "3 forbidden"
check "denied directive is refused" test "$(code alice connect /work/denied.ovpn /work/creds.txt)" = "3 profile_rejected"

as alice flctl connect /work/profile.ovpn /work/creds.txt >/dev/null
check "alice connects" wait_state connected 60
st=$(as alice flctl status)
check "status reports tunnel" test "$(jq -r '.is_owner and (.tunnel_ip|length>0) and .interface=="tun0" and .driver=="tun"' <<<"$st")" = true
check "route 1.1.1.1 via tun0" bash -c "ip route get 1.1.1.1 | grep -q 'dev tun0'"
check "ping through tunnel" bash -c "ping -c 3 -W 3 -q 1.1.1.1 >/dev/null"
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
check "ping after reconnect" bash -c "ping -c 3 -W 3 -q 1.1.1.1 >/dev/null"

as alice flctl disconnect >/dev/null
check "disconnects" wait_state idle 30
check "route removed" bash -c "! ip route get 1.1.1.1 | grep -q 'dev tun0'"
check "no OpenVPN left" bash -c "! pgrep -x openvpn"
check "run dir empty" bash -c "[ -z \"\$(ls -A /run/fabriclink)\" ]"

as alice flctl connect /work/profile.ovpn /work/wrong.txt >/dev/null
out=$(as alice flctl wait failed 60 | mask)
check "wrong password fails" test "$(jq -r .error.code <<<"$out")" = auth_failed
sleep 5
check "no retry after auth failure" test "$(grep -c 'reconnecting in' /tmp/service.log)" = 1

echo "passed $pass, failed $fail"
if [ "$fail" != 0 ]; then
  echo "--- service log (tail, addresses and certificate names masked)"
  tail -40 /tmp/service.log | mask | sed -E 's/CN=[^ ,]+/CN=***/g'
fi
[ "$fail" = 0 ]
