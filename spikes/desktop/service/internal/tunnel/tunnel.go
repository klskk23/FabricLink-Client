// Package tunnel runs one OpenVPN 2.x process on behalf of one owner.
package tunnel

import (
	"bufio"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strings"
	"sync"
)

// Manager holds at most one tunnel at a time.
type Manager struct {
	mu    sync.Mutex
	cmd   *exec.Cmd
	owner string
	state string
	dco   bool
	log   []string
	stop  func() error
}

func NewManager() *Manager { return &Manager{state: "idle"} }

var ipRE = regexp.MustCompile(`\b(\d+)\.(\d+)\.\d+\.\d+\b`)

// Connect starts OpenVPN with the given profile and credentials.
func (m *Manager) Connect(owner, profile, user, pass string) error {
	if err := CheckProfile(profile); err != nil {
		return err
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.state == "connecting" || m.state == "connected" {
		return fmt.Errorf("busy: tunnel owned by %s", m.owner)
	}
	dir := runDir()
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return err
	}
	prof := filepath.Join(dir, "profile.ovpn")
	creds := filepath.Join(dir, "creds.txt")
	if err := os.WriteFile(prof, []byte(profile), 0o600); err != nil {
		return err
	}
	if err := os.WriteFile(creds, []byte(user+"\n"+pass+"\n"), 0o600); err != nil {
		return err
	}
	cmd, stop, err := command(prof, creds)
	if err != nil {
		return err
	}
	out, err := cmd.StdoutPipe()
	if err != nil {
		return err
	}
	cmd.Stderr = cmd.Stdout
	if err := cmd.Start(); err != nil {
		return err
	}
	m.cmd, m.stop, m.owner, m.state, m.dco, m.log = cmd, stop, owner, "connecting", false, nil
	go m.pump(bufio.NewScanner(out), creds)
	return nil
}

func (m *Manager) pump(sc *bufio.Scanner, creds string) {
	for sc.Scan() {
		line := sc.Text()
		m.mu.Lock()
		m.log = append(m.log, ipRE.ReplaceAllString(line, "$1.$2.x.x"))
		if len(m.log) > 400 {
			m.log = m.log[len(m.log)-400:]
		}
		if strings.Contains(line, "Initialization Sequence Completed") {
			m.state = "connected"
			_ = os.Remove(creds)
		}
		if dcoLine(line) {
			m.dco = true
		}
		m.mu.Unlock()
	}
	err := m.cmd.Wait()
	m.mu.Lock()
	m.state = "exited"
	m.log = append(m.log, fmt.Sprintf("openvpn exited: %v", err))
	m.mu.Unlock()
	_ = os.Remove(creds)
}

// Disconnect stops the tunnel; only its owner may do so.
func (m *Manager) Disconnect(caller string) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.cmd == nil || m.state == "exited" || m.state == "idle" {
		return errors.New("not connected")
	}
	if caller != m.owner {
		return fmt.Errorf("forbidden: tunnel owned by %s", m.owner)
	}
	return m.stop()
}

// Status reports state, DCO use, owner and the log tail.
func (m *Manager) Status(tail int) (state string, dco bool, owner string, log []string) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if tail > len(m.log) {
		tail = len(m.log)
	}
	return m.state, m.dco, m.owner, append([]string(nil), m.log[len(m.log)-tail:]...)
}
