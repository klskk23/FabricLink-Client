package tunnel

import (
	"fmt"
	"strings"
)

// denied mirrors the server-side denylist draft: directives that run programs,
// open control interfaces or touch local paths. script-security is allowed in
// profiles; the service always forces its own level after --config.
var denied = map[string]bool{
	"up": true, "down": true, "route-up": true, "route-pre-down": true, "ipchange": true,
	"client-connect": true, "client-disconnect": true, "learn-address": true, "tls-verify": true,
	"auth-user-pass-verify": true, "plugin": true, "management": true, "management-client": true,
	"management-hold": true, "management-query-passwords": true, "config": true, "cd": true,
	"chroot": true, "log": true, "log-append": true, "writepid": true, "status": true,
	"tmp-dir": true, "daemon": true, "tls-export-cert": true, "dns-updown": true, "service": true,
}

var fileArg = map[string]bool{"ca": true, "cert": true, "key": true, "tls-auth": true, "tls-crypt": true,
	"tls-crypt-v2": true, "dh": true, "pkcs12": true, "extra-certs": true, "secret": true, "crl-verify": true}

// CheckProfile returns an error naming the first denied directive.
func CheckProfile(profile string) error {
	inline := ""
	for n, rawLine := range strings.Split(profile, "\n") {
		raw := strings.TrimSpace(rawLine)
		if inline != "" {
			if raw == "</"+inline+">" {
				inline = ""
			}
			continue
		}
		if raw == "" || raw[0] == '#' || raw[0] == ';' {
			continue
		}
		if strings.HasPrefix(raw, "<") && strings.HasSuffix(raw, ">") && !strings.HasPrefix(raw, "</") {
			inline = strings.Trim(raw, "<>")
			continue
		}
		f := strings.Fields(raw)
		name := strings.TrimPrefix(strings.ToLower(f[0]), "--")
		inlineTLSAuthDir := name == "tls-auth" && len(f) == 2 && (f[1] == "0" || f[1] == "1")
		if denied[name] || (fileArg[name] && len(f) > 1 && !inlineTLSAuthDir) || (name == "auth-user-pass" && len(f) > 1) {
			return fmt.Errorf("profile line %d: directive %q is not allowed", n+1, f[0])
		}
	}
	return nil
}
