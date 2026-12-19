// Package tunnel runs at most one OpenVPN 2.x session at a time on behalf of
// one owner. OpenVPN is controlled through its management interface: the
// service supplies credentials when asked (they are never written to disk),
// follows state and byte counters, and stops it with a signal.
package tunnel

import (
	"crypto/sha256"
	"errors"
	"fmt"
	"strings"
	"sync"
	"time"

	"fabriclink/desktop/service/internal/ipc"
	"fabriclink/desktop/service/internal/logbuf"
	"fabriclink/desktop/service/internal/profile"
)

// States reported to the app.
const (
	Idle          = "idle"
	Connecting    = "connecting"
	Connected     = "connected"
	Reconnecting  = "reconnecting"
	Disconnecting = "disconnecting"
	Failed        = "failed"
)

// Owner is the user a tunnel belongs to.
type Owner struct {
	ID   string `json:"id"`
	Name string `json:"name"`
}

// Node identifies the profile being connected (from the client API).
type Node struct {
	ID   string `json:"id"`
	Name string `json:"name"`
}

// Status is a snapshot of the tunnel.
type Status struct {
	State       string     `json:"state"`
	Owner       *Owner     `json:"owner,omitempty"`
	Node        *Node      `json:"node,omitempty"`
	Since       time.Time  `json:"since"`
	ConnectedAt *time.Time `json:"connected_at,omitempty"`
	TunnelIP    string     `json:"tunnel_ip,omitempty"`
	Interface   string     `json:"interface,omitempty"`
	// Driver is dco, tap or tun.
	Driver  string `json:"driver,omitempty"`
	RxBytes uint64 `json:"rx_bytes"`
	TxBytes uint64 `json:"tx_bytes"`
	// RxRate and TxRate are bytes per second over the last second.
	RxRate uint64 `json:"rx_rate"`
	TxRate uint64 `json:"tx_rate"`
	// Attempt counts automatic reconnects since the tunnel was last up.
	Attempt int        `json:"attempt,omitempty"`
	Error   *ipc.Error `json:"error,omitempty"`
}

// ConnectRequest is what the app sends to connect.
type ConnectRequest struct {
	Profile  string `json:"profile"`
	Username string `json:"username"`
	Password string `json:"password"`
	Node     Node   `json:"node"`
}

// Config tunes a Manager; zero values use the platform defaults.
type Config struct {
	OpenVPN string
	RunDir  string
	Log     *logbuf.Buffer
	// Backoff returns the wait before reconnect attempt n (1-based).
	Backoff func(n int) time.Duration
	// StopTimeout bounds a graceful stop before the process is terminated.
	StopTimeout time.Duration
	// Hooks, when set, follow every OpenVPN launch (macOS DNS ownership).
	Hooks LaunchHooks
	// BeforeReconnect, when set, runs when a connected tunnel is lost, before
	// OpenVPN reconnects (held at its restart, or before relaunching it); an
	// error ends the session instead (another device of the same account
	// took over a one-client node). It should return within about ten seconds.
	BeforeReconnect func(owner Owner, node Node, lost time.Time) *ipc.Error
	// CreateTAP adds a TAP-Windows6 adapter when OpenVPN finds none free
	// (Windows, without DCO).
	CreateTAP func() error
}

// LaunchHooks add options to one OpenVPN launch and follow its process.
type LaunchHooks interface {
	// Prepare is called before the start with the resolved OpenVPN binary.
	// The returned options are appended after the service's own (later
	// OpenVPN options win); id identifies the launch in the other calls.
	Prepare(openvpn string) (id string, args []string, err error)
	// Started records the started process; on error it is stopped.
	Started(id string, pid int) error
	// Exited is called once the process has exited (or failed to start).
	Exited(id string) error
}

// Manager owns the single tunnel.
type Manager struct {
	cfg   Config
	mu    sync.Mutex
	st    Status
	sess  *session
	subs  map[chan struct{}]struct{}
	noDCO map[[32]byte]bool
	// noIPv6: OpenVPN could not set the IPv6 placeholder address on this
	// host, so later sessions start without ipv6BlockArgs (until the service
	// restarts).
	noIPv6 bool
	seq    int64
	info   Info // pushed options of the current session
}

type session struct {
	owner      Owner
	node       Node
	profile    string
	user, pass string
	noDCO      bool
	noIPv6     bool
	tapCreated bool
	stop       chan struct{}
	stopOnce   sync.Once
	done       chan struct{}
}

func (s *session) requestStop() { s.stopOnce.Do(func() { close(s.stop) }) }

func (s *session) stopped() bool {
	select {
	case <-s.stop:
		return true
	default:
		return false
	}
}

