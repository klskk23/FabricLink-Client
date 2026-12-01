package dnsmac

import (
	"errors"
	"fmt"
	"net"
	"strconv"
	"strings"
)

// Commands are injectable so parser and native-command tests cannot touch host
// DNS, including when these tests run on a Mac.
type commandBackend struct {
	run func(string, string, ...string) (string, error)
}

// Unlike a native-command failure, this error proves the command was never
// issued. Callers must not compensate unrelated changes after this result.
var errNotWritten = errors.New("DNS command was not issued")

func scutilString(value string) (string, error) {
	if strings.ContainsAny(value, "\x00\r\n") {
		return "", errors.New("invalid scutil string")
	}
	return `"` + strings.NewReplacer(`\`, `\\`, `"`, `\"`).Replace(value) + `"`, nil
}

func safeService(value string) bool {
	if len(value) == 0 || len(value) > 128 {
		return false
	}
	for _, char := range value {
		if !(char >= 'a' && char <= 'z' || char >= 'A' && char <= 'Z' || char >= '0' && char <= '9' || char == '-' || char == '_') {
			return false
		}
	}
	return true
}

func validTarget(t Target) bool {
	if t.Kind == "manual" {
		return t.Property == "" && len(t.Key) > 0 && len(t.Key) < 1024 && !strings.ContainsAny(t.Key, "\x00\r\n")
	}
	if t.Kind != "scutil" {
		return false
	}
	if t.Property != "ServerAddresses" && t.Property != "SearchDomains" && t.Property != "SupplementalMatchDomains" {
		return false
	}
	key := strings.TrimPrefix(strings.TrimPrefix(t.Key, "State:"), "Setup:")
	if key == t.Key || !strings.HasPrefix(key, "/Network/Service/") || !strings.HasSuffix(key, "/DNS") {
		return false
	}
	return safeService(strings.TrimSuffix(strings.TrimPrefix(key, "/Network/Service/"), "/DNS"))
}

func (b commandBackend) scutil(input string) (string, error) {
	out, err := b.run("/usr/sbin/scutil", "open\n"+input+"quit\n")
	if err != nil {
		return "", err
	}
	return strings.TrimSpace(out), nil
}

func parseProperty(output, property string) (Value, error) {
	if strings.TrimSpace(output) == "No such key" {
		return Value{}, nil
	}
	lines := strings.Split(strings.TrimSpace(output), "\n")
	if len(lines) < 2 || strings.TrimSpace(lines[0]) != "<dictionary> {" {
		return Value{}, fmt.Errorf("unexpected scutil dictionary: %q", output)
	}
	value := Value{Dictionary: true}
	for i, line := range lines[1:] {
		name, text, ok := strings.Cut(strings.TrimSpace(line), " : ")
		if !ok || name != property {
			continue
		}
		if text != "<array> {" {
			return Value{}, fmt.Errorf("DNS property %s is not an array", property)
		}
		value.Present, value.Values = true, []string{}
		for _, item := range lines[i+2:] {
			item = strings.TrimSpace(item)
			if item == "}" {
				return value, nil
			}
			index, entry, ok := strings.Cut(item, " :")
			if _, err := strconv.Atoi(index); !ok || err != nil {
				return Value{}, errors.New("invalid DNS array")
			}
			value.Values = append(value.Values, strings.TrimPrefix(entry, " "))
		}
		return Value{}, errors.New("unterminated DNS array")
	}
	return value, nil
}

func (b commandBackend) Read(target Target) (Value, error) {
	if !validTarget(target) {
		return Value{}, errors.New("invalid DNS journal target")
	}
	if target.Kind == "manual" {
		out, err := b.run("/usr/sbin/networksetup", "", "-getdnsservers", target.Key)
		if err != nil {
			return Value{}, err
		}
		out = strings.TrimSpace(out)
		if strings.HasPrefix(out, "There aren't any DNS Servers set on ") {
			return Value{}, nil
		}
		addresses := strings.Fields(out)
		if len(addresses) == 0 {
			return Value{}, errors.New("empty networksetup response")
		}
		for _, address := range addresses {
			if net.ParseIP(address) == nil {
				return Value{}, fmt.Errorf("invalid networksetup response: %q", out)
			}
		}
		return array(addresses), nil
	}
	out, err := b.scutil("show " + target.Key + "\n")
	if err != nil {
		return Value{}, err
	}
	return parseProperty(out, target.Property)
}

func (b commandBackend) Write(target Target, expected, value Value) (err error) {
	issued := false
	defer func() {
		if err != nil && !issued {
			err = errors.Join(errNotWritten, err)
		}
	}()
	if !validTarget(target) {
		return errors.New("invalid DNS journal target")
	}
	current, err := b.Read(target)
	if err != nil {
		return err
	}
	if !equal(current, expected) || (target.Kind == "scutil" && current.Dictionary != expected.Dictionary) {
		return errors.New("DNS value changed before mutation; recovery will preserve it")
	}
	if target.Kind == "manual" {
		args := []string{"-setdnsservers", target.Key}
		if value.Present {
			if len(value.Values) == 0 {
				return errors.New("empty manual DNS array")
			}
			for _, address := range value.Values {
				if net.ParseIP(address) == nil {
					return errors.New("invalid manual DNS address in journal")
				}
			}
			args = append(args, value.Values...)
		} else {
			args = append(args, "Empty")
		}
		issued = true
		_, err := b.run("/usr/sbin/networksetup", "", args...)
		return err
	}
	input := "d.init\n"
	if current.Dictionary {
		input += "get " + target.Key + "\n"
	}
	if current.Present {
		input += "d.remove " + target.Property + "\n"
	}
	if value.Present {
		input += "d.add " + target.Property + " *"
		for _, entry := range value.Values {
			quoted, err := scutilString(entry)
			if err != nil {
				return err
			}
			input += " " + quoted
		}
		input += "\n"
	}
	input += "set " + target.Key + "\n"
	issued = true
	out, err := b.scutil(input)
	if err != nil {
		return err
	}
	if out != "" {
		return fmt.Errorf("scutil mutation failed: %s", out)
	}
	if !value.Present && !value.Dictionary {
		// An originally absent dictionary is removed only when it has no
		// remaining fields; another VPN's or the user's added fields survive.
		out, err = b.scutil("show " + target.Key + "\n")
		if err != nil {
			return err
		}
		if strings.Join(strings.Fields(out), " ") == "<dictionary> { }" {
			out, err = b.scutil("remove " + target.Key + "\n")
			if err != nil {
				return err
			}
			if out != "" {
				return fmt.Errorf("scutil remove failed: %s", out)
			}
		}
	}
	return nil
}

func (b commandBackend) PrimaryService() (string, error) {
	out, err := b.scutil("show State:/Network/Global/IPv4\n")
	if err != nil {
		return "", err
	}
	if strings.TrimSpace(out) == "No such key" {
		return "", nil
	}
	for _, line := range strings.Split(out, "\n") {
		name, value, ok := strings.Cut(strings.TrimSpace(line), " : ")
		if ok && name == "PrimaryService" {
			if !safeService(value) {
				return "", errors.New("invalid primary service ID")
			}
			return value, nil
		}
	}
	return "", nil
}

func (b commandBackend) NetworkServices() ([]string, error) {
	out, err := b.run("/usr/sbin/networksetup", "", "-listallnetworkservices")
	if err != nil {
		return nil, err
	}
	var services []string
	for _, line := range strings.Split(strings.TrimSpace(out), "\n") {
		if strings.Contains(line, "asterisk") || strings.HasPrefix(line, "*") || strings.TrimSpace(line) == "" {
			continue
		}
		services = append(services, line)
	}
	return services, nil
}

func (b commandBackend) Flush() error {
	_, first := b.run("/usr/bin/dscacheutil", "", "-flushcache")
	_, second := b.run("/usr/bin/killall", "", "-HUP", "mDNSResponder")
	return errors.Join(first, second)
}
