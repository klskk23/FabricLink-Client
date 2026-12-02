package usage

import (
	"bufio"
	"os"
	"strings"
)

// SystemID is /etc/machine-id.
func SystemID() string {
	b, err := os.ReadFile("/etc/machine-id")
	if err != nil {
		return ""
	}
	return strings.TrimSpace(string(b))
}

// StateDir keeps the device credentials.
func StateDir() string { return "/var/lib/fabriclink" }

// Platform names this system for the server.
const Platform = "linux"

// OSVersion is PRETTY_NAME from os-release.
func OSVersion() string {
	f, err := os.Open("/etc/os-release")
	if err != nil {
		return ""
	}
	defer f.Close()
	sc := bufio.NewScanner(f)
	for sc.Scan() {
		if v, ok := strings.CutPrefix(sc.Text(), "PRETTY_NAME="); ok {
			return strings.Trim(v, `"`)
		}
	}
	return ""
}
