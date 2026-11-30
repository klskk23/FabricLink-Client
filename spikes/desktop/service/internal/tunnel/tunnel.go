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

	prof, creds string
	// noDCO is set after the server pushed options DCO cannot handle
	// (FancyWAN pushes `comp-lzo no`); the next start uses the TAP driver.
	noDCO, restarting bool
}

// compressionRejected is OpenVPN's message when a DCO session receives pushed
// compression framing it cannot apply.
const compressionRejected = "server pushed compression settings that are not allowed"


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
	m.owner, m.state, m.dco, m.log, m.prof, m.creds, m.noDCO = owner, "connecting", false, nil, prof, creds, false
	return m.startLocked()
}

func (m *Manager) startLocked() error {
	cmd, stop, err := command(m.prof, m.creds, m.noDCO)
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
	m.cmd, m.stop, m.state = cmd, stop, "connecting"
	go m.pump(cmd, bufio.NewScanner(out))
	return nil
}

func (m *Manager) pump(cmd *exec.Cmd, sc *bufio.Scanner) {
	creds := m.creds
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
		if dcoLine(line) && !m.noDCO {
			m.dco = true
		}
		if strings.Contains(line, compressionRejected) && !m.noDCO && !m.restarting {
			m.restarting = true
			m.log = append(m.log, "fabriclink: server pushes compression framing; retrying without DCO")
			_ = m.stop()
		}
		m.mu.Unlock()
	}
	err := cmd.Wait()
	m.mu.Lock()
	defer m.mu.Unlock()
	m.log = append(m.log, fmt.Sprintf("openvpn exited: %v", err))
	if m.restarting {
		m.restarting, m.noDCO, m.dco = false, true, false
		if err := m.startLocked(); err == nil {
			return
		}
	}
	m.state = "exited"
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
	// dco reports whether the current session runs on the DCO driver.
	m.mu.Lock()
	defer m.mu.Unlock()
	if tail > len(m.log) {
		tail = len(m.log)
	}
	return m.state, m.dco, m.owner, append([]string(nil), m.log[len(m.log)-tail:]...)
}
