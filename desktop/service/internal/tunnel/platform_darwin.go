package tunnel

func defaultRunDir() string  { return "/var/run/fabriclink" }
func defaultOpenVPN() string { return "/Library/FabricLink/openvpn" }

// platformArgs: no scripts. The service's DNS hooks (internal/dnsmac, wired in
// cmd/fabriclink-service) raise this to 2 to run their route-up/route-pre-down
// commands; profiles cannot name scripts (internal/profile).
func platformArgs() []string { return []string{"--script-security", "1"} }

// hostIPv6Enabled: macOS always has IPv6 on utun; turning it off for a
// network service in Settings does not affect the tunnel.
func hostIPv6Enabled() bool { return true }
