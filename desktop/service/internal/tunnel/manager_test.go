//go:build linux || darwin

package tunnel

import (
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"fabriclink/desktop/service/internal/ipc"
	"fabriclink/desktop/service/internal/logbuf"
)

const testProfile = "client\ndev tun\nproto udp\nremote 203.0.113.1 1194\nauth-user-pass\nscript-security 3\nverb 3\n"

var alice = Owner{ID: "1001", Name: "alice"}

func newTestManager(t *testing.T, scenario string) (*Manager, string) {
	t.Helper()
	return newTestManagerWith(t, scenario, nil)
}

func newTestManagerWith(t *testing.T, scenario string, adjust func(cfg *Config, dir string)) (*Manager, string) {
	t.Helper()
	dir := t.TempDir()
	t.Setenv("FAKE_DIR", dir)
	t.Setenv("FAKE_SCENARIO", scenario)
	// Short paths: Unix socket names are limited to ~104 bytes.
	run, err := os.MkdirTemp("", "flrun")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.RemoveAll(run) })
	cfg := Config{
		OpenVPN:     os.Args[0],
		RunDir:      run,
		Log:         logbuf.New(500, nil),
		Backoff:     func(int) time.Duration { return 50 * time.Millisecond },
		StopTimeout: 500 * time.Millisecond,
	}
	if adjust != nil {
		adjust(&cfg, dir)
	}
	m := NewManager(cfg)
	t.Cleanup(func() { m.Shutdown(5 * time.Second) })
	return m, dir
}

func connect(t *testing.T, m *Manager, pass string) {
	t.Helper()
	if _, err := m.Connect(alice, ConnectRequest{Profile: testProfile, Username: fakeUser, Password: pass, Node: Node{ID: "n1", Name: "Node 1"}}); err != nil {
		t.Fatalf("connect: %v", err)
	}
}

// waitState waits until the manager reports state (and cond, if given).
func waitState(t *testing.T, m *Manager, state string, cond func(Status) bool) Status {
	t.Helper()
	deadline := time.Now().Add(10 * time.Second)
	for time.Now().Before(deadline) {
		st := m.Status()
		if st.State == state && (cond == nil || cond(st)) {
			return st
		}
		time.Sleep(20 * time.Millisecond)
	}
	st := m.Status()
	var lines []string
	for _, e := range m.Log().Tail(30) {
		lines = append(lines, e.Line)
	}
	t.Fatalf("state %q not reached; status %+v\nlog:\n%s", state, st, strings.Join(lines, "\n"))
	return st
}

func launches(t *testing.T, dir string) [][]string {
	t.Helper()
	var out [][]string
	for n := 1; ; n++ {
		b, err := os.ReadFile(filepath.Join(dir, fmt.Sprintf("args-%d.json", n)))
		if err != nil {
			return out
		}
		var a []string
		_ = json.Unmarshal(b, &a)
		out = append(out, a)
	}
}

// IPv6 is routed into the tunnel and blocked there when the host has IPv6,
// without the IPv4 redirect-gateway flags (the server's push decides IPv4).
func TestIPv6Blocked(t *testing.T) {
	for _, enabled := range []bool{true, false} {
		t.Run(fmt.Sprint(enabled), func(t *testing.T) {
			saved := ipv6Enabled
			ipv6Enabled = func() bool { return enabled }
			defer func() { ipv6Enabled = saved }()
			m, dir := newTestManager(t, "ok")
			connect(t, m, fakePass)
			waitState(t, m, Connected, nil)
			args := launches(t, dir)[0]
			got := strings.Join(args, " ")
			want := "--ifconfig-ipv6 fd3c:1e5a:9b47::2/64 fd3c:1e5a:9b47::1 --route-ipv6 ::/3 --route-ipv6 2000::/4 --route-ipv6 3000::/4 --route-ipv6 fc00::/7 --block-ipv6"
			if strings.Contains(got, want) != enabled || slices.Contains(args, "--redirect-gateway") {
				t.Fatalf("args: %v", args)
			}
			if _, err := m.Disconnect(alice, false); err != nil {
				t.Fatal(err)
			}
			waitState(t, m, Idle, nil)
		})
	}
}

