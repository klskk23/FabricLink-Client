package usage

import (
	"os/exec"
	"strings"
)

// StateDir keeps the device credentials; removed by the uninstaller with the
// rest of /Library/FabricLink.
func StateDir() string { return "/Library/FabricLink/state" }

// Platform names this system for the server.
const Platform = "macos"

// OSVersion is the product version, e.g. "15.2".
func OSVersion() string {
	out, err := exec.Command("/usr/bin/sw_vers", "-productVersion").Output()
	if err != nil {
		return ""
	}
	return strings.TrimSpace(string(out))
}
