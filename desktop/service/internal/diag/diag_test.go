package diag

import (
	"bytes"
	"context"
	"fmt"
	"io"
	"net"
	"reflect"
	"strings"
	"sync"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

// fakeResolver maps host names to addresses; anything else is NXDOMAIN.
type fakeResolver map[string][]string

func (f fakeResolver) LookupIPAddr(_ context.Context, host string) ([]net.IPAddr, error) {
	if host == "slow.example" {
		return nil, &net.DNSError{Err: "timeout", Name: host, IsTimeout: true}
	}
	values, ok := f[host]
	if !ok {
		return nil, &net.DNSError{Err: "no such host", Name: host, IsNotFound: true}
	}
	addrs := []net.IPAddr{}
	for _, value := range values {
		addrs = append(addrs, net.IPAddr{IP: net.ParseIP(value)})
	}
	return addrs, nil
}

// fakeProber answers from a script: reply(dst, seq, ttl).
type fakeProber struct {
	dst    net.IP
	reply  func(dst net.IP, seq, ttl int) probeResult
	lock   sync.Mutex
	probes []int // ttl of each probe
	closed bool
}

func (f *fakeProber) Probe(ctx context.Context, seq, ttl int, timeout time.Duration) probeResult {
	f.lock.Lock()
	f.probes = append(f.probes, ttl)
	f.lock.Unlock()
	if f.reply == nil {
		select {
		case <-ctx.Done():
		case <-time.After(timeout):
		}
		return probeResult{Status: StatusTimeout}
	}
	return f.reply(f.dst, seq, ttl)
}

func (f *fakeProber) isClosed() bool {
	f.lock.Lock()
	defer f.lock.Unlock()
	return f.closed
}

func (f *fakeProber) Close() error {
	f.lock.Lock()
	f.closed = true
	f.lock.Unlock()
	return nil
}

// recorder collects the events of one owner's runs.
type recorder struct {
	ch     <-chan Event
	events []string
	data   []any
}

// next returns the next RunDone, keeping every event before it.
func (r *recorder) next(t *testing.T) RunDone {
	t.Helper()
	timeout := time.After(5 * time.Second)
	for {
		select {
		case ev := <-r.ch:
			r.events = append(r.events, ev.Type)
			r.data = append(r.data, ev.Data)
			if done, ok := ev.Data.(RunDone); ok {
				return done
			}
		case <-timeout:
			t.Fatal("run did not finish")
			return RunDone{}
		}
	}
}

const owner = "1000"

// testTunnel is a VPN (utun5, 198.51.100.6) that routes 198.51.100.0/24 and
// 203.0.113.77, with its server at 203.0.113.10 outside the tunnel.
var testTunnel = Tunnel{
	NodeID: "n1", Interface: "utun5", TunnelIP: "198.51.100.6", Remote: []string{"203.0.113.10"},
	RouteGateway: "198.51.100.1", DNSServers: []string{"198.51.100.53"},
	Routes: []string{"198.51.100.0/24", "203.0.113.77/32", "0.0.0.0/0", "2001:db8:2::/64"},
}

func inTunnel(ip net.IP) bool {
	_, routed, _ := net.ParseCIDR("198.51.100.0/24")
	return routed.Contains(ip) || ip.Equal(net.ParseIP("203.0.113.77"))
}

// environment installs fakes: a laptop on Wi-Fi (en0, 192.0.2.5) with
// testTunnel connected.
func environment(t *testing.T, reply func(dst net.IP, seq, ttl int) probeResult) (*recorder, *[]*fakeProber) {
	t.Helper()
	saved := struct {
		resolver   Resolver
		interfaces func() ([]Interface, error)
		route      func(net.IP, *binding) (net.IP, error)
		prober     func(proberConfig) (prober, error)
		lookup     func(context.Context, string) ([]string, error)
		exchange   func(context.Context, net.IP, string, dnsmessage.Type, *binding) (*dnsAnswer, error)
		system     func() ([]net.IP, error)
		registry   *registry
	}{systemResolver, interfaces, routeSource, newProber, lookupAddr, dnsExchange, systemDNSServers, runs}
	t.Cleanup(func() {
		systemResolver, interfaces, routeSource = saved.resolver, saved.interfaces, saved.route
		newProber, lookupAddr, dnsExchange = saved.prober, saved.lookup, saved.exchange
		systemDNSServers, runs = saved.system, saved.registry
		SetTunnelSource(nil)
	})

	runs = &registry{runs: map[string]*Run{}}
	systemResolver = fakeResolver{
		"hk1.example.com":    {"203.0.113.10", "2001:db8::10"},
		"files.corp.example": {"198.51.100.34"},
		"v6.example.com":     {"2001:db8::6"},
	}
	SetTunnelSource(func() []Tunnel { return []Tunnel{testTunnel} })
	interfaces = func() ([]Interface, error) {
		return []Interface{
			{Name: "lo0", Index: 1, Addrs: []net.IP{net.ParseIP("127.0.0.1")}},
			{Name: "en0", Index: 4, Addrs: []net.IP{net.ParseIP("192.0.2.5"), net.ParseIP("fe80::1"), net.ParseIP("2001:db8:1::5")}},
			{Name: "utun5", Index: 9, Addrs: []net.IP{net.ParseIP("198.51.100.6")}},
		}, nil
	}
	routeSource = func(dst net.IP, bind *binding) (net.IP, error) {
		if bind != nil {
			return bind.Source, nil
		}
		switch {
		case dst.Equal(net.ParseIP("192.0.2.99")):
			return nil, fmt.Errorf("network is unreachable")
		case dst.To4() == nil:
			return net.ParseIP("2001:db8:1::5"), nil
		case inTunnel(dst):
			return net.ParseIP("198.51.100.6"), nil
		}
		return net.ParseIP("192.0.2.5"), nil
	}
	probers := &[]*fakeProber{}
	var probersLock sync.Mutex
	newProber = func(cfg proberConfig) (prober, error) {
		p := &fakeProber{dst: cfg.Dst, reply: reply}
		probersLock.Lock()
		*probers = append(*probers, p)
		probersLock.Unlock()
		return p, nil
	}
	ch, cancel := Subscribe(owner)
	t.Cleanup(cancel)
	lookupAddr = func(_ context.Context, addr string) ([]string, error) {
		if addr == "198.51.100.1" {
			return []string{"gw.vpn.example."}, nil
		}
		return nil, fmt.Errorf("no PTR")
	}
	return &recorder{ch: ch}, probers
}

func TestNormalizeTarget(t *testing.T) {
	valid := map[string]string{
		" hk1.example.com ": "hk1.example.com", "198.51.100.20": "198.51.100.20", "[2001:db8::1]": "2001:db8::1",
		"fe80::1%en0": "fe80::1%en0", "host_name.local.": "host_name.local.", "a": "a",
	}
	for input, want := range valid {
		if got, err := normalizeTarget(input); err != nil || got != want {
			t.Errorf("%q -> %q, %v", input, got, err)
		}
	}
	for _, input := range []string{"", "  ", "-bad.example", "a..b", "has space", "x;rm -rf", strings.Repeat("a", 254),
		strings.Repeat("a", 64) + ".com", "http://example.com"} {
		if _, err := normalizeTarget(input); err == nil || AsError(err).Code != CodeInvalidTarget {
			t.Errorf("%q accepted: %v", input, err)
		}
	}
}

func TestResolveTarget(t *testing.T) {
	environment(t, nil)
	ctx := context.Background()
	cases := []struct{ target, family, want, code string }{
		{"hk1.example.com", FamilyAuto, "203.0.113.10", ""},
		{"hk1.example.com", FamilyIPv6, "2001:db8::10", ""},
		{"v6.example.com", FamilyAuto, "2001:db8::6", ""},
		{"v6.example.com", FamilyIPv4, "", CodeNoAddress},
		{"missing.example", FamilyAuto, "", CodeNotFound},
		{"slow.example", FamilyAuto, "", CodeDNSTimeout},
		{"198.51.100.20", FamilyIPv6, "", CodeNoAddress},
		{"2001:db8::1", FamilyAuto, "2001:db8::1", ""},
	}
	for _, c := range cases {
		ip, err := resolveTarget(ctx, c.target, c.family)
		if c.code != "" {
			if err == nil || AsError(err).Code != c.code {
				t.Errorf("%s/%s: err %v, want %s", c.target, c.family, err, c.code)
			}
			continue
		}
		if err != nil || ip.String() != c.want {
			t.Errorf("%s/%s: %v %v, want %s", c.target, c.family, ip, err, c.want)
		}
	}
	if _, err := validFamily("ipv5"); err == nil {
		t.Error("family ipv5 accepted")
	}
}

func TestDetectPath(t *testing.T) {
	environment(t, nil)
	path, bind := detectPath(net.ParseIP("198.51.100.34"), false)
	if path.Kind != PathTunnel || path.Interface != "utun5" || path.NodeID != "n1" || bind != nil {
		t.Fatalf("tunnel path = %+v", path)
	}
	path, _ = detectPath(net.ParseIP("223.5.5.5"), false)
	if path.Kind != PathLocal || path.Interface != "en0" || path.Source != "192.0.2.5" || path.Forced {
		t.Fatalf("local path = %+v", path)
	}
	// force_local binds to the interface that carries the VPN server.
	path, bind = detectPath(net.ParseIP("198.51.100.34"), true)
	if bind == nil || bind.Interface != "en0" || bind.Index != 4 || !bind.Source.Equal(net.ParseIP("192.0.2.5")) {
		t.Fatalf("binding = %+v", bind)
	}
	if path.Kind != PathLocal || !path.Forced || path.Interface != "en0" {
		t.Fatalf("forced path = %+v", path)
	}
	// IPv6 binds to a global address of the same interface, not link-local.
	_, bind = detectPath(net.ParseIP("2001:db8::10"), true)
	if bind == nil || !bind.Source.Equal(net.ParseIP("2001:db8:1::5")) {
		t.Fatalf("IPv6 binding = %+v", bind)
	}
	path, _ = detectPath(net.ParseIP("192.0.2.99"), false)
	if path.Kind != PathUnknown || path.Note == "" {
		t.Fatalf("unroutable path = %+v", path)
	}

	// Without a VPN there is nothing to bypass.
	SetTunnelSource(nil)
	path, bind = detectPath(net.ParseIP("223.5.5.5"), true)
	if bind != nil || path.Forced || !strings.Contains(path.Note, "no VPN") || path.Kind != PathLocal {
		t.Fatalf("force_local without VPN = %+v %+v", path, bind)
	}
}

func TestInnerEcho(t *testing.T) {
	v4 := make([]byte, 28)
	v4[0], v4[9] = 0x45, 1
	copy(v4[16:20], net.ParseIP("203.0.113.10").To4())
	v4[20] = 8
	v4[24], v4[25], v4[26], v4[27] = 0x12, 0x34, 0x00, 0x07
	dst, id, seq, ok := innerEcho(v4, false)
	if !ok || !dst.Equal(net.ParseIP("203.0.113.10")) || id != 0x1234 || seq != 7 {
		t.Fatalf("v4 inner = %v %x %d %v", dst, id, seq, ok)
	}
	v4[20] = 0 // an echo reply, not our request
	if _, _, _, ok := innerEcho(v4, false); ok {
		t.Fatal("non echo request accepted")
	}
	v6 := make([]byte, 48)
	v6[0], v6[6], v6[40] = 0x60, 58, 128
	copy(v6[24:40], net.ParseIP("2001:db8::10"))
	v6[44], v6[45], v6[47] = 0xab, 0xcd, 3
	dst, id, seq, ok = innerEcho(v6, true)
	if !ok || !dst.Equal(net.ParseIP("2001:db8::10")) || id != 0xabcd || seq != 3 {
		t.Fatalf("v6 inner = %v %x %d %v", dst, id, seq, ok)
	}
	if _, _, _, ok := innerEcho(v6[:30], true); ok {
		t.Fatal("short packet accepted")
	}
}

func TestPingRun(t *testing.T) {
	rec, probers := environment(t, func(dst net.IP, seq, ttl int) probeResult {
		if seq == 3 {
			return probeResult{Status: StatusTimeout}
		}
		return probeResult{Status: StatusReply, From: dst, RTT: time.Duration(seq) * 10 * time.Millisecond, TTL: 52}
	})
	run, err := StartPing(context.Background(), owner, PingRequest{Target: "hk1.example.com", IntervalMs: 200})
	if err != nil {
		t.Fatal(err)
	}
	if run.Address != "203.0.113.10" || run.Path.Kind != PathLocal || run.Status != RunRunning || run.Kind != KindPing {
		t.Fatalf("started run = %+v", run)
	}
	done := rec.next(t)
	if done.Status != RunCompleted || done.RunID != run.ID {
		t.Fatalf("done = %+v", done)
	}
	summary := done.Summary.(*PingSummary)
	if summary.Sent != 4 || summary.Received != 3 || summary.LossPercent != 25 || summary.MinMs != 10 ||
		summary.MaxMs != 40 || summary.AvgMs != 23.333 {
		t.Fatalf("summary = %+v", summary)
	}
	pings := 0
	for i, kind := range rec.events {
		if kind == EventPing {
			pings++
			if reply := rec.data[i].(PingReply); reply.RunID != run.ID || reply.Seq < 1 {
				t.Fatalf("reply = %+v", reply)
			}
		}
	}
	if pings != 4 || rec.events[len(rec.events)-1] != EventDone {
		t.Fatalf("events = %v", rec.events)
	}
	snapshot, err := GetRun(owner, run.ID)
	if err != nil || snapshot.Status != RunCompleted || len(snapshot.Replies) != 4 {
		t.Fatalf("snapshot = %+v %v", snapshot, err)
	}
	if p := (*probers)[0]; !p.isClosed() || p.probes[0] != DefaultTTL {
		t.Fatalf("prober = %+v", p)
	}
}

func TestRunsAreOwnedByTheirCaller(t *testing.T) {
	rec, _ := environment(t, func(dst net.IP, seq, ttl int) probeResult {
		return probeResult{Status: StatusReply, From: dst, RTT: time.Millisecond}
	})
	other, cancel := Subscribe("1001")
	defer cancel()
	run, err := StartPing(context.Background(), owner, PingRequest{Target: "203.0.113.10", Count: 1})
	if err != nil {
		t.Fatal(err)
	}
	if _, err := GetRun("1001", run.ID); AsError(err).Code != CodeRunNotFound {
		t.Fatalf("other caller's GetRun: %v", err)
	}
	if _, err := CancelRun("1001", run.ID); AsError(err).Code != CodeRunNotFound {
		t.Fatalf("other caller's CancelRun: %v", err)
	}
	if done := rec.next(t); done.Status != RunCompleted {
		t.Fatalf("done = %+v", done)
	}
	select {
	case ev := <-other:
		t.Fatalf("other caller received %+v", ev)
	default:
	}
}

func TestContinuousPingCancel(t *testing.T) {
	rec, _ := environment(t, func(dst net.IP, seq, ttl int) probeResult {
		return probeResult{Status: StatusReply, From: dst, RTT: time.Millisecond}
	})
	run, err := StartPing(context.Background(), owner, PingRequest{Target: "198.51.100.34", Continuous: true, IntervalMs: 200})
	if err != nil {
		t.Fatal(err)
	}
	if run.Path.Kind != PathTunnel {
		t.Fatalf("path = %+v", run.Path)
	}
	time.Sleep(500 * time.Millisecond)
	if _, err := CancelRun(owner, run.ID); err != nil {
		t.Fatal(err)
	}
	done := rec.next(t)
	if done.Status != RunCancelled || done.Summary.(*PingSummary).Sent < 2 {
		t.Fatalf("done = %+v %+v", done, done.Summary)
	}
	if _, err := CancelRun(owner, run.ID); err != nil {
		t.Fatalf("cancelling a finished run: %v", err)
	}
}

func TestPingValidation(t *testing.T) {
	environment(t, nil)
	size := 2000
	negative := -1
	for _, req := range []PingRequest{
		{Target: "hk1.example.com", Count: 101},
		{Target: "hk1.example.com", Count: -1},
		{Target: "hk1.example.com", IntervalMs: 100},
		{Target: "hk1.example.com", Size: &size},
		{Target: "hk1.example.com", Size: &negative},
		{Target: "hk1.example.com", TimeoutMs: 9000},
		{Target: "hk1.example.com", Family: "ipx"},
		{Target: "bad target"},
	} {
		if _, err := StartPing(context.Background(), owner, req); err == nil {
			t.Errorf("%+v accepted", req)
		}
	}
	if _, err := StartPing(context.Background(), owner, PingRequest{Target: "missing.example"}); AsError(err).Code != CodeNotFound {
		t.Errorf("missing host: %v", err)
	}
	newProber = func(proberConfig) (prober, error) { return nil, newError(CodePermission, "root needed") }
	if _, err := StartPing(context.Background(), owner, PingRequest{Target: "198.51.100.20"}); AsError(err).Code != CodePermission {
		t.Errorf("permission: %v", err)
	}
}

func TestRunLimits(t *testing.T) {
	rec, probers := environment(t, nil) // probes wait for their timeout
	ids := []string{}
	for i := 0; i < MaxRuns; i++ {
		run, err := StartPing(context.Background(), owner, PingRequest{Target: "198.51.100.20", Continuous: true})
		if err != nil {
			t.Fatal(err)
		}
		ids = append(ids, run.ID)
	}
	if _, err := StartTrace(context.Background(), owner, TraceRequest{Target: "198.51.100.20"}); AsError(err).Code != CodeTooManyRuns {
		t.Fatalf("fifth run: %v", err)
	}
	if !(*probers)[len(*probers)-1].isClosed() {
		t.Fatal("the rejected run's prober was not closed")
	}
	for _, id := range ids {
		CancelRun(owner, id)
	}
	for range ids {
		rec.next(t)
	}
	if _, err := GetRun(owner, "nope"); AsError(err).Code != CodeRunNotFound {
		t.Fatalf("unknown run: %v", err)
	}
	if _, err := StartPing(context.Background(), owner, PingRequest{Target: "198.51.100.20", Count: 1, TimeoutMs: 200}); err != nil {
		t.Fatalf("after cancelling: %v", err)
	}
	rec.next(t)
}

func TestTraceRun(t *testing.T) {
	// 198.51.100.1, then a silent router, then the target on hop 3.
	rec, probers := environment(t, func(dst net.IP, seq, ttl int) probeResult {
		switch ttl {
		case 1:
			return probeResult{Status: StatusTTLExceeded, From: net.ParseIP("198.51.100.1"), RTT: 1200 * time.Microsecond}
		case 2:
			return probeResult{Status: StatusTimeout}
		}
		return probeResult{Status: StatusReply, From: dst, RTT: 9 * time.Millisecond}
	})
	run, err := StartTrace(context.Background(), owner, TraceRequest{Target: "files.corp.example"})
	if err != nil {
		t.Fatal(err)
	}
	done := rec.next(t)
	summary := done.Summary.(*TraceSummary)
	if done.Status != RunCompleted || summary.Hops != 3 || !summary.Reached || summary.MaxHops != 30 {
		t.Fatalf("done = %+v %+v", done, summary)
	}
	snapshot, _ := GetRun(owner, run.ID)
	hops := snapshot.Hops
	if len(hops) != 3 || hops[0].Address != "198.51.100.1" || hops[0].Hostname != "gw.vpn.example" ||
		hops[0].Probes[0].RttMs != 1.2 || len(hops[0].Probes) != TraceProbes {
		t.Fatalf("hop 1 = %+v", hops[0])
	}
	if hops[1].Address != "" || hops[1].Probes[0].Status != StatusTimeout || hops[1].Reached {
		t.Fatalf("hop 2 = %+v", hops[1])
	}
	if !hops[2].Reached || hops[2].Address != "198.51.100.34" {
		t.Fatalf("hop 3 = %+v", hops[2])
	}
	ttls := map[int]int{}
	for _, ttl := range (*probers)[0].probes {
		ttls[ttl]++
	}
	if !reflect.DeepEqual(ttls, map[int]int{1: 3, 2: 3, 3: 3}) {
		t.Fatalf("probe TTLs = %v", ttls)
	}

	noNames := false
	if _, err := StartTrace(context.Background(), owner, TraceRequest{Target: "files.corp.example", MaxHops: 1, ResolveNames: &noNames}); err != nil {
		t.Fatal(err)
	}
	done = rec.next(t)
	if s := done.Summary.(*TraceSummary); s.Hops != 1 || s.Reached {
		t.Fatalf("one hop = %+v", s)
	}
	for _, req := range []TraceRequest{{Target: "x", MaxHops: 65}, {Target: "x", MaxHops: -1}} {
		if _, err := StartTrace(context.Background(), owner, req); AsError(err).Code != CodeInvalidRequest {
			t.Errorf("%+v: %v", req, err)
		}
	}
}

func TestLatency(t *testing.T) {
	environment(t, func(dst net.IP, seq, ttl int) probeResult {
		if dst.Equal(net.ParseIP("198.51.100.34")) {
			return probeResult{Status: StatusTimeout}
		}
		return probeResult{Status: StatusReply, From: dst, RTT: 32 * time.Millisecond}
	})
	response, err := MeasureLatency(context.Background(), LatencyRequest{
		Hosts: []string{"hk1.example.com", "files.corp.example", "missing.example", "bad host", "hk1.example.com"},
	})
	if err != nil {
		t.Fatal(err)
	}
	got := []string{}
	for _, result := range response.Results {
		got = append(got, fmt.Sprintf("%s=%s/%v/%s", result.Host, result.Status, result.RttMs, result.Path))
	}
	want := []string{"hk1.example.com=reply/32/local", "files.corp.example=timeout/0/tunnel",
		"missing.example=dns_not_found/0/", "bad host=invalid_target/0/", "hk1.example.com=reply/32/local"}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("latency = %v", got)
	}
	if _, err := MeasureLatency(context.Background(), LatencyRequest{}); err == nil {
		t.Fatal("empty host list accepted")
	}
	if _, err := MeasureLatency(context.Background(), LatencyRequest{Hosts: make([]string, LatencyMaxHosts+1)}); err == nil {
		t.Fatal("too many hosts accepted")
	}
}