// NewManager returns an idle manager.
func NewManager(cfg Config) *Manager {
	if cfg.OpenVPN == "" {
		cfg.OpenVPN = defaultOpenVPN()
	}
	if cfg.RunDir == "" {
		cfg.RunDir = defaultRunDir()
	}
	if cfg.Log == nil {
		cfg.Log = logbuf.New(2000, nil)
	}
	if cfg.Backoff == nil {
		cfg.Backoff = func(n int) time.Duration {
			d := time.Second << min(n-1, 5) // 1s, 2s, 4s ... 32s
			return min(d, 30*time.Second)
		}
	}
	if cfg.CreateTAP == nil {
		openvpn := cfg.OpenVPN
		cfg.CreateTAP = func() error { return createTAP(openvpn) }
	}
	if cfg.StopTimeout == 0 {
		cfg.StopTimeout = 10 * time.Second
	}
	return &Manager{cfg: cfg, st: Status{State: Idle, Since: time.Now()},
		subs: map[chan struct{}]struct{}{}, noDCO: map[[32]byte]bool{}}
}

// Log is the connection log.
func (m *Manager) Log() *logbuf.Buffer { return m.cfg.Log }

// Status returns a snapshot.
func (m *Manager) Status() Status {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.st
}

// Notify returns a channel signalled (coalesced) after status changes.
func (m *Manager) Notify() (<-chan struct{}, func()) {
	ch := make(chan struct{}, 1)
	m.mu.Lock()
	m.subs[ch] = struct{}{}
	m.mu.Unlock()
	return ch, func() {
		m.mu.Lock()
		delete(m.subs, ch)
		m.mu.Unlock()
	}
}

// updateLocked applies fn and notifies subscribers; m.mu must be held.
func (m *Manager) updateLocked(fn func(st *Status)) {
	prev := m.st.State
	fn(&m.st)
	if m.st.State != prev {
		m.st.Since = time.Now()
	}
	for ch := range m.subs {
		select {
		case ch <- struct{}{}:
		default:
		}
	}
}

func (m *Manager) update(s *session, fn func(st *Status)) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.sess == s {
		m.updateLocked(fn)
	}
}

func (m *Manager) logf(format string, a ...any) {
	m.cfg.Log.Add("fabriclink: " + fmt.Sprintf(format, a...))
}

// Connect starts a tunnel for owner. The owner of a running tunnel may
// connect again (e.g. to another node): the current one is stopped first.
func (m *Manager) Connect(owner Owner, req ConnectRequest) (Status, error) {
	if v := profile.Check(req.Profile); len(v) > 0 {
		return Status{}, &ipc.Error{Code: "profile_rejected", Message: "profile contains a forbidden directive: " + v[0].String(), Details: v}
	}
	if strings.TrimSpace(req.Profile) == "" {
		return Status{}, ipc.Errorf("invalid_request", "profile is empty")
	}
	if req.Username == "" || strings.ContainsAny(req.Username+req.Password, "\r\n\x00") {
		return Status{}, ipc.Errorf("invalid_request", "username is empty or credentials contain control characters")
	}
	m.mu.Lock()
	if cur := m.sess; cur != nil {
		if cur.owner.ID != owner.ID {
			m.mu.Unlock()
			return Status{}, &ipc.Error{Code: "busy", Message: "the tunnel is in use by another user", Details: map[string]string{"owner": cur.owner.Name}}
		}
		m.updateLocked(func(st *Status) { st.State = Disconnecting })
		m.mu.Unlock()
		cur.requestStop()
		select {
		case <-cur.done:
		case <-time.After(m.cfg.StopTimeout + 10*time.Second):
			return Status{}, ipc.Errorf("busy", "the previous tunnel did not stop")
		}
		m.mu.Lock()
		if m.sess != nil {
			m.mu.Unlock()
			return Status{}, ipc.Errorf("busy", "another connection started meanwhile")
		}
	}
	s := &session{owner: owner, node: req.Node, profile: req.Profile, user: req.Username, pass: req.Password,
		noDCO: m.noDCO[sha256.Sum256([]byte(req.Profile))], noIPv6: m.noIPv6,
		stop: make(chan struct{}), done: make(chan struct{})}
	m.sess = s
	m.info = Info{}
	o, n := owner, req.Node
	m.updateLocked(func(st *Status) { *st = Status{State: Connecting, Owner: &o, Node: &n, Since: time.Now()} })
	st := m.st
	m.mu.Unlock()
	m.logf("connecting to %q for %s", req.Node.Name, owner.Name)
	go m.run(s)
	return st, nil
}

// Disconnect stops the tunnel. Only its owner (or an administrator) may.
func (m *Manager) Disconnect(caller Owner, admin bool) (Status, error) {
	m.mu.Lock()
	s := m.sess
	if s == nil {
		m.mu.Unlock()
		return Status{}, ipc.Errorf("not_connected", "no tunnel is running")
	}
	if s.owner.ID != caller.ID && !admin {
		m.mu.Unlock()
		return Status{}, &ipc.Error{Code: "forbidden", Message: "the tunnel belongs to another user", Details: map[string]string{"owner": s.owner.Name}}
	}
	m.updateLocked(func(st *Status) { st.State = Disconnecting })
	st := m.st
	m.mu.Unlock()
	m.logf("disconnect requested by %s", caller.Name)
	s.requestStop()
	return st, nil
}

