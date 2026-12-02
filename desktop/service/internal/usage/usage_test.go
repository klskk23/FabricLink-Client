package usage

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"sync"
	"testing"
	"time"

	"fabriclink/desktop/service/internal/tunnel"
)

type fakeServer struct {
	mu       sync.Mutex
	regs     int
	regBody  []map[string]any
	conflict []map[string]any // reply of /client/v1/conflicts
	reports  []map[string]any
	status   int // reply to reports; 0 = 204
	down     bool
	srv      *httptest.Server
	regReply int
}

func newServer(t *testing.T) *fakeServer {
	f := &fakeServer{}
	f.srv = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		f.mu.Lock()
		defer f.mu.Unlock()
		if f.down {
			w.WriteHeader(http.StatusBadGateway)
			return
		}
		var body map[string]any
		_ = json.NewDecoder(r.Body).Decode(&body)
		switch r.URL.Path {
		case "/client/v1/devices":
			if f.regReply != 0 {
				w.WriteHeader(f.regReply)
				return
			}
			f.regs++
			f.regBody = append(f.regBody, body)
			w.WriteHeader(http.StatusCreated)
			_ = json.NewEncoder(w).Encode(map[string]string{"device": "0123456789abcdef", "token": "tok"})
		case "/client/v1/conflicts":
			if r.Header.Get("Authorization") != "Bearer tok" {
				w.WriteHeader(http.StatusUnauthorized)
				return
			}
			_ = json.NewEncoder(w).Encode(map[string]any{"devices": append([]map[string]any{}, f.conflict...)})
		case "/client/v1/telemetry":
			if r.Header.Get("Authorization") != "Bearer tok" {
				w.WriteHeader(http.StatusUnauthorized)
				return
			}
			if f.status != 0 {
				w.WriteHeader(f.status)
				return
			}
			f.reports = append(f.reports, body)
			w.WriteHeader(http.StatusNoContent)
		}
	}))
	t.Cleanup(f.srv.Close)
	return f
}

type sim struct {
	st  tunnel.Status
	now time.Time
	r   *Reporter
}

func newSim(t *testing.T, f *fakeServer) *sim {
	s := &sim{now: time.Date(2026, 12, 2, 10, 0, 30, 0, time.UTC), st: tunnel.Status{State: tunnel.Idle}}
	s.r = &Reporter{
		Status: func() tunnel.Status { return s.st },
		Now:    func() time.Time { return s.now },
		HTTP:   f.srv.Client(),
		Device: Device{Name: "test", Platform: "linux", OSVersion: "1", ClientVersion: "1.0.0"},
		Dir:    t.TempDir(),
	}
	s.r.SetTarget("1000", &Target{Server: f.srv.URL, Enterprise: "Acme0001", Username: "alice"})
	return s
}

// tick advances one second; the tunnel moves rate bytes/s each way while up.
func (s *sim) tick(rate uint64) {
	s.now = s.now.Add(time.Second)
	if s.st.State == tunnel.Connected {
		s.st.RxBytes += rate
		s.st.TxBytes += rate / 10
		s.st.RxRate, s.st.TxRate = rate, rate/10
	}
	if s.r.Step() {
		s.r.Upload(context.Background())
	}
}

func (s *sim) connect() {
	s.st = tunnel.Status{State: tunnel.Connected, Owner: &tunnel.Owner{ID: "1000"}, Node: &tunnel.Node{ID: "node-1"}, TunnelIP: "10.8.0.2"}
}

func sumRx(reports []map[string]any) (rx float64, minutes int) {
	for _, rep := range reports {
		samples, _ := rep["samples"].([]any)
		for _, s := range samples {
			for _, m := range s.(map[string]any)["m"].([]any) {
				rx += m.([]any)[0].(float64)
				minutes++
			}
		}
	}
	return
}

func eventsOf(reports []map[string]any) []string {
	var out []string
	for _, rep := range reports {
		evs, _ := rep["events"].([]any)
		for _, e := range evs {
			out = append(out, e.(map[string]any)["k"].(string))
		}
	}
	return out
}

