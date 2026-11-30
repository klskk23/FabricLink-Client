package tunnel

import (
	"fmt"
	"os"
	"os/exec"
	"strings"
	"sync/atomic"

	"golang.org/x/sys/windows"
)

var seq atomic.Int64

func runDir() string { return `C:\ProgramData\FabricLink\run` }

func openvpnPath() string {
	if p := os.Getenv("FABRICLINK_OPENVPN"); p != "" {
		return p
	}
	return `C:\Program Files\OpenVPN\bin\openvpn.exe`
}

// command starts openvpn with a named exit event (--service) so it can shut down
// gracefully and remove its routes; scripts are disabled outright.
func command(profile, creds string, noDCO bool) (*exec.Cmd, func() error, error) {
	name := fmt.Sprintf("fabriclink_exit_%d_%d", os.Getpid(), seq.Add(1))
	ev, err := windows.CreateEvent(nil, 1, 0, windows.StringToUTF16Ptr(name))
	if err != nil {
		return nil, nil, err
	}
	args := []string{"--config", profile, "--auth-user-pass", creds,
		"--script-security", "1", "--verb", "4", "--service", name, "0"}
	if noDCO {
		args = append(args, "--disable-dco")
	}
	cmd := exec.Command(openvpnPath(), args...)
	stop := func() error { return windows.SetEvent(ev) }
	return cmd, stop, nil
}

func dcoLine(l string) bool {
	return strings.Contains(l, "ovpn-dco") && !strings.Contains(l, "N/A") || strings.Contains(l, "DCO version: ") && !strings.Contains(l, "N/A")
}
