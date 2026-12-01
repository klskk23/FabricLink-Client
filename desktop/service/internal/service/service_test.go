//go:build linux || darwin

package service

import (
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
	dir, err := os.MkdirTemp("", "flsvc")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.RemoveAll(dir) })
	sock := filepath.Join(dir, "s.sock")
	m := tunnel.NewManager(tunnel.Config{OpenVPN: "/nonexistent/openvpn", RunDir: filepath.Join(dir, "run"), Log: logbuf.New(100, nil)})
	l, err := ipc.ListenUnix(sock)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { l.Close() })
	go ipc.Serve(l, authz, &Service{M: m})
	return m, sock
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
	if Authorize(&ipc.Caller{Interactive: true}) != nil || Authorize(&ipc.Caller{Admin: true}) != nil {
		t.Fatal("interactive/admin rejected")
	}
	if Authorize(&ipc.Caller{}) == nil {
		t.Fatal("non-interactive accepted")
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
