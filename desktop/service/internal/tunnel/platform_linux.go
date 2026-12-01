package tunnel

// Linux is used for integration tests (Docker) until the Linux client exists.

func defaultRunDir() string  { return "/run/fabriclink" }
func defaultOpenVPN() string { return "/usr/sbin/openvpn" }

// platformArgs: no scripts at all.
func platformArgs() []string { return []string{"--script-security", "1"} }