// When OpenVPN cannot put the IPv6 placeholder address on the tunnel interface
// (IPv6 turned off on that interface alone), the service connects again
// without blocking IPv6, and later sessions start that way.
func TestIPv6AddressFailureRetriesWithoutIPv6(t *testing.T) {
	saved := ipv6Enabled
	ipv6Enabled = func() bool { return true }
	defer func() { ipv6Enabled = saved }()
	for _, platform := range []string{"windows", "linux", "macos"} {
		t.Run(platform, func(t *testing.T) {
			m, dir := newTestManager(t, "ipv6-off-"+platform)
			connect(t, m, fakePass)
			waitState(t, m, Connected, nil)
			l := launches(t, dir)
			if len(l) != 2 || !slices.Contains(l[0], "--ifconfig-ipv6") || slices.Contains(l[1], "--ifconfig-ipv6") {
				t.Fatalf("launches: %v", l)
			}
			if _, err := m.Disconnect(alice, false); err != nil {
				t.Fatal(err)
			}
			waitState(t, m, Idle, nil)
			connect(t, m, fakePass)
			waitState(t, m, Connected, nil)
			if l := launches(t, dir); len(l) != 3 || slices.Contains(l[2], "--ifconfig-ipv6") {
				t.Fatalf("launches: %v", l)
			}
		})
	}
}

// A failed IPv4 netsh command after an IPv6 one is an ordinary failure: the
// IPv6 options stay.
func TestNetshIPv4FailureKeepsIPv6Blocked(t *testing.T) {
	saved := ipv6Enabled
	ipv6Enabled = func() bool { return true }
	defer func() { ipv6Enabled = saved }()
	m, dir := newTestManager(t, "netsh-ipv4")
	connect(t, m, fakePass)
	waitState(t, m, Connected, nil)
	l := launches(t, dir)
	if len(l) != 2 || !slices.Contains(l[1], "--ifconfig-ipv6") {
		t.Fatalf("launches: %v", l)
	}
}

func TestConnectDisconnect(t *testing.T) {
	m, dir := newTestManager(t, "ok")
	connect(t, m, fakePass)
	st := waitState(t, m, Connected, func(s Status) bool { return s.RxRate > 0 })
	if st.TunnelIP != "10.8.0.6" || st.Interface != "tun9" || st.Driver != "tun" || st.ConnectedAt == nil || st.Node.ID != "n1" || st.Owner.ID != alice.ID {
		t.Fatalf("status: %+v", st)
	}
	if st.RxRate < 100000 || st.RxBytes == 0 {
		t.Fatalf("rates: %+v", st)
	}
	args := launches(t, dir)[0]
	// The service's options come after --config so they override the profile.
	cfg := slices.Index(args, "--config")
	ss := slices.Index(args, "--script-security")
	if cfg != 0 || ss < cfg || args[ss+1] != "1" {
		t.Fatalf("args: %v", args)
	}
	aup := slices.Index(args, "--auth-user-pass")
	if aup < 0 || (aup+1 < len(args) && !strings.HasPrefix(args[aup+1], "--")) {
		t.Fatalf("credentials must not be passed as a file: %v", args)
	}
	if slices.Contains(args, "--disable-dco") {
		t.Fatalf("DCO disabled without reason: %v", args)
	}
	if _, err := m.Disconnect(alice, false); err != nil {
		t.Fatal(err)
	}
	waitState(t, m, Idle, nil)
	if ents, _ := os.ReadDir(m.cfg.RunDir); len(ents) != 0 {
		t.Fatalf("run dir not cleaned: %v", ents)
	}
	if _, err := m.Disconnect(alice, false); ipc.AsError(err).Code != "not_connected" {
		t.Fatalf("second disconnect: %v", err)
	}
}

func TestAuthFailedStops(t *testing.T) {
	m, dir := newTestManager(t, "ok")
	connect(t, m, "wrong")
	st := waitState(t, m, Failed, nil)
	if st.Error == nil || st.Error.Code != "auth_failed" {
		t.Fatalf("error: %+v", st.Error)
	}
	time.Sleep(200 * time.Millisecond)
	if n := len(launches(t, dir)); n != 1 {
		t.Fatalf("auth failure retried: %d launches", n)
	}
}

func TestCompressionFallsBackToTAP(t *testing.T) {
	m, dir := newTestManager(t, "compress")
	connect(t, m, fakePass)
	waitState(t, m, Connected, nil)
	l := launches(t, dir)
	if len(l) != 2 || slices.Contains(l[0], "--disable-dco") || !slices.Contains(l[1], "--disable-dco") {
		t.Fatalf("launches: %v", l)
	}
	// Remembered for the same profile: the next connect skips DCO at once.
	m.Disconnect(alice, false)
	waitState(t, m, Idle, nil)
	connect(t, m, fakePass)
	waitState(t, m, Connected, nil)
	if l := launches(t, dir); len(l) != 3 || !slices.Contains(l[2], "--disable-dco") {
		t.Fatalf("launches after reconnect: %v", l)
	}
}

