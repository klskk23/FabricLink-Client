package profile

import "strings"

// denied lists directives that can execute programs, expose control
// interfaces, or read/write arbitrary local paths. A profile containing any
// of them is never stored or handed to clients. script-security is not
// denied: on its own it runs nothing, and the desktop service forces its own
// level after --config. Keep in sync with the server's copy (fabriclink-server internal/ovpn) and the bundled
// OpenVPN version (release checklist).
var denied = map[string]string{
	"up": "runs a program", "down": "runs a program", "route-up": "runs a program",
	"route-pre-down": "runs a program", "ipchange": "runs a program", "client-connect": "runs a program",
	"client-disconnect": "runs a program", "learn-address": "runs a program", "tls-verify": "runs a program",
	"auth-user-pass-verify": "runs a program", "plugin": "loads a shared library", "dns-updown": "runs a program",
	"management": "opens a control interface", "management-client": "opens a control interface",
	"management-hold": "control interface", "management-query-passwords": "control interface",
	"config": "reads a local file", "cd": "changes directory", "chroot": "changes root",
	"log": "writes a local file", "log-append": "writes a local file", "writepid": "writes a local file",
	"status": "writes a local file", "tmp-dir": "local path", "daemon": "detaches the process",
	"tls-export-cert": "writes a local file",
}

// fileArg lists directives that are only allowed in inline (<name>...</name>) form.
var fileArg = map[string]bool{"ca": true, "cert": true, "key": true, "tls-auth": true, "tls-crypt": true,
	"tls-crypt-v2": true, "dh": true, "pkcs12": true, "extra-certs": true, "secret": true, "crl-verify": true}

// Violation is one denied line of a profile.
type Violation struct {
	Line      int    `json:"line"`
	Directive string `json:"directive"`
	Reason    string `json:"reason"`
}

func (v Violation) String() string {
	return "line " + itoa(v.Line) + ": " + v.Directive + " (" + v.Reason + ")"
}

// Check returns every denied directive in content. Inline data blocks
// (<ca>, <tls-crypt>, ...) are skipped; <connection> blocks contain
// directives and are checked like the top level.
func Check(content string) []Violation {
	var out []Violation
	inline := ""
	for i, raw := range strings.Split(content, "\n") {
		line := strings.TrimSpace(strings.TrimRight(raw, "\r"))
		n := i + 1
		if inline != "" {
			if strings.EqualFold(line, "</"+inline+">") {
				inline = ""
			}
			continue
		}
		if line == "" || line[0] == '#' || line[0] == ';' {
			continue
		}
		if strings.HasPrefix(line, "<") && strings.HasSuffix(line, ">") {
			tag := strings.ToLower(strings.Trim(line, "<>/ "))
			if tag != "connection" && !strings.HasPrefix(line, "</") {
				inline = tag
			}
			continue
		}
		f := strings.Fields(line)
		name := strings.TrimPrefix(strings.ToLower(f[0]), "--")
		switch {
		case denied[name] != "":
			out = append(out, Violation{n, name, denied[name]})
		case fileArg[name] && len(f) > 1 && !(name == "tls-auth" && len(f) == 2 && (f[1] == "0" || f[1] == "1")):
			out = append(out, Violation{n, name, "references a local file; only inline form is allowed"})
		case name == "auth-user-pass" && len(f) > 1:
			out = append(out, Violation{n, name, "references a local credentials file"})
		}
	}
	return out
}

func itoa(n int) string {
	if n == 0 {
		return "0"
	}
	var b [20]byte
	i := len(b)
	for n > 0 {
		i--
		b[i] = byte('0' + n%10)
		n /= 10
	}
	return string(b[i:])
}
