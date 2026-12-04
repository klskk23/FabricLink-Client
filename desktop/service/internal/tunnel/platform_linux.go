package tunnel

import (
	"os"
	"strings"
)

// Linux is used for integration tests (Docker) until the Linux client exists.

func defaultRunDir() string  { return "/run/fabriclink" }
func defaultOpenVPN() string { return "/usr/sbin/openvpn" }

// platformArgs: no scripts at all.
func platformArgs() []string { return []string{"--script-security", "1"} }

// hostIPv6Enabled: IPv6 is built in and not disabled for new interfaces
// (the tunnel) or all of them.
func hostIPv6Enabled() bool {
	for _, c := range []string{"all", "default"} {
		b, err := os.ReadFile("/proc/sys/net/ipv6/conf/" + c + "/disable_ipv6")
		if err != nil || strings.TrimSpace(string(b)) != "0" {
			return false
		}
	}
	return true
}
