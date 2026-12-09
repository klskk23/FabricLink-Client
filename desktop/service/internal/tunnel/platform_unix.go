//go:build darwin || linux

package tunnel

import (
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"syscall"
)

// ensureRunDir creates dir as a private directory of the service user and
// refuses one that is a symlink or owned by someone else.
func ensureRunDir(dir string) error {
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return err
	}
	fi, err := os.Lstat(dir)
	if err != nil {
		return err
	}
	if !fi.IsDir() {
		return fmt.Errorf("%s is not a directory", dir)
	}
	if st, ok := fi.Sys().(*syscall.Stat_t); ok && int(st.Uid) != os.Geteuid() {
		return fmt.Errorf("%s is owned by uid %d", dir, st.Uid)
	}
	return os.Chmod(dir, 0o700)
}

// newMgmtEndpoint uses a Unix socket inside the private run directory.
func newMgmtEndpoint(dir string, n int64) (*mgmtEndpoint, error) {
	path := filepath.Join(dir, fmt.Sprintf("mgmt-%d.sock", n))
	_ = os.Remove(path)
	return &mgmtEndpoint{
		args:    []string{"--management", path, "unix"},
		network: "unix", addr: path,
		cleanup: func() { _ = os.Remove(path) },
	}, nil
}

func newCommand(bin string, args []string) (*exec.Cmd, func(*exec.Cmd) error, func(), error) {
	cmd := exec.Command(bin, args...)
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	return cmd, func(c *exec.Cmd) error { return c.Process.Signal(syscall.SIGTERM) }, func() {}, nil
}

// createTAP: TAP-Windows6 adapters exist only on Windows.
func createTAP(string) error { return errors.New("TAP-Windows6 adapters exist only on Windows") }