func TestMissingTAPAdapterIsCreatedOnce(t *testing.T) {
	var created atomic.Int32
	m, dir := newTestManagerWith(t, "compress-notap", func(cfg *Config, dir string) {
		cfg.CreateTAP = func() error {
			created.Add(1)
			return os.WriteFile(filepath.Join(dir, "tap"), nil, 0o600)
		}
	})
	connect(t, m, fakePass)
	waitState(t, m, Connected, nil)
	// DCO refused, no TAP adapter, then connected on the created one.
	if l := launches(t, dir); len(l) != 3 || created.Load() != 1 {
		t.Fatalf("%d launches, %d adapters created", len(l), created.Load())
	}
}

func TestNoTAPAdapterEndsTheSession(t *testing.T) {
	for name, create := range map[string]func() error{
		"create fails":        func() error { return errors.New("tapctl: exit status 1: no driver") },
		"created, still none": func() error { return nil },
	} {
		t.Run(name, func(t *testing.T) {
			m, dir := newTestManagerWith(t, "compress-notap", func(cfg *Config, _ string) { cfg.CreateTAP = create })
			connect(t, m, fakePass)
			st := waitState(t, m, Failed, nil)
			if st.Error == nil || st.Error.Code != "tap_unavailable" {
				t.Fatalf("error: %+v", st.Error)
			}
			time.Sleep(200 * time.Millisecond)
			want := 2 // DCO, then TAP
			if name == "created, still none" {
				want = 3
			}
			if n := len(launches(t, dir)); n != want {
				t.Fatalf("%d launches, want %d", n, want)
			}
		})
	}
}

func TestCrashReconnects(t *testing.T) {
	m, dir := newTestManager(t, "crash-once")
	notify, stop := m.Notify()
	defer stop()
	connect(t, m, fakePass)
	sawReconnecting := false
	deadline := time.After(10 * time.Second)
	for !sawReconnecting {
		select {
		case <-notify:
			if st := m.Status(); st.State == Reconnecting && st.Attempt == 1 && st.Error != nil && st.Error.Code == "connection_lost" {
				sawReconnecting = true
			}
		case <-deadline:
			t.Fatal("never reported reconnecting")
		}
	}
	st := waitState(t, m, Connected, nil)
	if st.Attempt != 0 || st.Error != nil {
		t.Fatalf("after reconnect: %+v", st)
	}
	if n := len(launches(t, dir)); n != 2 {
		t.Fatalf("launches: %d", n)
	}
}

func TestOptionsErrorFails(t *testing.T) {
	m, dir := newTestManager(t, "options")
	connect(t, m, fakePass)
	st := waitState(t, m, Failed, nil)
	if st.Error.Code != "openvpn_options" || !strings.Contains(st.Error.Message, "bogus") {
		t.Fatalf("error: %+v", st.Error)
	}
	time.Sleep(200 * time.Millisecond)
	if n := len(launches(t, dir)); n != 1 {
		t.Fatalf("retried: %d", n)
	}
}

func TestStopEscalatesWhenOpenVPNHangs(t *testing.T) {
	m, _ := newTestManager(t, "hang")
	connect(t, m, fakePass)
	waitState(t, m, Connected, nil)
	start := time.Now()
	m.Disconnect(alice, false)
	waitState(t, m, Idle, nil)
	if d := time.Since(start); d > 8*time.Second {
		t.Fatalf("stop took %s", d)
	}
}

func TestMissingOpenVPN(t *testing.T) {
	m, _ := newTestManager(t, "ok")
	m.cfg.OpenVPN = "/nonexistent/openvpn"
	connect(t, m, fakePass)
	if st := waitState(t, m, Failed, nil); st.Error.Code != "openvpn_missing" {
		t.Fatalf("error: %+v", st.Error)
	}
}

