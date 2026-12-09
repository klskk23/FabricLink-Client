package tunnel

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"fmt"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"sync/atomic"
	"syscall"
	"time"

	"golang.org/x/sys/windows"
	"golang.org/x/sys/windows/registry"
)

func defaultRunDir() string { return `C:\ProgramData\FabricLink\run` }

// defaultOpenVPN is the official OpenVPN installed by the FabricLink
// installer: the MSI records its location under HKLM\SOFTWARE\OpenVPN.
func defaultOpenVPN() string {
	k, err := registry.OpenKey(registry.LOCAL_MACHINE, `SOFTWARE\OpenVPN`, registry.QUERY_VALUE)
	if err == nil {
		defer k.Close()
		if p, _, err := k.GetStringValue("exe_path"); err == nil && p != "" {
			return p
		}
	}
	return filepath.Join(os.Getenv("ProgramFiles"), "OpenVPN", "bin", "openvpn.exe")
}

// createTAP adds a TAP-Windows6 adapter with OpenVPN's tapctl, next to
// openvpn.exe. It fails when the TAP-Windows6 driver is not installed.
func createTAP(openvpn string) error {
	ctx, cancel := context.WithTimeout(context.Background(), time.Minute)
	defer cancel()
	cmd := exec.CommandContext(ctx, filepath.Join(filepath.Dir(openvpn), "tapctl.exe"), "create", "--hwid", `root\tap0901`)
	cmd.SysProcAttr = &syscall.SysProcAttr{CreationFlags: windows.CREATE_NO_WINDOW}
	out, err := cmd.CombinedOutput()
	if err != nil {
		if msg := strings.TrimSpace(string(out)); msg != "" {
			return fmt.Errorf("tapctl: %w: %s", err, msg)
		}
		return fmt.Errorf("tapctl: %w", err)
	}
	return nil
}

// platformArgs: no scripts at all.
func platformArgs() []string { return []string{"--script-security", "1"} }

// hostIPv6Enabled: false when IPv6 is disabled on all non-tunnel interfaces
// (DisabledComponents bit 0x10, included in the common 0xFF), which also
// covers the VPN adapter: OpenVPN could not set its IPv6 address, and the
// local network has no IPv6 to leak through.
func hostIPv6Enabled() bool {
	k, err := registry.OpenKey(registry.LOCAL_MACHINE, `SYSTEM\CurrentControlSet\Services\Tcpip6\Parameters`, registry.QUERY_VALUE)
	if err != nil {
		return true
	}
	defer k.Close()
	v, _, err := k.GetIntegerValue("DisabledComponents")
	return err != nil || v&0x10 == 0
}

// runDirSDDL: SYSTEM and Administrators only, not inherited from ProgramData
// (which lets ordinary users read and create files).
const runDirSDDL = "O:SYG:SYD:P(A;OICI;FA;;;SY)(A;OICI;FA;;;BA)"

// ensureRunDir creates dir and resets its owner and DACL, also when someone
// created it beforehand.
func ensureRunDir(dir string) error {
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return err
	}
	sd, err := windows.SecurityDescriptorFromString(runDirSDDL)
	if err != nil {
		return err
	}
	owner, _, err := sd.Owner()
	if err != nil {
		return err
	}
	dacl, _, err := sd.DACL()
	if err != nil {
		return err
	}
	return windows.SetNamedSecurityInfo(dir, windows.SE_FILE_OBJECT,
		windows.OWNER_SECURITY_INFORMATION|windows.DACL_SECURITY_INFORMATION|windows.PROTECTED_DACL_SECURITY_INFORMATION,
		owner, nil, dacl, nil)
}

// newMgmtEndpoint: OpenVPN on Windows only offers TCP for the management
// interface, so it listens on loopback with a one-time password stored in the
// private run directory.
func newMgmtEndpoint(dir string, n int64) (*mgmtEndpoint, error) {
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return nil, err
	}
	port := l.Addr().(*net.TCPAddr).Port
	l.Close()
	b := make([]byte, 24)
	if _, err := rand.Read(b); err != nil {
		return nil, err
	}
	pw := hex.EncodeToString(b)
	pwFile := filepath.Join(dir, fmt.Sprintf("mgmt-%d.pw", n))
	if err := os.WriteFile(pwFile, []byte(pw+"\n"), 0o600); err != nil {
		return nil, err
	}
	return &mgmtEndpoint{
		args:    []string{"--management", "127.0.0.1", strconv.Itoa(port), pwFile},
		network: "tcp", addr: "127.0.0.1:" + strconv.Itoa(port), password: pw,
		cleanup: func() { _ = os.Remove(pwFile) },
	}, nil
}

var eventSeq atomic.Int64

// newCommand adds a named exit event (--service) so OpenVPN can also be stopped
// gracefully without the management interface, and hides its console.
func newCommand(bin string, args []string) (*exec.Cmd, func(*exec.Cmd) error, func(), error) {
	name := fmt.Sprintf("fabriclink_exit_%d_%d", os.Getpid(), eventSeq.Add(1))
	ev, err := windows.CreateEvent(nil, 1, 0, windows.StringToUTF16Ptr(name))
	if err != nil {
		return nil, nil, nil, err
	}
	cmd := exec.Command(bin, append(args, "--service", name, "0")...)
	cmd.SysProcAttr = &syscall.SysProcAttr{CreationFlags: windows.CREATE_NO_WINDOW}
	return cmd, func(*exec.Cmd) error { return windows.SetEvent(ev) }, func() { windows.CloseHandle(ev) }, nil
}
