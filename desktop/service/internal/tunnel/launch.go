package tunnel

import (
	"bufio"
	"context"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strings"
	"sync"
	"time"

	"fabriclink/desktop/service/internal/ipc"
)

var errOpenVPNMissing = errors.New("OpenVPN is not installed")

// compressionRejected is OpenVPN's message when a DCO session receives pushed
// compression framing it cannot apply (FancyWAN pushes `comp-lzo no`).
const compressionRejected = "server pushed compression settings that are not allowed"

// tapUnavailable is OpenVPN's message on Windows when no TAP-Windows6 adapter
// is free. OpenVPN 2.7 only creates one through its interactive service,
// which the FabricLink service does not use.
const tapUnavailable = "All tap-windows6 adapters on this system are currently in use or disabled"

// ipv6AddressFailed reports OpenVPN's fatal error when it cannot put the IPv6
// placeholder address (ipv6BlockArgs) on the tunnel interface, which happens
// when IPv6 is turned off on that interface alone (e.g. unbound from the
// Windows adapter) and hostIPv6Enabled cannot tell. lastNetshIPv6 says
// whether the last netsh command OpenVPN ran set an IPv6 address.
func ipv6AddressFailed(line string, lastNetshIPv6 bool) bool {
	return strings.Contains(line, "NETSH: command failed") && lastNetshIPv6 || // Windows
		strings.Contains(line, "can't add IPv6 to interface") || // Linux
		strings.Contains(line, "ifconfig inet6 failed") // macOS
}

var (
	devBracket = regexp.MustCompile(`device \[([^\]]+)\] opened`)                  // Windows TAP / DCO
	devPlain   = regexp.MustCompile(`(?:TUN/TAP device|Opened utun device) (\S+)`) // Linux / macOS
)

// outcome is how one OpenVPN process ended.
type outcome struct {
	connected       bool
	authFailed      bool
	compression     bool
	noTAP           bool
	ipv6Failed      bool
	unsupportedAuth string
	optionsError    string
	startErr        error
	exitErr         error
	// takenOver ends the session: another device of the account took the
	// node while OpenVPN was restarting (Config.BeforeReconnect).
	takenOver *ipc.Error
	// armed: connected since BeforeReconnect last ran, so losing the
	// tunnel now is checked. OpenVPN's retries that never got connected
	// again are not.
	armed bool
}