func TestSessionIsReportedExactly(t *testing.T) {
	f := newServer(t)
	s := newSim(t, f)
	s.connect()
	s.tick(0)                    // the first sample sets the baseline
	for i := 0; i < 12*60; i++ { // 12 minutes at 1000 B/s
		s.tick(1000)
	}
	s.st.State = tunnel.Idle
	for i := 0; i < 5; i++ {
		s.tick(0)
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.regs != 1 {
		t.Fatalf("registrations: %d", f.regs)
	}
	rx, minutes := sumRx(f.reports)
	if rx != 12*60*1000 || minutes != 13 {
		t.Fatalf("reported %v bytes in %d minutes", rx, minutes)
	}
	if ev := eventsOf(f.reports); len(ev) != 2 || ev[0] != "up" || ev[1] != "down" {
		t.Fatalf("events: %v", ev)
	}
	// up was sent within seconds, then 5-minute uploads, then down.
	if len(f.reports) < 3 || f.reports[0]["events"] == nil {
		t.Fatalf("reports: %d", len(f.reports))
	}
	if f.reports[0]["samples"] != nil {
		t.Fatal("first report should carry only the up event")
	}
}

func TestBacklogIsSentAfterOutage(t *testing.T) {
	f := newServer(t)
	s := newSim(t, f)
	s.connect()
	s.tick(500)
	f.mu.Lock()
	f.down = true
	f.mu.Unlock()
	for i := 0; i < 30*60; i++ { // 30 minutes offline
		s.tick(500)
	}
	f.mu.Lock()
	f.down = false
	f.mu.Unlock()
	for i := 0; i < 6*60; i++ {
		s.tick(500)
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	rx, _ := sumRx(f.reports)
	// Everything but the minute still open was delivered.
	if want := float64(500 * (1 + 30*60 + 6*60)); rx < want-60*500 || rx > want {
		t.Fatalf("delivered %v of %v bytes", rx, want)
	}
	if len(s.r.minutes) > 1 {
		t.Fatalf("queue not drained: %d", len(s.r.minutes))
	}
}

func TestStopsWhenEnterpriseTurnsReportingOff(t *testing.T) {
	f := newServer(t)
	s := newSim(t, f)
	s.connect()
	for i := 0; i < 10; i++ {
		s.tick(100)
	}
	f.mu.Lock()
	f.status = http.StatusForbidden
	f.mu.Unlock()
	for i := 0; i < 7*60; i++ {
		s.tick(100)
	}
	if !s.r.off || len(s.r.minutes) != 0 {
		t.Fatalf("still reporting: off=%v queued=%d", s.r.off, len(s.r.minutes))
	}
	// The next connect with a target (the enterprise turned it back on)
	// reports again.
	s.r.SetTarget("1000", &Target{Server: f.srv.URL, Enterprise: "Acme0001", Username: "alice"})
	if s.r.off {
		t.Fatal("SetTarget should resume reporting")
	}
}

func TestRegistrationRefusedMeansOff(t *testing.T) {
	f := newServer(t)
	f.regReply = http.StatusForbidden
	s := newSim(t, f)
	s.connect()
	for i := 0; i < 10; i++ {
		s.tick(100)
	}
	if !s.r.off {
		t.Fatal("refused registration should stop reporting")
	}
}

func TestQueueIsBounded(t *testing.T) {
	f := newServer(t)
	f.down = true
	s := newSim(t, f)
	s.connect()
	for i := 0; i < (MaxQueue+30)*60; i++ {
		s.now = s.now.Add(time.Second)
		s.st.RxBytes += 10
		s.r.Step() // never uploads: keeps queueing
	}
	if len(s.r.minutes) != MaxQueue {
		t.Fatalf("queue: %d", len(s.r.minutes))
	}
}

func TestTargetValidation(t *testing.T) {
	for _, tc := range []struct {
		server string
		ok     bool
	}{
		{"https://fabriclink.example.com", true},
		{"http://fabriclink.example.com", false},
		{"http://127.0.0.1:8080", true},
		{"https://user@x.example.com", false},
	} {
		tg := &Target{Server: tc.server, Enterprise: "A", Username: "u"}
		if err := tg.valid(); (err == nil) != tc.ok {
			t.Errorf("%s: %v", tc.server, err)
		}
	}
}

func TestFingerprintAndPerAccountDevices(t *testing.T) {
	f := newServer(t)
	s := newSim(t, f)
	s.r.Device.SystemID = "machine-1"
	tg := &Target{Server: f.srv.URL, Enterprise: "Acme0001", Username: "alice"}
	if _, err := s.r.Conflicts(context.Background(), "1000", tg, "node-1"); err != nil {
		t.Fatal(err)
	}
	if f.regs != 1 || f.regBody[0]["fingerprint"] != Fingerprint("machine-1", tg) || len(Fingerprint("machine-1", tg)) != 64 {
		t.Fatalf("registration: %+v", f.regBody)
	}
	// Same account again: no new registration. Another account: its own device.
	_, _ = s.r.Conflicts(context.Background(), "1000", tg, "node-1")
	bob := &Target{Server: f.srv.URL, Enterprise: "Acme0001", Username: "bob"}
	_, _ = s.r.Conflicts(context.Background(), "1000", bob, "node-1")
	if f.regs != 2 || f.regBody[1]["fingerprint"] == f.regBody[0]["fingerprint"] {
		t.Fatalf("per-account devices: %d %+v", f.regs, f.regBody)
	}
	if Fingerprint("", tg) != "" {
		t.Fatal("no system id must mean no fingerprint")
	}
}

func TestTookOver(t *testing.T) {
	saved := KickPolls
	KickPolls = []time.Duration{10 * time.Millisecond, 20 * time.Millisecond}
	defer func() { KickPolls = saved }()
	f := newServer(t)
	s := newSim(t, f)
	lost := time.Now()
	if c := s.r.TookOver("1000", "node-1", lost); c != nil {
		t.Fatalf("nobody else: %+v", c)
	}
	f.mu.Lock()
	f.conflict = []map[string]any{{"name": "OLD-PC", "platform": "windows", "started_at": lost.Add(-time.Hour)}}
	f.mu.Unlock()
	if c := s.r.TookOver("1000", "node-1", lost); c != nil {
		t.Fatalf("a device connected an hour ago did not take over: %+v", c)
	}
	f.mu.Lock()
	f.conflict = []map[string]any{{"name": "Pixel 8", "platform": "android", "started_at": lost.Add(2 * time.Second)}}
	f.mu.Unlock()
	if c := s.r.TookOver("1000", "node-1", lost); c == nil || c.Name != "Pixel 8" {
		t.Fatalf("take-over: %+v", c)
	}
	if c := s.r.TookOver("2000", "node-1", lost); c != nil {
		t.Fatal("another OS user's tunnel is not ours to check")
	}
}
