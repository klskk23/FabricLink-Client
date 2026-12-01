package dnsmac

import (
	"errors"
	"reflect"
	"strings"
	"testing"
)

func TestParseScutilArraysAndMissingKeys(t *testing.T) {
	for _, tc := range []struct {
		output string
		wanted Value
	}{
		{"No such key", Value{}},
		{"<dictionary> {\n}", Value{Dictionary: true}},
		{"<dictionary> {\n  SearchDomains : <array> {\n  }\n}", Value{Present: true, Values: []string{}, Dictionary: true}},
		{"<dictionary> {\n ServerAddresses : <array> {\n 0 : 2001:db8::53\n }\n SearchDomains : <array> {\n 0 : corp.example\n 1 : secondary.example\n }\n}", array([]string{"corp.example", "secondary.example"})},
	} {
		got, err := parseProperty(tc.output, "SearchDomains")
		must(t, err)
		if !reflect.DeepEqual(got, tc.wanted) {
			t.Fatalf("got %#v want %#v", got, tc.wanted)
		}
	}
	if _, err := parseProperty("permission denied", "SearchDomains"); err == nil {
		t.Fatal("command error parsed as absent DNS")
	}
}

func TestScutilPropertyWritesPreserveOtherFieldsAndSeparateNamespaces(t *testing.T) {
	var inputs []string
	b := commandBackend{run: func(executable, input string, args ...string) (string, error) {
		if executable != "/usr/sbin/scutil" {
			t.Fatal(executable)
		}
		inputs = append(inputs, input)
		if strings.Contains(input, "show ") {
			return "<dictionary> {\n ServerAddresses : <array> {\n 0 : 192.0.2.53\n }\n SearchDomains : <array> {\n 0 : local.example\n }\n}", nil
		}
		return "", nil
	}}
	must(t, b.Write(search("Setup"), array([]string{"local.example"}), array([]string{"corp.example"})))
	input := inputs[len(inputs)-1]
	if !strings.Contains(input, "get Setup:/Network/Service/primary/DNS") || strings.Contains(input, "State:") || strings.Contains(input, "d.remove ServerAddresses") {
		t.Fatalf("property edit changed unrelated dictionary: %s", input)
	}
	if !strings.Contains(input, `d.add SearchDomains * "corp.example"`) {
		t.Fatal(input)
	}
}

func TestNativeCommandFailuresDoNotMeanEmptyDNS(t *testing.T) {
	b := commandBackend{run: func(string, string, ...string) (string, error) { return "", errors.New("denied") }}
	if _, err := b.Read(manual("Wi-Fi")); err == nil {
		t.Fatal("manual DNS read error swallowed")
	}
	if _, err := b.Read(search("Setup")); err == nil {
		t.Fatal("scutil read error swallowed")
	}
	if err := b.Write(manual("Wi-Fi"), Value{}, Value{}); err == nil {
		t.Fatal("manual restore error swallowed")
	}
}

func TestScutilWriteCASDetectsExternalDictionaryCreation(t *testing.T) {
	calls := 0
	b := commandBackend{run: func(executable, input string, args ...string) (string, error) {
		calls++
		if executable != "/usr/sbin/scutil" || input != "open\nshow "+search("Setup").Key+"\nquit\n" {
			t.Fatal("mutation issued after external dictionary creation")
		}
		return "<dictionary> {\n}\n", nil
	}}
	if err := b.Write(search("Setup"), Value{}, Value{}); !errors.Is(err, errNotWritten) {
		t.Fatalf("external empty dictionary ignored by CAS: %v", err)
	}
	if calls != 1 {
		t.Fatalf("unexpected native calls: %d", calls)
	}
}

func TestDHCPManualDNSRestoreUsesSeparateArgv(t *testing.T) {
	var got []string
	b := commandBackend{run: func(executable, input string, args ...string) (string, error) {
		got = args
		if args[0] == "-getdnsservers" {
			return "There aren't any DNS Servers set on Wi-Fi.", nil
		}
		return "", nil
	}}
	must(t, b.Write(manual("USB Ethernet Adapter"), Value{}, Value{}))
	if !reflect.DeepEqual(got, []string{"-setdnsservers", "USB Ethernet Adapter", "Empty"}) {
		t.Fatal(got)
	}
	if err := b.Write(manual("Wi-Fi"), Value{}, array([]string{"8.8.8.8\nrm bad"})); err == nil {
		t.Fatal("invalid saved DNS accepted")
	}
}

func TestOptionsAndHookCommandsRejectInjectedInput(t *testing.T) {
	addresses, domains, err := ParseOptions([]string{"foreign_option_10=dhcp-option DNS 2001:db8::53", "foreign_option_2=dhcp-option DNS 192.0.2.53", "foreign_option_3=dhcp-option DOMAIN-SEARCH corp.example"})
	must(t, err)
	if !reflect.DeepEqual(addresses, []string{"192.0.2.53", "2001:db8::53"}) || !reflect.DeepEqual(domains, []string{"corp.example"}) {
		t.Fatalf("incorrect options: %v %v", addresses, domains)
	}
	for _, option := range []string{"dhcp-option DNS $(touch /tmp/bad)", "dhcp-option DOMAIN-SEARCH x\nquit", "dhcp-option DNS invalid"} {
		if _, _, err := ParseOptions([]string{"foreign_option_1=" + option}); err == nil {
			t.Fatalf("accepted %s", option)
		}
	}
	id := strings.Repeat("a", 32)
	command, err := HookCommand("/Library/FabricLink/fabriclink-service", "up", id)
	must(t, err)
	if command != "'/Library/FabricLink/fabriclink-service' dns-hook up "+id {
		t.Fatal(command)
	}
	if _, err := HookCommand("/app/service", "up", id+";id"); err == nil {
		t.Fatal("token injection accepted")
	}
	for _, executable := range []string{"/app/it's/service", "/app/ser\nvice", "relative/service"} {
		if _, err := HookCommand(executable, "down", id); err == nil {
			t.Fatalf("unsafe executable path accepted: %q", executable)
		}
	}
	if handled, err := HandleHook([]string{"dns-hook", "bad"}, nil); !handled || err == nil {
		t.Fatal("invalid hook fell through into daemon")
	}
	if handled, _ := HandleHook([]string{"serve"}, nil); handled {
		t.Fatal("non-hook command handled as hook")
	}
}