func TestRejectsBadRequests(t *testing.T) {
	m, dir := newTestManager(t, "ok")
	_, err := m.Connect(alice, ConnectRequest{Profile: testProfile + "up /tmp/x.sh\n", Username: "a", Password: "b"})
	e := ipc.AsError(err)
	if e.Code != "profile_rejected" || !strings.Contains(e.Message, "up") {
		t.Fatalf("denylist: %v", err)
	}
	_, err = m.Connect(alice, ConnectRequest{Profile: testProfile, Username: "a", Password: "b\nhold release"})
	if ipc.AsError(err).Code != "invalid_request" {
		t.Fatalf("injection: %v", err)
	}
	if len(launches(t, dir)) != 0 || m.Status().State != Idle {
		t.Fatal("a rejected request started OpenVPN")
	}
}

func TestOwnership(t *testing.T) {
	m, dir := newTestManager(t, "ok")
	bob := Owner{ID: "1002", Name: "bob"}
	connect(t, m, fakePass)
	waitState(t, m, Connected, nil)
	_, err := m.Connect(bob, ConnectRequest{Profile: testProfile, Username: fakeUser, Password: fakePass})
	if e := ipc.AsError(err); e.Code != "busy" {
		t.Fatalf("bob connect: %v", err)
	}
	if _, err := m.Disconnect(bob, false); ipc.AsError(err).Code != "forbidden" {
		t.Fatalf("bob disconnect: %v", err)
	}
	// The owner switches nodes: the old process stops, a new one starts.
	if _, err := m.Connect(alice, ConnectRequest{Profile: testProfile, Username: fakeUser, Password: fakePass, Node: Node{ID: "n2", Name: "Node 2"}}); err != nil {
		t.Fatal(err)
	}
	st := waitState(t, m, Connected, func(s Status) bool { return s.Node.ID == "n2" })
	if st.Owner.ID != alice.ID || len(launches(t, dir)) != 2 {
		t.Fatalf("switch: %+v", st)
	}
	// An administrator may stop someone else's tunnel.
	if _, err := m.Disconnect(bob, true); err != nil {
		t.Fatal(err)
	}
	waitState(t, m, Idle, nil)
}

func TestParseMgmt(t *testing.T) {
	ev, ok := parseMgmt("ENTER PASSWORD:SUCCESS: password is correct")
	if ok {
		t.Fatalf("not a notification: %+v", ev)
	}
	ev, _ = parseMgmt(">STATE:1700000000,CONNECTED,SUCCESS,10.8.0.6,198.51.100.7,1194,,\r")
	if ev.Kind != "state" || ev.State != "CONNECTED" || ev.TunIP != "10.8.0.6" || ev.Remote != "198.51.100.7" {
		t.Fatalf("state: %+v", ev)
	}
	ev, _ = parseMgmt(">BYTECOUNT:123,456")
	if ev.Kind != "bytecount" || ev.Rx != 123 || ev.Tx != 456 {
		t.Fatalf("bytecount: %+v", ev)
	}
	ev, _ = parseMgmt(">PASSWORD:Need 'Private Key' password")
	if ev.Kind != "password-other" {
		t.Fatalf("password: %+v", ev)
	}
	if q := quote(`a"b\c`); q != `"a\"b\\c"` {
		t.Fatalf("quote: %s", q)
	}
}

func TestParseDevice(t *testing.T) {
	cases := map[string][2]string{
		"TUN/TAP device tun0 opened": {"tun0", "tun"},
		"Opened utun device utun5":   {"utun5", "tun"},
		`TAP-WIN32 device [OpenVPN TAP-Windows6] opened: \\.\Global\{AB}.tap`: {"OpenVPN TAP-Windows6", "tap"},
		"ovpn-dco device [OpenVPN Data Channel Offload] opened":               {"OpenVPN Data Channel Offload", "dco"},
		"DCO device tun0 opened":                            {"tun0", "dco"},
		"utun device [utun4] opened":                        {"utun4", "tun"},
		"tap-windows6 device [OpenVPN TAP-Windows6] opened": {"OpenVPN TAP-Windows6", "tap"},
		"Initialization Sequence Completed":                 {"", ""},
	}
	for line, want := range cases {
		if i, d := parseDevice(line); i != want[0] || d != want[1] {
			t.Errorf("%q: got %q %q", line, i, d)
		}
	}
}

