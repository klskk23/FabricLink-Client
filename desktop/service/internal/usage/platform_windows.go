package usage

import (
	"fmt"

	"golang.org/x/sys/windows"
)

// StateDir keeps the device credentials.
func StateDir() string { return `C:\ProgramData\FabricLink\state` }

// Platform names this system for the server.
const Platform = "windows"

// OSVersion is "11 (26100)" or "10 (19045)".
func OSVersion() string {
	v := windows.RtlGetVersion()
	name := "10"
	if v.MajorVersion == 10 && v.BuildNumber >= 22000 {
		name = "11"
	} else if v.MajorVersion != 10 {
		name = fmt.Sprintf("%d.%d", v.MajorVersion, v.MinorVersion)
	}
	return fmt.Sprintf("%s (%d)", name, v.BuildNumber)
}
