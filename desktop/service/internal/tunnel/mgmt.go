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
//
// Commands are sent one at a time, each waiting for its SUCCESS/ERROR reply:
// OpenVPN on Windows mishandles several commands arriving in one read
// (seen as repeated and lost commands).
type mgmt struct {
	conn    net.Conn
	r       *bufio.Reader
	cmdMu   sync.Mutex // one command in flight
	replies chan string
	done    chan struct{}
}

// dialMgmt connects, retrying until OpenVPN has opened the interface or ctx
// ends, and answers the password prompt when the interface has one.
func dialMgmt(ctx context.Context, network, addr, password string) (*mgmt, error) {
	var d net.Dialer
	for {
		c, err := d.DialContext(ctx, network, addr)
		if err == nil {
			m := &mgmt{conn: c, r: bufio.NewReaderSize(c, 16<<10), replies: make(chan string, 8), done: make(chan struct{})}
			if password != "" {
				if err := m.login(password); err != nil {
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

// login answers "ENTER PASSWORD:" (sent without a newline, so it is glued to
// the reply line) and waits for the verdict.
func (m *mgmt) login(password string) error {
	if err := m.write(password); err != nil {
		return err
	}
	_ = m.conn.SetReadDeadline(time.Now().Add(10 * time.Second))
	defer m.conn.SetReadDeadline(time.Time{})
	for {
		line, err := m.r.ReadString('\n')
		if err != nil {
			return fmt.Errorf("management login: %w", err)
		}
		line = strings.TrimPrefix(strings.TrimSpace(line), "ENTER PASSWORD:")
		switch {
		case strings.HasPrefix(line, "SUCCESS:"):
			return nil
		case strings.HasPrefix(line, "ERROR:"):
			return fmt.Errorf("management login: %s", line)
		}
	}
}

func (m *mgmt) write(line string) error {
	_ = m.conn.SetWriteDeadline(time.Now().Add(5 * time.Second))
	_, err := m.conn.Write([]byte(line + "\n"))
	return err
}

// cmd sends one command and waits for its reply ("SUCCESS: ..." or an error).
func (m *mgmt) cmd(line string) (string, error) {
	m.cmdMu.Lock()
	defer m.cmdMu.Unlock()
	if err := m.write(line); err != nil {
		return "", err
	}
	select {
	case r := <-m.replies:
		if strings.HasPrefix(r, "ERROR:") {
			return r, fmt.Errorf("management command %q: %s", strings.Fields(line)[0], r)
		}
		return r, nil
	case <-m.done:
		return "", fmt.Errorf("management interface closed")
	case <-time.After(10 * time.Second):
		return "", fmt.Errorf("management command %q: no reply", strings.Fields(line)[0])
	}
}

// run sends commands in order, stopping at the first failure.
func (m *mgmt) run(lines ...string) error {
	for _, l := range lines {
		if _, err := m.cmd(l); err != nil {
			return err
		}
	}
	return nil
}

func (m *mgmt) close() error { return m.conn.Close() }

// read delivers notifications to fn and replies to cmd until the connection
// closes. fn must not call cmd (it would wait for itself).
func (m *mgmt) read(fn func(mgmtEvent)) {
	defer close(m.done)
	for {
		line, err := m.r.ReadString('\n')
		if t := strings.TrimSpace(line); t != "" {
			if strings.HasPrefix(t, "SUCCESS:") || strings.HasPrefix(t, "ERROR:") {
				select {
				case m.replies <- t:
				default:
				}
			} else if ev, ok := parseMgmt(t); ok {
				fn(ev)
			}
		}
		if err != nil {
			return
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