func TestParsePushReply(t *testing.T) {
	line := "PUSH: Received control message: 'PUSH_REPLY,redirect-gateway def1 bypass-dhcp,dhcp-option DNS 8.8.8.8,dhcp-option DNS 8.8.4.4,route 10.10.0.0 255.255.0.0,route 192.0.2.9,topology net30,ifconfig 198.18.0.6 198.18.0.5,peer-id 0,cipher AES-256-GCM'"
	info, ok := parsePushReply(line)
	if !ok || !info.RedirectGW || info.RouteGateway != "198.18.0.5" ||
		!slices.Equal(info.DNSServers, []string{"8.8.8.8", "8.8.4.4"}) ||
		!slices.Equal(info.Routes, []string{"10.10.0.0/16", "192.0.2.9/32"}) {
		t.Fatalf("info: %+v", info)
	}
	if _, ok := parsePushReply("TUN/TAP device tun0 opened"); ok {
		t.Fatal("not a push reply")
	}
}

func TestTunnelInfo(t *testing.T) {
	m, _ := newTestManager(t, "ok")
	if m.Tunnel() != nil {
		t.Fatal("info while idle")
	}
	connect(t, m, fakePass)
	// The interface comes from OpenVPN's output, CONNECTED from the management
	// socket: either may arrive first.
	waitState(t, m, Connected, func(st Status) bool { return st.Interface != "" })
	i := m.Tunnel()
	if i == nil || i.Interface != "tun9" || i.TunnelIP != "10.8.0.6" || i.Remote != "203.0.113.1" || i.NodeID != "n1" ||
		!slices.Equal(i.DNSServers, []string{"10.8.0.1"}) {
		t.Fatalf("info: %+v", i)
	}
}

// fakeHooks records the launch hook calls.
type fakeHooks struct {
	mu         sync.Mutex
	calls      []string
	startedErr error
	exited     chan struct{}
}

func (h *fakeHooks) record(s string) {
	h.mu.Lock()
	h.calls = append(h.calls, s)
	h.mu.Unlock()
}

func (h *fakeHooks) Prepare(openvpn string) (string, []string, error) {
	h.record("prepare " + openvpn)
	return "t1", []string{"--script-security", "2", "--route-up", "hook up t1"}, nil
}

func (h *fakeHooks) Started(id string, pid int) error {
	h.record(fmt.Sprintf("started %s %t", id, pid > 0))
	return h.startedErr
}

func (h *fakeHooks) Exited(id string) error {
	h.record("exited " + id)
	h.exited <- struct{}{}
	return nil
}

func (h *fakeHooks) get() []string {
	h.mu.Lock()
	defer h.mu.Unlock()
	return slices.Clone(h.calls)
}

func TestLaunchHooks(t *testing.T) {
	m, dir := newTestManager(t, "ok")
	h := &fakeHooks{exited: make(chan struct{}, 4)}
	m.cfg.Hooks = h
	connect(t, m, fakePass)
	waitState(t, m, Connected, nil)
	args := launches(t, dir)[0]
	// The hooks' options come last so that their --script-security wins.
	if n := len(args); n < 4 || !slices.Equal(args[n-4:], []string{"--script-security", "2", "--route-up", "hook up t1"}) ||
		args[slices.Index(args, "--script-security")+1] != "1" {
		t.Fatalf("args: %v", args)
	}
	if got := h.get(); !slices.Equal(got, []string{"prepare " + os.Args[0], "started t1 true"}) {
		t.Fatalf("calls: %v", got)
	}
	m.Disconnect(alice, false)
	select {
	case <-h.exited:
	case <-time.After(10 * time.Second):
		t.Fatal("exit not reported")
	}
	waitState(t, m, Idle, nil)
	if got := h.get(); len(got) != 3 || got[2] != "exited t1" {
		t.Fatalf("calls: %v", got)
	}
}

func TestLaunchHooksStartFailureStopsOpenVPN(t *testing.T) {
	m, _ := newTestManager(t, "hang")
	h := &fakeHooks{exited: make(chan struct{}, 4), startedErr: fmt.Errorf("journal unavailable")}
	m.cfg.Hooks = h
	connect(t, m, fakePass)
	select {
	case <-h.exited:
	case <-time.After(10 * time.Second):
		t.Fatal("exit not reported")
	}
	// The process was started, then killed (the "hang" fake ignores SIGTERM)
	// and waited for before the launch was reported as exited.
	if got := h.get(); !slices.Equal(got[1:], []string{"started t1 true", "exited t1"}) {
		t.Fatalf("calls: %v", got)
	}
	st := waitState(t, m, Reconnecting, func(s Status) bool { return s.Error != nil })
	if !strings.Contains(st.Error.Message, "journal unavailable") {
		t.Fatalf("status: %+v", st)
	}
	m.Disconnect(alice, false)
	waitState(t, m, Idle, nil)
}

