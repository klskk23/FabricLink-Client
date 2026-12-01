//go:build linux || darwin

package service

import (
	"context"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"testing"
	"time"

	"fabriclink/desktop/service/internal/ipc"
	"fabriclink/desktop/service/internal/logbuf"
	"fabriclink/desktop/service/internal/tunnel"
)

func serve(t *testing.T, authz ipc.Authorizer) (*tunnel.Manager, string) {
	t.Helper()
	m := tunnel.NewManager(tunnel.Config{OpenVPN: "/nonexistent/openvpn", RunDir: filepath.Join(t.TempDir(), "run"), Log: logbuf.New(100, nil)})
	return m, listen(t, authz, &Service{M: m})
}

// listen serves h on a new socket and returns its path.
func listen(t *testing.T, authz ipc.Authorizer, h ipc.Handler) string {
	t.Helper()
	dir, err := os.MkdirTemp("", "flsvc") // short: socket paths are limited
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.RemoveAll(dir) })
	sock := filepath.Join(dir, "s.sock")
	l, err := ipc.ListenUnix(sock)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { l.Close() })
	go ipc.Serve(l, authz, h)
	return sock
}

func dial(t *testing.T, sock string) *ipc.Client {
	t.Helper()
	conn, err := ipc.DialPath(sock)
	if err != nil {
		t.Fatal(err)
	}
	c := ipc.NewClient(conn)
	t.Cleanup(func() { c.Close() })
	return c
}

func allowAll(*ipc.Caller) error { return nil }

func TestHelloStatusSubscribe(t *testing.T) {
	_, sock := serve(t, allowAll)
	c := dial(t, sock)
	var hello struct {
		Protocol int `json:"protocol"`
		Caller   struct {
			ID string `json:"id"`
		} `json:"caller"`
	}
	if err := c.Call("hello", nil, &hello); err != nil {
		t.Fatal(err)
	}
	if hello.Protocol != ipc.Protocol || hello.Caller.ID == "" {
		t.Fatalf("hello: %+v", hello)
	}
	if err := c.Call("subscribe", map[string]bool{"logs": true}, nil); err != nil {
		t.Fatal(err)
	}
	first := <-c.Events()
	if first.Event != "status" {
		t.Fatalf("first event: %+v", first)
	}
	// Requests keep working on a subscribed connection; a connect to a
	// missing OpenVPN ends in "failed" and is pushed as events.
	prof := "client\ndev tun\nremote 203.0.113.1 1194\nauth-user-pass\n"
	if err := c.Call("connect", map[string]any{"profile": prof, "username": "u", "password": "p", "node": map[string]string{"id": "n1", "name": "N1"}}, nil); err != nil {
		t.Fatal(err)
	}
	deadline := time.After(10 * time.Second)
	sawLog := false
	for {
		select {
		case ev := <-c.Events():
			if ev.Event == "log" {
				sawLog = true
			}
			if ev.Event == "status" {
				b, _ := json.Marshal(ev.Data)
				var st StatusView
				_ = json.Unmarshal(b, &st)
				if st.State == tunnel.Failed {
					if st.Error.Code != "openvpn_missing" || !st.IsOwner || st.Node == nil || !sawLog {
						t.Fatalf("failed status: %s (log seen %v)", b, sawLog)
					}
					return
				}
			}
		case <-deadline:
			t.Fatal("no failed status event")
		}
	}
}

func TestErrorsOverTheWire(t *testing.T) {
	_, sock := serve(t, allowAll)
	c := dial(t, sock)
	err := c.Call("connect", map[string]any{"profile": "client\nup /bin/sh\n", "username": "u", "password": "p"}, nil)
	var e *ipc.Error
	if !errors.As(err, &e) || e.Code != "profile_rejected" {
		t.Fatalf("connect: %v", err)
	}
	if err := c.Call("disconnect", nil, nil); !errors.As(err, &e) || e.Code != "not_connected" {
		t.Fatalf("disconnect: %v", err)
	}
	if err := c.Call("bogus", nil, nil); !errors.As(err, &e) || e.Code != "unknown_method" {
		t.Fatalf("bogus: %v", err)
	}
}

func TestRejectedCaller(t *testing.T) {
	_, sock := serve(t, func(*ipc.Caller) error { return errors.New("not interactive") })
	c := dial(t, sock)
	var e *ipc.Error
	if err := c.Call("status", nil, nil); !errors.As(err, &e) || e.Code != "forbidden" {
		t.Fatalf("status: %v", err)
	}
}

func TestAuthorize(t *testing.T) {
	defer func(f func(string) error) { trustCaller = f }(trustCaller)
	trustCaller = func(exe string) error {
		if exe != "/trusted" {
			return errors.New("untrusted program")
		}
		return nil
	}
	if Authorize(&ipc.Caller{Interactive: true, Exe: "/trusted"}) != nil || Authorize(&ipc.Caller{Admin: true}) != nil {
		t.Fatal("interactive/admin rejected")
	}
	if Authorize(&ipc.Caller{Exe: "/trusted"}) == nil {
		t.Fatal("non-interactive accepted")
	}
	if Authorize(&ipc.Caller{Interactive: true, Exe: "/elsewhere"}) == nil {
		t.Fatal("untrusted program accepted")
	}
}

