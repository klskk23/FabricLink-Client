package dnsmac

import (
	"encoding/json"
	"errors"
	"path/filepath"
	"strings"
	"testing"
)

func TestPublicationRequiresBothNewGenerationAndRequestedServiceValue(t *testing.T) {
	key := "Setup:/Network/Service/primary/DNS"
	p := Publication{Generation: "41d0000000000000", Server: Target{Kind: "scutil", Key: key, Property: "ServerAddresses"}, Wanted: array([]string{"10.0.0.53"})}
	for _, tc := range []struct {
		name, generation string
		value            Value
		expected         bool
	}{
		{"preexisting-dynamic-value", p.Generation, p.Wanted, false},
		{"unrelated-publication", "41d0000000000001", array([]string{"192.0.2.53"}), false},
		{"subsecond-target-publication", "41d0000000000001", p.Wanted, true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			if (publicationSnapshot{Generation: tc.generation, Servers: map[string]Value{key: tc.value}}).contains(p) != tc.expected {
				t.Fatal("incorrect publication decision")
			}
		})
	}
}

func TestNativePublicationWaitDoesNotAcceptOldMatchingDNS(t *testing.T) {
	key := "Setup:/Network/Service/primary/DNS"
	p := Publication{Generation: "41d0000000000000", Server: Target{Kind: "scutil", Key: key, Property: "ServerAddresses"}, Wanted: array([]string{"10.0.0.53"})}
	reads := 0
	b := commandBackend{run: func(executable, input string, args ...string) (string, error) {
		if filepath.Base(executable) != "fabriclink-dns-snapshot" || input != "" || len(args) != 0 {
			t.Fatal("snapshot helper invocation changed")
		}
		reads++
		generation := p.Generation
		if reads == 2 {
			generation = "41d0000000000001"
		}
		data, _ := json.Marshal(publicationSnapshot{Generation: generation, Servers: map[string]Value{key: p.Wanted}})
		return string(data), nil
	}}
	must(t, b.WaitForPublication(p))
	if reads != 2 {
		t.Fatal("old dynamic value was mistaken for new publication")
	}
}

func TestNativePlanIncludesSyntheticResolversAndAllServices(t *testing.T) {
	primary, secondary, synthetic := "Setup:/Network/Service/primary/DNS", "Setup:/Network/Service/secondary/DNS", "Setup:/Network/Service/fabriclink/DNS"
	snapshot, _ := json.Marshal(publicationSnapshot{Generation: "41d0000000000000", Servers: map[string]Value{synthetic: array([]string{"10.0.0.1"})}})
	b := commandBackend{run: func(executable, input string, args ...string) (string, error) {
		if filepath.Base(executable) == "fabriclink-dns-snapshot" {
			return string(snapshot), nil
		}
		if executable != "/usr/sbin/scutil" {
			t.Fatal(executable)
		}
		if len(args) == 1 && args[0] == "--prefs" {
			if strings.Contains(input, "/primary/DNS") {
				return "<dictionary> {\nSearchDomains : <array> {\n0 : primary.persistent\n}\n}", nil
			}
			return "<dictionary> {\n}\n", nil
		}
		if strings.Contains(input, "list Setup:") {
			return "subKey [0] = Setup:/Network/Service/primary\nsubKey [1] = Setup:/Network/Service/secondary", nil
		}
		if strings.Contains(input, "show Setup:/Network/Service/primary\n") {
			return "<dictionary> {\n UserDefinedName : USB Ethernet Adapter\n}", nil
		}
		return "<dictionary> {\n UserDefinedName : Other Adapter\n}", nil
	}}
	effects, publication, err := b.PlanWrite(manual("USB Ethernet Adapter"), array([]string{"10.0.0.53"}))
	must(t, err)
	if publication.Server.Key != primary || !validPublication(*publication) {
		t.Fatal("wrong source service")
	}
	if _, ok := effects[publication.Server]; ok {
		t.Fatal("intended manual servers treated as collateral")
	}
	for _, key := range []string{primary, secondary, synthetic} {
		if _, ok := effects[Target{Kind: "scutil", Key: key, Property: "SearchDomains"}]; !ok {
			t.Fatalf("missing %s", key)
		}
	}
	for _, field := range []string{"ServerAddresses", "SearchDomains", "SupplementalMatchDomains"} {
		if effects[Target{Kind: "scutil", Key: synthetic, Property: field}].Present {
			t.Fatal("synthetic resolver falsely treated as persistent")
		}
	}
	if !equal(effects[Target{Kind: "scutil", Key: primary, Property: "SearchDomains"}], array([]string{"primary.persistent"})) {
		t.Fatal("wrong predicted configd value")
	}
}

func TestNativeWriteDistinguishesUnissuedFailureFromCommandFailure(t *testing.T) {
	for _, issued := range []bool{false, true} {
		calls := 0
		b := commandBackend{run: func(_ string, _ string, args ...string) (string, error) {
			if args[0] == "-getdnsservers" {
				return "192.0.2.53", nil
			}
			calls++
			return "", errors.New("native command failed")
		}}
		from := array([]string{"192.0.2.53"})
		if !issued {
			from = Value{}
		}
		err := b.Write(manual("Ethernet"), from, array([]string{"10.0.0.53"}))
		if err == nil || errors.Is(err, errNotWritten) == issued {
			t.Fatalf("wrong issuance classification: %v", err)
		}
		if issued && calls != 1 || !issued && calls != 0 {
			t.Fatal("wrong native command count")
		}
	}
}

func TestNativePreferencesMissingKeyCannotReuseScratchDictionary(t *testing.T) {
	for _, output := range []string{"<dictionary> {\n}\n", "  No such key\n<dictionary> {\n}\n"} {
		_, fields, err := parsePreferences(output)
		must(t, err)
		if len(fields) != 0 {
			t.Fatal("empty/missing preferences unexpectedly populated")
		}
	}
	if _, _, err := parsePreferences("No such key\n<dictionary> {\n SearchDomains : <array> {\n 0 : stale.example\n }\n}"); err == nil {
		t.Fatal("stale scratch data accepted")
	}
	_, fields, err := parsePreferences("<dictionary> {\n SearchDomains : <array> {\n }\n}")
	must(t, err)
	if !fields["SearchDomains"] || len(fields) != 1 {
		t.Fatal("present empty array confused with empty dictionary")
	}
}
