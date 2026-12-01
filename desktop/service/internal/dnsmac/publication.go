package dnsmac

import (
	"encoding/json"
	"errors"
	"fmt"
	"math"
	"net"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"
)

// Publication binds compensation to a newer configd publication containing the
// manual DNS value we requested. LastUpdated's full CFDate bits are read by a
// small read-only helper; scutil's formatted timestamp loses subsecond data.
type Publication struct {
	Generation string `json:"generation"`
	Manual     Target `json:"manual"`
	Server     Target `json:"server"`
	Wanted     Value  `json:"wanted"`
	Dispatched bool   `json:"dispatched,omitempty"`
	Confirmed  bool   `json:"confirmed,omitempty"`
}

type publicationSnapshot struct {
	Generation string           `json:"generation"`
	Servers    map[string]Value `json:"servers"`
}

func validGeneration(generation string) bool {
	bits, err := strconv.ParseUint(generation, 16, 64)
	value := math.Float64frombits(bits)
	return err == nil && len(generation) <= 16 && value > 0 && !math.IsNaN(value) && !math.IsInf(value, 0)
}

func validPublication(p Publication) bool {
	if p.Confirmed && !p.Dispatched {
		return false
	}
	if p.Manual.Kind != "manual" || !validTarget(p.Manual) {
		return false
	}
	if !validGeneration(p.Generation) || !validTarget(p.Server) || p.Server.Property != "ServerAddresses" || !strings.HasPrefix(p.Server.Key, "Setup:") {
		return false
	}
	if p.Wanted.Present && len(p.Wanted.Values) == 0 {
		return false
	}
	for _, address := range p.Wanted.Values {
		if net.ParseIP(address) == nil {
			return false
		}
	}
	return true
}

func (snapshot publicationSnapshot) contains(p Publication) bool {
	return snapshot.Generation != p.Generation && equal(snapshot.Servers[p.Server.Key], p.Wanted)
}

func (b commandBackend) snapshotPublication() (publicationSnapshot, error) {
	executable, err := os.Executable()
	if err != nil {
		return publicationSnapshot{}, err
	}
	output, err := b.run(filepath.Join(filepath.Dir(executable), snapshotBinary), "")
	if err != nil {
		return publicationSnapshot{}, err
	}
	var snapshot publicationSnapshot
	if err := json.Unmarshal([]byte(output), &snapshot); err != nil || !validGeneration(snapshot.Generation) || snapshot.Servers == nil {
		return publicationSnapshot{}, errors.New("invalid DNS publication snapshot")
	}
	for key, value := range snapshot.Servers {
		if !validTarget(Target{Kind: "scutil", Key: key, Property: "ServerAddresses"}) || !strings.HasPrefix(key, "Setup:") || !value.Dictionary {
			return publicationSnapshot{}, errors.New("invalid DNS publication service")
		}
	}
	return snapshot, nil
}

func (b commandBackend) WaitForPublication(p Publication) error {
	deadline := time.Now().Add(4 * time.Second)
	for {
		snapshot, err := b.snapshotPublication()
		if err != nil {
			return err
		}
		if snapshot.contains(p) {
			return nil
		}
		if time.Now().After(deadline) {
			return errors.New("manual DNS publication not confirmed; retaining recovery record")
		}
		time.Sleep(20 * time.Millisecond)
	}
}

