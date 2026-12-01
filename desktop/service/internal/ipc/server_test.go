//go:build linux || darwin

package ipc

import (
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"testing"
	"time"
)

type slowHandler struct{}

func (slowHandler) Serve(ctx context.Context, _ *Caller, method string, _ json.RawMessage) (any, func(context.Context, func(string, any) error), error) {
	if method == "slow" {
		select {
		case <-time.After(2 * time.Second):
		case <-ctx.Done():
		}
	}
	return method, nil, nil
}

// A slow request must not hold up the next one on the same connection.
func TestRequestsRunConcurrently(t *testing.T) {
	dir, err := os.MkdirTemp("", "flipc")
	if err != nil {
		t.Fatal(err)
	}
	defer os.RemoveAll(dir)
	l, err := ListenUnix(filepath.Join(dir, "s.sock"))
	if err != nil {
		t.Fatal(err)
	}
	defer l.Close()
	go Serve(l, func(*Caller) error { return nil }, slowHandler{})
	conn, err := DialPath(filepath.Join(dir, "s.sock"))
	if err != nil {
		t.Fatal(err)
	}
	c := NewClient(conn)
	defer c.Close()
	go c.Call("slow", nil, nil)
	time.Sleep(50 * time.Millisecond)
	start := time.Now()
	var out string
	if err := c.Call("fast", nil, &out); err != nil || out != "fast" {
		t.Fatalf("fast: %v %q", err, out)
	}
	if d := time.Since(start); d > time.Second {
		t.Fatalf("fast call waited %s behind the slow one", d)
	}
}
