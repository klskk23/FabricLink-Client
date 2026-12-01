package dnsmac

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"runtime"
)

var systemManager *Manager

// Initialize prepares the service's manager and recovers DNS left by an
// earlier service process (journal). Call once at service start, as root.
func Initialize() error {
	if runtime.GOOS != "darwin" {
		return nil
	}
	m, err := nativeManager()
	if err != nil {
		return err
	}
	m.Session, err = token()
	if err != nil {
		return err
	}
	p, err := m.Backend.Process(os.Getpid())
	if err != nil {
		return err
	}
	if p == nil {
		return errors.New("cannot identify DNS owner daemon")
	}
	m.Daemon = *p
	systemManager = m
	return m.Recover()
}

func Register(connection, executable string, force bool) (string, error) {
	if systemManager == nil {
		return "", errors.New("DNS manager is not initialized")
	}
	if executable != "" {
		resolved, err := filepath.EvalSymlinks(executable)
		if err != nil {
			return "", err
		}
		executable = resolved
	}
	return systemManager.Register(connection, executable, force)
}

func Bind(id string, pid int) error {
	if id == "" {
		return nil
	}
	if systemManager == nil {
		return errors.New("DNS manager is not initialized")
	}
	return systemManager.Bind(id, pid)
}

func Apply(id string, addresses, domains []string) error {
	if systemManager == nil {
		return errors.New("DNS manager is not initialized")
	}
	return systemManager.Apply(id, addresses, domains, 0)
}

func Release(id string) error {
	if id == "" {
		return nil
	}
	if systemManager == nil {
		return errors.New("DNS manager is not initialized")
	}
	return systemManager.Release(id)
}

// Recover retries retained restores and reclaims owners whose processes
// have gone; the service runs it periodically.
func Recover() error {
	if runtime.GOOS != "darwin" {
		return nil
	}
	if systemManager == nil {
		return errors.New("DNS manager is not initialized")
	}
	return systemManager.Recover()
}

// Shutdown releases every owner of this service process.
func Shutdown() error {
	if systemManager == nil {
		if runtime.GOOS == "darwin" {
			return errors.New("DNS manager unavailable; recovery cannot be confirmed")
		}
		return nil
	}
	return systemManager.ReleaseSession()
}

// HandleHook must run at the very start of main, before flags, logging or
// daemon setup. It never falls through on error. OpenVPN runs it as
// "<service> dns-hook up|down <launch-token> [OpenVPN arguments...]"; OpenVPN
// appends device, MTU and address arguments to route-pre-down, which are
// neither needed nor evaluated. Its parent process is that OpenVPN.
func HandleHook(args, environment []string) (handled bool, err error) {
	if len(args) == 0 || args[0] != hookCommand {
		return false, nil
	}
	if runtime.GOOS != "darwin" || len(args) < 3 || !validToken(args[2]) || (args[1] != "up" && args[1] != "down") {
		return true, errors.New("invalid DNS hook invocation")
	}
	m, err := nativeManager()
	if err != nil {
		return true, err
	}
	if args[1] == "down" {
		return true, m.Deactivate(args[2], os.Getppid())
	}
	addresses, domains, err := ParseOptions(environment)
	if err != nil {
		return true, err
	}
	if err := m.Apply(args[2], addresses, domains, os.Getppid()); err != nil {
		return true, fmt.Errorf("apply VPN DNS: %w", err)
	}
	return true, nil
}

// Hooks ties DNS ownership to OpenVPN launches of the tunnel manager: one
// owner (random launch token) per OpenVPN process.
type Hooks struct{}

// Prepare registers a launch of the OpenVPN binary at openvpn and returns its
// token and the OpenVPN options that run this executable as the DNS hook.
// They follow the service's --script-security 1, which they raise to 2.
func (Hooks) Prepare(openvpn string) (string, []string, error) {
	openvpn, err := filepath.Abs(openvpn)
	if err != nil {
		return "", nil, err
	}
	self, err := os.Executable()
	if err != nil {
		return "", nil, err
	}
	if self, err = filepath.EvalSymlinks(self); err != nil {
		return "", nil, err
	}
	id, err := Register("", openvpn, false)
	if err != nil {
		return "", nil, fmt.Errorf("register DNS owner: %w", err)
	}
	up, err := HookCommand(self, "up", id)
	if err != nil {
		return "", nil, errors.Join(err, Release(id))
	}
	down, err := HookCommand(self, "down", id)
	if err != nil {
		return "", nil, errors.Join(err, Release(id))
	}
	return id, []string{
		"--script-security", "2",
		// OpenVPN 2.7 would otherwise run its own DNS script as well.
		"--dns-updown", "disable",
		"--route-up", up,
		"--route-pre-down", down,
	}, nil
}

// Started records the OpenVPN process identity. On error the caller must stop
// that process: an untracked VPN must not keep running.
func (Hooks) Started(id string, pid int) error {
	if err := Bind(id, pid); err != nil {
		return fmt.Errorf("record OpenVPN process for DNS: %w", err)
	}
	return nil
}

// Exited retires the launch after its OpenVPN process has exited and restores
// the DNS values it owned. A failed restore stays in the journal for Recover.
func (Hooks) Exited(id string) error {
	if err := Release(id); err != nil {
		return fmt.Errorf("DNS restore incomplete; journal retained for retry: %w", err)
	}
	return nil
}