// launch runs one OpenVPN process until it exits or the session is stopped.
func (m *Manager) launch(s *session) (o outcome) {
	dir := m.cfg.RunDir
	if err := ensureRunDir(dir); err != nil {
		o.startErr = fmt.Errorf("prepare %s: %w", dir, err)
		return
	}
	m.mu.Lock()
	m.seq++
	n := m.seq
	m.mu.Unlock()
	prof := filepath.Join(dir, fmt.Sprintf("profile-%d.ovpn", n))
	if err := os.WriteFile(prof, []byte(s.profile), 0o600); err != nil {
		o.startErr = err
		return
	}
	defer os.Remove(prof)
	ep, err := newMgmtEndpoint(dir, n)
	if err != nil {
		o.startErr = err
		return
	}
	defer ep.cleanup()

	// Options after --config override the profile: the service decides
	// script-security, credentials handling and the control interface.
	args := []string{"--config", prof}
	args = append(args, platformArgs()...)
	args = append(args, "--auth-retry", "none", "--auth-user-pass",
		"--management-query-passwords", "--management-hold", "--suppress-timestamps")
	args = append(args, ep.args...)
	if ipv6Enabled() && !s.noIPv6 {
		args = append(args, ipv6BlockArgs...)
	}
	if s.noDCO {
		args = append(args, "--disable-dco")
	}
	hooks, hookID := m.cfg.Hooks, ""
	if hooks != nil {
		bin, err := exec.LookPath(m.cfg.OpenVPN)
		if err != nil {
			o.startErr = fmt.Errorf("%w (%s)", errOpenVPNMissing, m.cfg.OpenVPN)
			return
		}
		id, extra, err := hooks.Prepare(bin)
		if err != nil {
			o.startErr = err
			return
		}
		hookID = id
		defer func() {
			if err := hooks.Exited(id); err != nil {
				m.logf("%v", err)
			}
		}()
		args = append(args, extra...)
	}
	p, err := startOpenVPN(m.cfg.OpenVPN, args)
	if err != nil {
		if errors.Is(err, fs.ErrNotExist) {
			err = fmt.Errorf("%w (%s)", errOpenVPNMissing, m.cfg.OpenVPN)
		}
		o.startErr = err
		return
	}
	if hooks != nil {
		if err := hooks.Started(hookID, p.cmd.Process.Pid); err != nil {
			p.kill()
			go io.Copy(io.Discard, p.out) //nolint:errcheck // drain until the process exits
			_ = p.wait()
			o.startErr = err
			return
		}
	}
	if s.noDCO {
		m.logf("starting OpenVPN without DCO")
	}

	var mu sync.Mutex // guards o while the process runs
	localStop := make(chan struct{})
	var stopOnce sync.Once
	stopLocal := func() { stopOnce.Do(func() { close(localStop) }) }

	exited := make(chan struct{})
	go func() {
		sc := bufio.NewScanner(p.out)
		sc.Buffer(make([]byte, 16<<10), 1<<20)
		lastNetshIPv6 := false
		for sc.Scan() {
			line := sc.Text()
			m.cfg.Log.Add(line)
			if strings.HasPrefix(line, "NETSH: ") && strings.Contains(line, "netsh.exe") {
				lastNetshIPv6 = strings.Contains(line, " interface ipv6 ")
			}
			mu.Lock()
			switch {
			case ipv6AddressFailed(line, lastNetshIPv6):
				o.ipv6Failed = true
			case strings.Contains(line, compressionRejected):
				o.compression = true
				stopLocal()
			case strings.Contains(line, tapUnavailable):
				o.noTAP = true
			case strings.Contains(line, "Options error:"):
				if o.optionsError == "" {
					o.optionsError = strings.TrimSpace(line)
				}
			case strings.Contains(line, "AUTH_FAILED"):
				o.authFailed = true
			}
			mu.Unlock()
			if info, ok := parsePushReply(line); ok {
				m.mu.Lock()
				if m.sess == s {
					remote := m.info.Remote
					m.info = info
					m.info.Remote = remote
				}
				m.mu.Unlock()
			}
			if iface, driver := parseDevice(line); iface != "" {
				m.update(s, func(st *Status) { st.Interface, st.Driver = iface, driver })
			}
		}
		err := p.wait()
		mu.Lock()
		o.exitErr = err
		mu.Unlock()
		close(exited)
	}()

	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	go func() {
		select {
		case <-exited:
			cancel()
		case <-ctx.Done():
		}
	}()
	mg, err := dialMgmt(ctx, ep.network, ep.addr, ep.password)
	cancel()
	if err != nil {
		select {
		case <-exited:
		default:
			m.logf("cannot reach the OpenVPN management interface: %v", err)
			p.terminate()
		}
	} else {
		defer mg.close()
		var last struct {
			at     time.Time
			rx, tx uint64
		}
		held := false // the start-up hold was released
		go mg.read(func(ev mgmtEvent) {
			switch ev.Kind {
			case "hold":
				// The hold flag stays on, so OpenVPN also waits here before
				// each restart: a restart after being connected first asks
				// whether another device of the account took the node, without
				// kicking it back meanwhile.
				mu.Lock()
				first, wasUp := !held, o.armed && m.cfg.BeforeReconnect != nil
				held = true
				if wasUp {
					o.armed = false
				}
				mu.Unlock()
				go func() {
					if first {
						if err := mg.run("state on", "bytecount 1", "hold release"); err != nil {
							m.logf("%v", err)
						}
						return
					}
					if wasUp {
						if e := m.cfg.BeforeReconnect(s.owner, s.node, time.Now()); e != nil {
							mu.Lock()
							o.takenOver = e
							mu.Unlock()
							m.logf("%s", e.Message)
							stopLocal()
							return
						}
					}
					if err := mg.run("hold release"); err != nil {
						m.logf("%v", err)
					}
				}()
			case "password-need":
				go func() {
					if err := mg.run("username \"Auth\" "+quote(s.user), "password \"Auth\" "+quote(s.pass)); err != nil {
						m.logf("%v", err)
					}
				}()
			case "password-failed":
				mu.Lock()
				o.authFailed = true
				mu.Unlock()
			case "password-other":
				mu.Lock()
				o.unsupportedAuth = ev.Text
				mu.Unlock()
				stopLocal()
			case "state":
				switch ev.State {
				case "CONNECTED":
					mu.Lock()
					o.connected, o.armed = true, true
					mu.Unlock()
					now := time.Now()
					m.mu.Lock()
					if m.sess == s {
						m.info.Remote = ev.Remote
					}
					m.mu.Unlock()
					m.update(s, func(st *Status) {
						st.State, st.TunnelIP, st.Attempt, st.Error = Connected, ev.TunIP, 0, nil
						if st.ConnectedAt == nil {
							st.ConnectedAt = &now
						}
					})
				case "RECONNECTING":
					m.update(s, func(st *Status) {
						if st.State != Disconnecting {
							st.State, st.Error, st.RxRate, st.TxRate = Reconnecting, nil, 0, 0
						}
					})
				}
			case "bytecount":
				// OpenVPN reports every second ("bytecount 1"); rates are
				// measured over at least half a second.
				now := time.Now()
				if last.at.IsZero() || ev.Rx < last.rx || ev.Tx < last.tx {
					last.at, last.rx, last.tx = now, ev.Rx, ev.Tx
					m.update(s, func(st *Status) { st.RxBytes, st.TxBytes = ev.Rx, ev.Tx })
					return
				}
				dt := now.Sub(last.at).Seconds()
				if dt < 0.5 {
					m.update(s, func(st *Status) { st.RxBytes, st.TxBytes = ev.Rx, ev.Tx })
					return
				}
				rr, tr := uint64(float64(ev.Rx-last.rx)/dt), uint64(float64(ev.Tx-last.tx)/dt)
				last.at, last.rx, last.tx = now, ev.Rx, ev.Tx
				m.update(s, func(st *Status) { st.RxBytes, st.TxBytes, st.RxRate, st.TxRate = ev.Rx, ev.Tx, rr, tr })
			case "fatal":
				m.logf("OpenVPN fatal error: %s", ev.Text)
			}
		})
	}

	select {
	case <-exited:
	case <-s.stop:
		m.stopProcess(p, mg, exited)
	case <-localStop:
		m.stopProcess(p, mg, exited)
	}
	mu.Lock()
	defer mu.Unlock()
	return o
}