func TestQuickTargets(t *testing.T) {
	environment(t, nil)
	got := []string{}
	for _, target := range QuickTargets().Targets {
		got = append(got, target.Kind+":"+target.Target+":"+target.Label)
	}
	want := []string{
		"vpn_server:203.0.113.10:", "tunnel_dns:198.51.100.53:", "route_gateway:198.51.100.1:",
		"route:198.51.100.1:198.51.100.0/24", "route:203.0.113.77:203.0.113.77/32", "route:2001:db8:2::1:2001:db8:2::/64",
	}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("targets = %v", got)
	}
	if firstHost("192.0.2.0/31") != "192.0.2.0" || firstHost("bogus") != "" {
		t.Fatal("firstHost edge cases")
	}
	SetTunnelSource(nil)
	if targets := QuickTargets().Targets; len(targets) != 0 {
		t.Fatalf("targets without VPN = %v", targets)
	}
}

func dnsReply(t *testing.T, id uint16, name string, qtype dnsmessage.Type, rcode dnsmessage.RCode, resources func(*dnsmessage.Builder, dnsmessage.Name)) []byte {
	t.Helper()
	qname := dnsmessage.MustNewName(name)
	builder := dnsmessage.NewBuilder(nil, dnsmessage.Header{ID: id, Response: true, RCode: rcode})
	builder.StartQuestions()
	builder.Question(dnsmessage.Question{Name: qname, Type: qtype, Class: dnsmessage.ClassINET})
	builder.StartAnswers()
	if resources != nil {
		resources(&builder, qname)
	}
	message, err := builder.Finish()
	if err != nil {
		t.Fatal(err)
	}
	return message
}