func TestViewHidesOtherUsersTunnel(t *testing.T) {
	st := tunnel.Status{State: tunnel.Connected, Owner: &tunnel.Owner{ID: "1", Name: "alice"},
		Node: &tunnel.Node{ID: "n", Name: "N"}, TunnelIP: "10.8.0.6", Interface: "tun0"}
	v := view(st, &ipc.Caller{ID: "2"})
	if v.IsOwner || v.Node != nil || v.TunnelIP != "" || v.Owner.Name != "alice" || v.State != tunnel.Connected {
		t.Fatalf("other user sees: %+v", v)
	}
	if v := view(st, &ipc.Caller{ID: "1"}); !v.IsOwner || v.Node == nil {
		t.Fatalf("owner sees: %+v", v)
	}
}

// as presents every caller of h as another user.
type as struct {
	h  ipc.Handler
	id string
}

func (a as) Serve(ctx context.Context, c *ipc.Caller, method string, params json.RawMessage) (any, func(context.Context, func(string, any) error), error) {
	other := *c
	other.ID, other.Name, other.Admin = a.id, a.id, false
	return a.h.Serve(ctx, &other, method, params)
}

func TestDiagErrorsOverTheWire(t *testing.T) {
	_, sock := serve(t, allowAll)
	c := dial(t, sock)
	var e *ipc.Error
	for _, call := range []struct {
		method string
		params any
		code   string
	}{
		{"diag.dns", map[string]any{"target": "a b"}, "invalid_target"},
		{"diag.dns", map[string]any{"target": "example.com", "resolver": "custom"}, "invalid_request"},
		{"diag.dns", map[string]any{"target": "example.com", "resolver": "tunnel"}, "no_tunnel_dns"},
		{"diag.ping", map[string]any{"target": 5}, "invalid_request"},
		{"diag.ping", map[string]any{"target": "192.0.2.1", "count": 101}, "invalid_request"},
		{"diag.trace", map[string]any{"target": "192.0.2.1", "max_hops": 65}, "invalid_request"},
		{"diag.latency", map[string]any{"hosts": []string{}}, "invalid_request"},
		{"diag.run", map[string]any{"run_id": "nope"}, "run_not_found"},
		{"diag.cancel", map[string]any{"run_id": "nope"}, "run_not_found"},
		{"diag.bogus", nil, "unknown_method"},
	} {
		if err := c.Call(call.method, call.params, nil); !errors.As(err, &e) || e.Code != call.code {
			t.Errorf("%s %v: %v, want %s", call.method, call.params, err, call.code)
		}
	}
	var targets struct {
		Targets []any `json:"targets"`
	}
	if err := c.Call("diag.targets", nil, &targets); err != nil || targets.Targets == nil || len(targets.Targets) != 0 {
		t.Fatalf("targets without a tunnel: %+v %v", targets, err)
	}
}

func TestDiagPingEventsGoToItsCaller(t *testing.T) {
	m, sock := serve(t, allowAll)
	c := dial(t, sock)
	other := dial(t, listen(t, allowAll, as{h: &Service{M: m}, id: "other"}))
	for _, client := range []*ipc.Client{c, other} {
		if err := client.Call("subscribe", map[string]bool{"diag": true}, nil); err != nil {
			t.Fatal(err)
		}
	}

	var run struct {
		RunID  string `json:"run_id"`
		Status string `json:"status"`
	}
	err := c.Call("diag.ping", map[string]any{"target": "127.0.0.1", "count": 2, "interval_ms": 200}, &run)
	var e *ipc.Error
	if errors.As(err, &e) && e.Code == "permission" {
		t.Skipf("ICMP is not permitted here: %v", err)
	}
	if err != nil || run.RunID == "" || run.Status != "running" {
		t.Fatalf("diag.ping: %+v %v", run, err)
	}
	for _, method := range []string{"diag.run", "diag.cancel"} {
		if err := other.Call(method, map[string]string{"run_id": run.RunID}, nil); !errors.As(err, &e) || e.Code != "run_not_found" {
			t.Fatalf("other caller's %s: %v", method, err)
		}
	}

	type event struct {
		Type string `json:"type"`
		Data struct {
			RunID   string `json:"run_id"`
			Status  string `json:"status"`
			Summary struct {
				Sent     int `json:"sent"`
				Received int `json:"received"`
			} `json:"summary"`
		} `json:"data"`
	}
	pings := 0
	deadline := time.After(10 * time.Second)
	for done := false; !done; {
		select {
		case msg := <-c.Events():
			if msg.Event != "diag" {
				continue
			}
			b, _ := json.Marshal(msg.Data)
			var ev event
			_ = json.Unmarshal(b, &ev)
			if ev.Data.RunID != run.RunID {
				t.Fatalf("event of another run: %s", b)
			}
			switch ev.Type {
			case "diagnostics_ping":
				pings++
			case "diagnostics_done":
				if ev.Data.Status != "completed" || ev.Data.Summary.Sent != 2 || ev.Data.Summary.Received != 2 || pings != 2 {
					t.Fatalf("done after %d pings: %s", pings, b)
				}
				done = true
			default:
				t.Fatalf("unexpected event: %s", b)
			}
		case <-deadline:
			t.Fatalf("no diagnostics_done (%d pings)", pings)
		}
	}
	if err := c.Call("diag.run", map[string]string{"run_id": run.RunID}, &run); err != nil || run.Status != "completed" {
		t.Fatalf("diag.run: %+v %v", run, err)
	}
	for {
		select {
		case msg := <-other.Events():
			if msg.Event == "diag" {
				t.Fatalf("other caller received %+v", msg)
			}
		default:
			return
		}
	}
}
