package tunnel

import (
	"os"
	"os/exec"
	"syscall"
)

func runDir() string { return "/var/run/fabriclink" }

func openvpnPath() string {
	if p := os.Getenv("FABRICLINK_OPENVPN"); p != "" {
		return p
	}
	return "/usr/local/libexec/fabriclink/openvpn"
}

// command forces script-security 2 and installs the service's own DNS hooks
// after --config, so profile values cannot override them.
func command(profile, creds string, _ bool) (*exec.Cmd, func() error, error) {
	self, err := os.Executable()
	if err != nil {
		return nil, nil, err
	}
	cmd := exec.Command(openvpnPath(), "--config", profile, "--auth-user-pass", creds,
		"--script-security", "2",
		"--route-up", self+" dns-hook up",
		"--route-pre-down", self+" dns-hook down",
		"--verb", "3")
	stop := func() error { return cmd.Process.Signal(syscall.SIGTERM) }
	return cmd, stop, nil
}

func dcoLine(string) bool { return false }