func TestParseReply(t *testing.T) {
	header := func(name dnsmessage.Name, typ dnsmessage.Type) dnsmessage.ResourceHeader {
		return dnsmessage.ResourceHeader{Name: name, Type: typ, Class: dnsmessage.ClassINET, TTL: 300}
	}
	reply := dnsReply(t, 7, "intranet.corp.example.", dnsmessage.TypeA, dnsmessage.RCodeSuccess, func(b *dnsmessage.Builder, name dnsmessage.Name) {
		b.CNAMEResource(header(name, dnsmessage.TypeCNAME), dnsmessage.CNAMEResource{CNAME: dnsmessage.MustNewName("web.corp.example.")})
		b.AResource(header(dnsmessage.MustNewName("web.corp.example."), dnsmessage.TypeA), dnsmessage.AResource{A: [4]byte{198, 51, 100, 34}})
		b.TXTResource(header(name, dnsmessage.TypeTXT), dnsmessage.TXTResource{TXT: []string{"v=1", strings.Repeat("x", 250), strings.Repeat("y", 250), strings.Repeat("z", 250)}})
	})
	answer, err := parseReply(reply, 7, "intranet.corp.example.", dnsmessage.TypeA)
	if err != nil {
		t.Fatal(err)
	}
	if answer.rcode != "NOERROR" || len(answer.answers) != 3 || answer.answers[0].Value != "web.corp.example." ||
		answer.answers[1].Value != "198.51.100.34" || answer.answers[1].TTL != 300 || answer.answers[1].Type != "A" ||
		!strings.HasSuffix(answer.answers[2].Value, "…") {
		t.Fatalf("answer = %+v", answer)
	}
	nx := dnsReply(t, 8, "nope.corp.example.", dnsmessage.TypeA, dnsmessage.RCodeNameError, nil)
	if answer, err := parseReply(nx, 8, "nope.corp.example.", dnsmessage.TypeA); err != nil || answer.rcode != "NXDOMAIN" {
		t.Fatalf("NXDOMAIN = %+v %v", answer, err)
	}
	if _, err := parseReply(nx, 9, "nope.corp.example.", dnsmessage.TypeA); err == nil {
		t.Fatal("mismatched id accepted")
	}
	if _, err := parseReply(nx, 8, "other.corp.example.", dnsmessage.TypeA); err == nil {
		t.Fatal("mismatched question accepted")
	}
	if _, err := parseReply([]byte{1, 2, 3}, 1, "x.", dnsmessage.TypeA); err == nil {
		t.Fatal("garbage accepted")
	}
	if id, query, err := buildQuery("intranet.corp.example.", dnsmessage.TypeMX); err != nil || len(query) < 12 || query[0] != byte(id>>8) {
		t.Fatalf("query: %v", err)
	}
}

