package tunnel

func defaultRunDir() string  { return "/var/run/fabriclink" }
func defaultOpenVPN() string { return "/Library/Application Support/FabricLink/openvpn/openvpn" }

// platformArgs: no scripts. DNS handling on macOS is added with the package (S4).
func platformArgs() []string { return []string{"--script-security", "1"} }
