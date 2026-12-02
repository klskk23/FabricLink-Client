package usage

import (
	"os/exec"
	"regexp"
	"strings"
)

var platformUUID = regexp.MustCompile(`"IOPlatformUUID" = "([0-9A-Fa-f-]+)"`)

// SystemID is the Mac's hardware UUID (stable across reinstalls).
func SystemID() string {
	out, err := exec.Command("/usr/sbin/ioreg", "-rd1", "-c", "IOPlatformExpertDevice").Output()
	if err != nil {
		return ""
	}
	if m := platformUUID.FindSubmatch(out); m != nil {
		return strings.ToLower(string(m[1]))
	}
	return ""
}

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