func TestLookupDNS(t *testing.T) {
	environment(t, nil)
	systemDNSServers = func() ([]net.IP, error) {
		return []net.IP{net.ParseIP("192.0.2.1"), net.ParseIP("114.114.114.114"), net.ParseIP("8.8.8.8"), net.ParseIP("1.1.1.1")}, nil
	}
	asked := []string{}
	dnsExchange = func(_ context.Context, server net.IP, name string, qtype dnsmessage.Type, bind *binding) (*dnsAnswer, error) {
		asked = append(asked, fmt.Sprintf("%s %s %s %v", server, name, typeName(qtype), bind != nil))
		switch server.String() {
		case "192.0.2.1":
			return nil, newError(CodeDNSTimeout, "no answer")
		case "198.51.100.53":
			return &dnsAnswer{rcode: "NOERROR", answers: []DNSAnswer{{Name: name, Type: "A", TTL: 300, Value: "198.51.100.34"}}}, nil
		}
		return &dnsAnswer{rcode: "NXDOMAIN", answers: []DNSAnswer{}}, nil
	}

	response, err := LookupDNS(context.Background(), DNSRequest{Target: "intranet.corp.example", Compare: true})
	if err != nil {
		t.Fatal(err)
	}
	system, tunnel := response.Results[0], response.Results[1]
	if response.Type != "A" || response.Name != "intranet.corp.example." || len(response.Results) != 2 {
		t.Fatalf("response = %+v", response)
	}
	if system.Resolver != "system" || system.Server != "114.114.114.114" || system.Rcode != "NXDOMAIN" ||
		system.Error != nil || system.Path.Kind != PathLocal {
		t.Fatalf("system = %+v", system)
	}
	if tunnel.Server != "198.51.100.53" || tunnel.Rcode != "NOERROR" || tunnel.Answers[0].Value != "198.51.100.34" ||
		tunnel.Path.Kind != PathTunnel {
		t.Fatalf("tunnel = %+v", tunnel)
	}
	want := []string{"192.0.2.1 intranet.corp.example. A false", "114.114.114.114 intranet.corp.example. A false",
		"198.51.100.53 intranet.corp.example. A false"}
	if !reflect.DeepEqual(asked, want) {
		t.Fatalf("asked = %v", asked)
	}

	asked = nil
	response, err = LookupDNS(context.Background(), DNSRequest{Target: "198.51.100.34", Resolver: "custom", Server: "8.8.8.8", ForceLocal: true})
	if err != nil || response.Type != "PTR" || response.Name != "34.100.51.198.in-addr.arpa." || asked[0] != "8.8.8.8 34.100.51.198.in-addr.arpa. PTR true" {
		t.Fatalf("PTR = %+v %v %v", response, err, asked)
	}

	for _, req := range []DNSRequest{
		{Target: "x.example", Type: "SRV"}, {Target: "x.example", Resolver: "doh"},
		{Target: "x.example", Resolver: "custom", Server: "dns.google"}, {Target: "198.51.100.20", Type: "A"}, {Target: ""},
	} {
		if _, err := LookupDNS(context.Background(), req); err == nil {
			t.Errorf("%+v accepted", req)
		}
	}

	SetTunnelSource(nil)
	if _, err := LookupDNS(context.Background(), DNSRequest{Target: "x.example", Resolver: "tunnel"}); AsError(err).Code != CodeNoTunnel {
		t.Fatalf("tunnel without VPN: %v", err)
	}
	response, err = LookupDNS(context.Background(), DNSRequest{Target: "x.example", Compare: true})
	if err != nil || response.Results[1].Error == nil || response.Results[1].Error.Code != CodeNoTunnel {
		t.Fatalf("compare without VPN = %+v %v", response, err)
	}
}