// Shutdown stops any tunnel and waits for it (service stop).
func (m *Manager) Shutdown(timeout time.Duration) {
	m.mu.Lock()
	s := m.sess
	m.mu.Unlock()
	if s == nil {
		return
	}
	s.requestStop()
	select {
	case <-s.done:
	case <-time.After(timeout):
	}
}

// run keeps the session's OpenVPN running until it is stopped or fails for a
// reason that retrying cannot fix.
func (m *Manager) run(s *session) {
	defer close(s.done)
	attempt := 0
	var final *ipc.Error
	for {
		o := m.launch(s)
		if o.connected {
			attempt = 0
		}
		switch {
		case s.stopped():
		case o.takenOver != nil:
			final = o.takenOver
		case o.authFailed:
			final = ipc.Errorf("auth_failed", "the server rejected the username or password")
		case o.unsupportedAuth != "":
			final = ipc.Errorf("unsupported_auth", "the server asked for unsupported credentials: "+o.unsupportedAuth)
		case o.optionsError != "":
			final = ipc.Errorf("openvpn_options", o.optionsError)
		case errors.Is(o.startErr, errOpenVPNMissing):
			final = ipc.Errorf("openvpn_missing", o.startErr.Error())
		case o.compression && !s.noDCO:
			// FancyWAN pushes compression framing that DCO cannot carry.
			s.noDCO = true
			m.mu.Lock()
			m.noDCO[sha256.Sum256([]byte(s.profile))] = true
			m.mu.Unlock()
			m.logf("server pushes compression settings that DCO cannot handle; retrying without DCO")
			continue
		case o.ipv6Failed && !s.noIPv6:
			// IPv6 is off on the tunnel interface, so IPv6 cannot be routed
			// there to be blocked; connecting matters more.
			s.noIPv6 = true
			m.mu.Lock()
			m.noIPv6 = true
			m.mu.Unlock()
			m.logf("cannot set an IPv6 address on the tunnel interface; retrying without blocking IPv6")
			continue
		case o.noTAP && !s.tapCreated:
			// Once per session: a second miss means the new adapter is not
			// usable either, and retrying would not change that.
			s.tapCreated = true
			if err := m.cfg.CreateTAP(); err != nil {
				final = ipc.Errorf("tap_unavailable", "no TAP-Windows6 adapter is free and none could be created: "+err.Error())
				break
			}
			m.logf("no TAP-Windows6 adapter was free; created one")
			continue
		case o.noTAP:
			final = ipc.Errorf("tap_unavailable", "no TAP-Windows6 adapter is free")
		default:
			attempt++
			if o.armed && m.cfg.BeforeReconnect != nil {
				m.update(s, func(st *Status) {
					st.State, st.Attempt = Reconnecting, attempt
					st.Error = ipc.Errorf("connection_lost", "connection lost")
					st.RxRate, st.TxRate = 0, 0
				})
				res := make(chan *ipc.Error, 1)
				lost := time.Now()
				go func() { res <- m.cfg.BeforeReconnect(s.owner, s.node, lost) }()
				select {
				case <-s.stop:
					break
				case e := <-res:
					if e != nil {
						final = e
						break
					}
				}
				if s.stopped() || final != nil {
					break
				}
			}
			delay := m.cfg.Backoff(attempt)
			reason := "OpenVPN exited"
			if o.startErr != nil {
				reason = o.startErr.Error()
			} else if o.exitErr != nil {
				reason = "OpenVPN exited: " + o.exitErr.Error()
			}
			m.logf("%s; reconnecting in %s (attempt %d)", reason, delay, attempt)
			m.update(s, func(st *Status) {
				st.State, st.Attempt = Reconnecting, attempt
				st.Error = ipc.Errorf("connection_lost", reason)
				st.RxRate, st.TxRate = 0, 0
			})
			select {
			case <-s.stop:
			case <-time.After(delay):
				continue
			}
		}
		break
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.sess != s {
		return
	}
	m.sess = nil
	if final != nil {
		m.logf("connection failed: %s", final.Message)
		m.updateLocked(func(st *Status) {
			st.State, st.Error, st.ConnectedAt, st.TunnelIP, st.RxRate, st.TxRate = Failed, final, nil, "", 0, 0
		})
		return
	}
	m.logf("disconnected")
	m.updateLocked(func(st *Status) { *st = Status{State: Idle} })
}

// EnsurePrivateDir creates dir readable only by the service (and, on
// Windows, administrators), like the run directory.
func EnsurePrivateDir(dir string) error { return ensureRunDir(dir) }