// stopProcess asks OpenVPN to exit (so it removes its routes), then escalates.
func (m *Manager) stopProcess(p *process, mg *mgmt, exited <-chan struct{}) {
	if mg != nil {
		go mg.cmd("signal SIGTERM") //nolint:errcheck // the process may exit before replying
	} else {
		p.terminate()
	}
	select {
	case <-exited:
		return
	case <-time.After(m.cfg.StopTimeout):
	}
	m.logf("OpenVPN did not stop in time; terminating")
	p.terminate()
	select {
	case <-exited:
		return
	case <-time.After(5 * time.Second):
	}
	p.kill()
	<-exited
}

// parseDevice recognises the line naming the tunnel interface.
func parseDevice(line string) (iface, driver string) {
	if mm := devBracket.FindStringSubmatch(line); mm != nil {
		switch lower := strings.ToLower(line); {
		case strings.Contains(lower, "ovpn-dco") || strings.Contains(lower, "data channel offload"):
			return mm[1], "dco"
		case strings.Contains(lower, "tap"):
			return mm[1], "tap"
		}
		return mm[1], "tun" // e.g. macOS utun
	}
	if mm := devPlain.FindStringSubmatch(line); mm != nil {
		return mm[1], "tun"
	}
	if strings.Contains(line, "DCO device ") && strings.Contains(line, " opened") {
		f := strings.Fields(line[strings.Index(line, "DCO device ")+len("DCO device "):])
		if len(f) > 0 {
			return f[0], "dco"
		}
	}
	return "", ""
}

// ipv6BlockArgs keep IPv6 from leaving outside the VPN. The servers push an
// IPv4-only tunnel (redirect-gateway def1), which leaves IPv6 on the local
// network of a dual-stack host. IPv6 is routed into the tunnel (the routes
// `redirect-gateway ipv6` adds, without touching the IPv4 flags the server
// pushes) on a unique-local placeholder address, and answered there with
// "no route" so applications fall back to IPv4 at once. With DCO the packets
// bypass block-ipv6 and are dropped by the server instead.
var ipv6BlockArgs = []string{
	"--ifconfig-ipv6", "fd3c:1e5a:9b47::2/64", "fd3c:1e5a:9b47::1",
	"--route-ipv6", "::/3",
	"--route-ipv6", "2000::/4",
	"--route-ipv6", "3000::/4",
	"--route-ipv6", "fc00::/7",
	"--block-ipv6",
}

// ipv6Enabled reports whether the host can use IPv6 at all; when it cannot,
// nothing leaks and OpenVPN could not configure the placeholder address.
// A variable for tests.
var ipv6Enabled = hostIPv6Enabled
