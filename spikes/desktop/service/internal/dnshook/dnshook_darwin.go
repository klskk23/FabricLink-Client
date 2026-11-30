// Package dnshook applies tunnel DNS on macOS from OpenVPN's route-up /
// route-pre-down environment, overriding the primary service's DNS in the
// dynamic store and restoring it afterwards.
package dnshook

import (
	"bytes"
	"fmt"
	"os"
	"os/exec"
	"regexp"
	"sort"
	"strings"
)

const backupKey = "State:/Network/FabricLink/DNSBackup"

func scutil(script string) (string, error) {
	cmd := exec.Command("/usr/sbin/scutil")
	cmd.Stdin = strings.NewReader(script)
	var out bytes.Buffer
	cmd.Stdout, cmd.Stderr = &out, &out
	err := cmd.Run()
	return out.String(), err
}

func primaryService() (string, error) {
	out, err := scutil("show State:/Network/Global/IPv4\n")
	if err != nil {
		return "", err
	}
	m := regexp.MustCompile(`PrimaryService : (\S+)`).FindStringSubmatch(out)
	if m == nil {
		return "", fmt.Errorf("no primary service")
	}
	return m[1], nil
}

// pushedDNS collects `dhcp-option DNS x` from foreign_option_N in order.
func pushedDNS() []string {
	var keys []string
	for _, kv := range os.Environ() {
		if strings.HasPrefix(kv, "foreign_option_") {
			keys = append(keys, kv)
		}
	}
	sort.Strings(keys)
	var dns []string
	for _, kv := range keys {
		v := kv[strings.IndexByte(kv, '=')+1:]
		if f := strings.Fields(v); len(f) == 3 && f[0] == "dhcp-option" && f[1] == "DNS" {
			dns = append(dns, f[2])
		}
	}
	return dns
}

// Run executes `up` or `down`.
func Run(phase string) error {
	logf, _ := os.OpenFile("/var/log/fabriclink-dns.log", os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0o600)
	defer logf.Close()
	ps, err := primaryService()
	if err != nil {
		fmt.Fprintf(logf, "%s: %v\n", phase, err)
		return err
	}
	key := "State:/Network/Service/" + ps + "/DNS"
	var script string
	switch phase {
	case "up":
		dns := pushedDNS()
		if len(dns) == 0 {
			fmt.Fprintln(logf, "up: no pushed DNS")
			return nil
		}
		existing, _ := scutil("show " + key + "\n")
		had := !strings.Contains(existing, "No such key")
		script = "d.init\n"
		if had {
			script += "get " + key + "\nset " + backupKey + "\n"
		}
		script += "d.init\nd.add PrimaryService " + ps + "\nd.add HadDNS " + fmt.Sprint(had) + "\nset " + backupKey + "Meta\n"
		script += "d.init\nd.add ServerAddresses * " + strings.Join(dns, " ") + "\nd.add SearchOrder # 1\nset " + key + "\n"
		fmt.Fprintf(logf, "up: service %s dns %d servers (had=%v)\n", ps, len(dns), had)
	case "down":
		meta, _ := scutil("show " + backupKey + "Meta\n")
		if strings.Contains(meta, "No such key") {
			fmt.Fprintln(logf, "down: nothing to restore")
			return nil
		}
		m := regexp.MustCompile(`PrimaryService : (\S+)`).FindStringSubmatch(meta)
		if m != nil {
			key = "State:/Network/Service/" + m[1] + "/DNS"
		}
		if strings.Contains(meta, "HadDNS : true") {
			script = "get " + backupKey + "\nset " + key + "\nremove " + backupKey + "\n"
		} else {
			script = "remove " + key + "\n"
		}
		script += "remove " + backupKey + "Meta\n"
		fmt.Fprintf(logf, "down: restored %s\n", key)
	default:
		return fmt.Errorf("unknown phase %q", phase)
	}
	out, err := scutil(script)
	if err != nil || strings.TrimSpace(out) != "" {
		fmt.Fprintf(logf, "scutil: %v %s\n", err, out)
	}
	_ = exec.Command("/usr/bin/dscacheutil", "-flushcache").Run()
	_ = exec.Command("/usr/bin/killall", "-HUP", "mDNSResponder").Run()
	return err
}
