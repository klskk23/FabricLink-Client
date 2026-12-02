package usage

import (
	"fmt"
	"strings"

	"golang.org/x/sys/windows"
	"golang.org/x/sys/windows/registry"
)

// SystemID is the Windows MachineGuid (stable across FabricLink reinstalls).
func SystemID() string {
	k, err := registry.OpenKey(registry.LOCAL_MACHINE, `SOFTWARE\Microsoft\Cryptography`, registry.QUERY_VALUE|registry.WOW64_64KEY)
	if err != nil {
		return ""
	}
	defer k.Close()
	v, _, err := k.GetStringValue("MachineGuid")
	if err != nil {
		return ""
	}
	return strings.ToLower(strings.TrimSpace(v))
}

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
