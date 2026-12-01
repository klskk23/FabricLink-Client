package dnsmac

import (
	"errors"
	"fmt"
	"net"
	"sort"
	"strconv"
	"strings"
)

func validateOptions(addresses, domains []string) error {
	if len(addresses) > 32 || len(domains) > 64 {
		return errors.New("too many VPN DNS options")
	}
	for _, address := range addresses {
		if net.ParseIP(address) == nil {
			return fmt.Errorf("invalid DNS server address %q", address)
		}
	}
	for _, domain := range domains {
		if len(domain) == 0 || len(domain) > 253 {
			return errors.New("invalid DNS search domain length")
		}
		for _, char := range domain {
			if !(char >= 'a' && char <= 'z' || char >= 'A' && char <= 'Z' || char >= '0' && char <= '9' || char == '-' || char == '_' || char == '.') {
				return errors.New("invalid DNS search domain")
			}
		}
	}
	return nil
}

// ParseOptions accepts only the documented OpenVPN environment fields; it does
// not execute pushed values or interpolate them into command strings.
func ParseOptions(environment []string) (addresses, domains []string, err error) {
	options := map[int]string{}
	for _, entry := range environment {
		name, value, ok := strings.Cut(entry, "=")
		if !ok || !strings.HasPrefix(name, "foreign_option_") {
			continue
		}
		index, e := strconv.Atoi(strings.TrimPrefix(name, "foreign_option_"))
		if e != nil || index < 1 || index > 1024 {
			continue
		}
		options[index] = value
	}
	indices := make([]int, 0, len(options))
	for index := range options {
		indices = append(indices, index)
	}
	sort.Ints(indices)
	for _, index := range indices {
		fields := strings.Fields(options[index])
		if len(fields) < 2 || fields[0] != "dhcp-option" {
			continue
		}
		switch fields[1] {
		case "DNS", "DNS6":
			if len(fields) != 3 {
				return nil, nil, errors.New("invalid pushed DNS option")
			}
			addresses = append(addresses, fields[2])
		case "DOMAIN-SEARCH":
			if len(fields) != 3 {
				return nil, nil, errors.New("invalid pushed search domain")
			}
			domains = append(domains, fields[2])
		}
	}
	err = validateOptions(addresses, domains)
	return
}

func validToken(value string) bool {
	if len(value) != 32 {
		return false
	}
	for _, char := range value {
		if !(char >= '0' && char <= '9' || char >= 'a' && char <= 'f') {
			return false
		}
	}
	return true
}

// HookCommand is the OpenVPN --route-up/--route-pre-down command for a launch:
// the quoted service executable, the hook subcommand and an opaque validated
// token. OpenVPN splits it into argv itself (no shell is involved); OpenVPN's
// extra script arguments and untrusted environment are never evaluated.
func HookCommand(executable, action, id string) (string, error) {
	if !strings.HasPrefix(executable, "/") || len(executable) > 200 || !validToken(id) || (action != "up" && action != "down") {
		return "", errors.New("invalid DNS hook arguments")
	}
	for _, char := range executable {
		// OpenVPN's single-quoted parameters end at the next quote and take
		// everything else literally.
		if char == '\'' || char < 0x20 || char == 0x7f {
			return "", errors.New("invalid DNS hook executable path")
		}
	}
	return "'" + executable + "' " + hookCommand + " " + action + " " + id, nil
}