func TestReverseNameAndResolvConf(t *testing.T) {
	if got := reverseName(net.ParseIP("2001:db8::1")); got != "1.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.8.b.d.0.1.0.0.2.ip6.arpa." {
		t.Fatalf("reverse = %s", got)
	}
	servers := parseResolvConf("# generated\nnameserver 127.0.0.53\nnameserver fe80::1%en0 ; zone\noptions edns0\nnameserver 127.0.0.53\nnameserver bogus\nsearch lan\n")
	if len(servers) != 2 || servers[0].String() != "127.0.0.53" || servers[1].String() != "fe80::1" {
		t.Fatalf("servers = %v", servers)
	}
}

func TestExchange(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	id, query, err := buildQuery("www.example.com.", dnsmessage.TypeA)
	if err != nil {
		t.Fatal(err)
	}
	reply := dnsReply(t, id, "www.example.com.", dnsmessage.TypeA, dnsmessage.RCodeSuccess, nil)

	udp, err := net.ListenPacket("udp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer udp.Close()
	go func() {
		buffer := make([]byte, 1500)
		n, from, err := udp.ReadFrom(buffer)
		if err != nil || n != len(query) {
			return
		}
		udp.WriteTo(append([]byte{0xff, 0xff}, reply[2:]...), from) // another id: ignored
		udp.WriteTo(reply, from)
	}()
	got, err := exchangeUDP(ctx, net.Dialer{}, udp.LocalAddr().String(), id, query)
	if err != nil || !bytes.Equal(got, reply) {
		t.Fatalf("udp = %x %v", got, err)
	}

	tcp, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer tcp.Close()
	go func() {
		conn, err := tcp.Accept()
		if err != nil {
			return
		}
		defer conn.Close()
		framed := make([]byte, 2+len(query))
		if _, err := io.ReadFull(conn, framed); err != nil {
			return
		}
		conn.Write(append([]byte{byte(len(reply) >> 8), byte(len(reply))}, reply...))
	}()
	got, err = exchangeTCP(ctx, net.Dialer{}, tcp.Addr().String(), id, query)
	if err != nil || !bytes.Equal(got, reply) {
		t.Fatalf("tcp = %x %v", got, err)
	}
}
