package usage

import (
	"bufio"
	"os"
	"strings"
)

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
