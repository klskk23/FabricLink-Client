package tunnel

import (
	"bufio"
	"context"
	"fmt"
	"net"
	"strconv"
	"strings"
	"sync"
	"time"
)

// mgmtEvent is one real-time notification from OpenVPN's management interface.
type mgmtEvent struct {
	Kind string // hold, password-need, password-failed, state, bytecount, fatal
	// state: OpenVPN state name, description, tunnel IPv4, remote address
	State, Desc, TunIP, Remote string
	Rx, Tx                     uint64
	Text                       string
}

// mgmt is a minimal client of the OpenVPN management interface.
type mgmt struct {
	conn net.Conn
	mu   sync.Mutex
}

// dialMgmt connects, retrying until OpenVPN has opened the interface or ctx ends.
func dialMgmt(ctx context.Context, network, addr, password string) (*mgmt, error) {
	var d net.Dialer
	for {
		c, err := d.DialContext(ctx, network, addr)
		if err == nil {
			m := &mgmt{conn: c}
			if password != "" {
				// OpenVPN prompts "ENTER PASSWORD:" without a newline; answering
				// straight away is fine, the prompt is glued to the next line.
				if err := m.send(password); err != nil {
					c.Close()
					return nil, err
				}
			}
			return m, nil
		}
		select {
		case <-ctx.Done():
			return nil, fmt.Errorf("management interface did not open: %w", err)
		case <-time.After(100 * time.Millisecond):
		}
	}
}

func (m *mgmt) send(line string) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	_ = m.conn.SetWriteDeadline(time.Now().Add(5 * time.Second))
	_, err := m.conn.Write([]byte(line + "\n"))
	return err
}

func (m *mgmt) close() error { return m.conn.Close() }

// read parses notifications until the connection closes.
func (m *mgmt) read(fn func(mgmtEvent)) {
	sc := bufio.NewScanner(m.conn)
	sc.Buffer(make([]byte, 16<<10), 1<<20)
	for sc.Scan() {
		if ev, ok := parseMgmt(sc.Text()); ok {
			fn(ev)
		}
	}
}

func parseMgmt(line string) (mgmtEvent, bool) {
	line = strings.TrimPrefix(strings.TrimRight(line, "\r"), "ENTER PASSWORD:")
	if !strings.HasPrefix(line, ">") {
		return mgmtEvent{}, false
	}
	kind, body, _ := strings.Cut(line[1:], ":")
	switch kind {
	case "HOLD":
		return mgmtEvent{Kind: "hold"}, true
	case "PASSWORD":
		switch {
		case strings.HasPrefix(body, "Need 'Auth'"):
			return mgmtEvent{Kind: "password-need", Text: body}, true
		case strings.HasPrefix(body, "Verification Failed"):
			return mgmtEvent{Kind: "password-failed", Text: body}, true
		case strings.HasPrefix(body, "Need "):
			return mgmtEvent{Kind: "password-other", Text: body}, true
		}
	case "STATE":
		// time,state,description,tun-ipv4,remote,remote-port,local,local-port,tun-ipv6
		f := strings.Split(body, ",")
		for len(f) < 6 {
			f = append(f, "")
		}
		return mgmtEvent{Kind: "state", State: f[1], Desc: f[2], TunIP: f[3], Remote: f[4]}, true
	case "BYTECOUNT":
		rx, tx, ok := strings.Cut(body, ",")
		r, err1 := strconv.ParseUint(rx, 10, 64)
		t, err2 := strconv.ParseUint(tx, 10, 64)
		if ok && err1 == nil && err2 == nil {
			return mgmtEvent{Kind: "bytecount", Rx: r, Tx: t}, true
		}
	case "FATAL":
		return mgmtEvent{Kind: "fatal", Text: body}, true
	}
	return mgmtEvent{}, false
}

// quote escapes a value for the management protocol's double-quoted form.
func quote(s string) string {
	s = strings.ReplaceAll(s, `\`, `\\`)
	return `"` + strings.ReplaceAll(s, `"`, `\"`) + `"`
}