func (b commandBackend) PlanWrite(target Target, wanted Value) (map[Target]Value, *Publication, error) {
	if target.Kind != "manual" {
		return nil, nil, nil
	}
	snapshot, err := b.snapshotPublication()
	if err != nil {
		return nil, nil, err
	}
	out, err := b.scutil("list Setup:/Network/Service/[^/]+$\n")
	if err != nil {
		return nil, nil, err
	}
	keys := map[string]bool{}
	for key := range snapshot.Servers {
		keys[key] = true
	}
	source := ""
	for _, line := range strings.Split(out, "\n") {
		_, root, ok := strings.Cut(line, " = ")
		if !ok {
			if strings.TrimSpace(line) == "" {
				continue
			}
			return nil, nil, errors.New("unexpected scutil service listing")
		}
		root = strings.TrimSpace(root)
		id := strings.TrimPrefix(root, "Setup:/Network/Service/")
		if id == root || !safeService(id) {
			return nil, nil, errors.New("invalid scutil service key")
		}
		keys[root+"/DNS"] = true
		info, err := b.scutil("show " + root + "\n")
		if err != nil {
			return nil, nil, err
		}
		for _, entry := range strings.Split(info, "\n") {
			name, value, _ := strings.Cut(strings.TrimSpace(entry), " : ")
			if name == "UserDefinedName" && value == target.Key {
				if source != "" {
					return nil, nil, errors.New("ambiguous manual DNS service")
				}
				source = root + "/DNS"
			}
		}
	}
	if source == "" {
		return nil, nil, errors.New("cannot identify manual DNS service for publication")
	}
	effects := map[Target]Value{}
	for key := range keys {
		id := strings.TrimSuffix(strings.TrimPrefix(key, "Setup:/Network/Service/"), "/DNS")
		out, err := b.run("/usr/sbin/scutil", "d.init\nget /NetworkServices/"+id+"/DNS\nd.show\nquit\n", "--prefs")
		if err != nil {
			return nil, nil, err
		}
		dictionary, properties, err := parsePreferences(out)
		if err != nil {
			return nil, nil, err
		}
		if key == source {
			delete(properties, "ServerAddresses")
			if wanted.Present {
				properties["ServerAddresses"] = true
			}
		}
		for _, property := range []string{"ServerAddresses", "SearchDomains", "SupplementalMatchDomains"} {
			// This field is the intended effect of the manual DNS operation.
			// Other transient DNS fields, including synthetic resolver keys,
			// must survive configd republishing the entire Setup namespace.
			if key == source && property == "ServerAddresses" {
				continue
			}
			value, err := parseProperty(dictionary, property)
			if err != nil {
				return nil, nil, err
			}
			// prefsmon does not publish empty persistent dictionaries.
			value.Dictionary = len(properties) != 0
			effects[Target{Kind: "scutil", Key: key, Property: property}] = value
		}
	}
	latest, err := b.snapshotPublication()
	if err != nil {
		return nil, nil, err
	}
	if latest.Generation != snapshot.Generation {
		return nil, nil, fmt.Errorf("DNS preferences changed while preparing manual DNS mutation")
	}
	return effects, &Publication{Generation: snapshot.Generation, Manual: target, Server: Target{Kind: "scutil", Key: source, Property: "ServerAddresses"}, Wanted: wanted}, nil
}

func parsePreferences(output string) (string, map[string]bool, error) {
	output = strings.TrimSpace(output)
	if strings.HasPrefix(output, "No such key\n") {
		output = strings.TrimSpace(strings.TrimPrefix(output, "No such key\n"))
		// get leaves scutil's scratch dictionary unchanged on a missing
		// key. d.init makes that output predictably empty, never stale data.
		if strings.Join(strings.Fields(output), " ") != "<dictionary> { }" {
			return "", nil, errors.New("unexpected missing DNS preferences response")
		}
	}
	if _, err := parseProperty(output, "SearchDomains"); err != nil {
		return "", nil, err
	}
	properties := map[string]bool{}
	depth := 0
	for _, line := range strings.Split(output, "\n") {
		line = strings.TrimSpace(line)
		if line == "}" {
			depth--
			continue
		}
		if depth == 1 {
			name, _, found := strings.Cut(line, " : ")
			if found {
				properties[name] = true
			}
		}
		if strings.HasSuffix(line, "<dictionary> {") || strings.HasSuffix(line, "<array> {") {
			depth++
		}
	}
	if depth != 0 {
		return "", nil, errors.New("unterminated DNS preferences dictionary")
	}
	return output, properties, nil
}