func TestBeforeReconnectCanEndTheSession(t *testing.T) {
	m, dir := newTestManager(t, "crash-once")
	var calls int
	var mu sync.Mutex
	m.cfg.BeforeReconnect = func(o Owner, n Node, lost time.Time) *ipc.Error {
		mu.Lock()
		calls++
		mu.Unlock()
		if o.ID != alice.ID || n.ID != "n1" || lost.IsZero() {
			t.Errorf("hook got %+v %+v %v", o, n, lost)
		}
		return &ipc.Error{Code: "in_use_elsewhere", Message: "taken over", Details: map[string]string{"device": "Pixel 8"}}
	}
	connect(t, m, fakePass)
	st := waitState(t, m, Failed, nil)
	if st.Error == nil || st.Error.Code != "in_use_elsewhere" {
		t.Fatalf("status: %+v", st)
	}
	if n := len(launches(t, dir)); n != 1 {
		t.Fatalf("reconnected anyway: %d launches", n)
	}
	mu.Lock()
	defer mu.Unlock()
	if calls != 1 {
		t.Fatalf("hook calls: %d", calls)
	}
}

func TestBeforeReconnectNilReconnects(t *testing.T) {
	m, dir := newTestManager(t, "crash-once")
	m.cfg.BeforeReconnect = func(Owner, Node, time.Time) *ipc.Error { return nil }
	connect(t, m, fakePass)
	waitState(t, m, Connected, func(st Status) bool { return len(launches(t, dir)) == 2 })
}

func TestSoftRestartHoldsForTheTakeOverCheck(t *testing.T) {
	for _, taken := range []bool{true, false} {
		t.Run(fmt.Sprint("taken=", taken), func(t *testing.T) {
			m, dir := newTestManager(t, "restart-once")
			calls := make(chan struct{}, 4)
			m.cfg.BeforeReconnect = func(Owner, Node, time.Time) *ipc.Error {
				calls <- struct{}{}
				if taken {
					return &ipc.Error{Code: "in_use_elsewhere", Message: "taken over"}
				}
				return nil
			}
			connect(t, m, fakePass)
			if taken {
				st := waitState(t, m, Failed, nil)
				if st.Error == nil || st.Error.Code != "in_use_elsewhere" {
					t.Fatalf("status: %+v", st)
				}
			} else {
				waitState(t, m, Connected, func(Status) bool { return len(calls) == 1 })
				time.Sleep(300 * time.Millisecond)
				if st := m.Status(); st.State != Connected {
					t.Fatalf("after the restart: %+v", st)
				}
			}
			if n := len(launches(t, dir)); n != 1 {
				t.Fatalf("launches: %d", n)
			}
			if len(calls) != 1 {
				t.Fatalf("checks: %d", len(calls))
			}
		})
	}
}

// Each loss of a connected tunnel is checked once; OpenVPN's retries that did
// not get connected again are not (they would delay every attempt).
func TestTakeOverCheckOncePerLoss(t *testing.T) {
	m, dir := newTestManager(t, "restart-retry")
	var mu sync.Mutex
	calls := 0
	m.cfg.BeforeReconnect = func(Owner, Node, time.Time) *ipc.Error {
		mu.Lock()
		calls++
		mu.Unlock()
		return nil
	}
	count := func() int { mu.Lock(); defer mu.Unlock(); return calls }
	connect(t, m, fakePass)
	waitState(t, m, Connected, func(Status) bool { return count() == 2 })
	time.Sleep(500 * time.Millisecond)
	if st := m.Status(); st.State != Connected || count() != 2 {
		t.Fatalf("state %s after %d checks", st.State, count())
	}
	if n := len(launches(t, dir)); n != 1 {
		t.Fatalf("launches: %d", n)
	}
}

func TestSoftRestartWithoutHookReleasesAtOnce(t *testing.T) {
	m, _ := newTestManager(t, "restart-once")
	notify, stop := m.Notify()
	defer stop()
	connect(t, m, fakePass)
	waitState(t, m, Connected, nil)
	sawReconnecting := false
	deadline := time.After(5 * time.Second)
	for !sawReconnecting {
		select {
		case <-notify:
			sawReconnecting = m.Status().State == Reconnecting
		case <-deadline:
			t.Fatal("no soft restart")
		}
	}
	waitState(t, m, Connected, nil)
}
