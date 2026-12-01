//go:build !windows

package diag

import (
	"net"
	"os"
)

const resolvConf = "/etc/resolv.conf"

// systemDNSServers reads the resolvers the system currently uses. macOS keeps
// /etc/resolv.conf in step with its primary resolver; with systemd-resolved
// this is the local stub (127.0.0.53), which forwards per link.
var systemDNSServers = func() ([]net.IP, error) {
	data, err := os.ReadFile(resolvConf)
	if err != nil {
		return nil, err
	}
	return parseResolvConf(string(data)), nil
}
