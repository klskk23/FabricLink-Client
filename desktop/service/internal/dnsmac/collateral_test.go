package dnsmac

import (
	"encoding/json"
	"errors"
	"testing"
)

func extraSearch(id string) Target {
	return Target{Kind: "scutil", Key: "Setup:/Network/Service/" + id + "/DNS", Property: "SearchDomains"}
}

func nativeEffectsFixture() (*Manager, *memoryStorage, *fakeBackend) {
	m, s, b := fixture()
	b.sideEffects = map[Target]Value{search("Setup"): {}, extraSearch("second"): {}, extraSearch("third"): {}}
	for _, property := range []string{"ServerAddresses", "SearchDomains", "SupplementalMatchDomains"} {
		b.sideEffects[Target{Kind: "scutil", Key: "Setup:/Network/Service/fabriclink/DNS", Property: property}] = Value{}
	}
	return m, s, b
}

func assertRecoveryEmpty(t *testing.T, s *memoryStorage) {
	t.Helper()
	j := readJournal(t, s)
	if len(j.Owners) != 0 || len(j.Resources) != 0 || len(j.Collateral) != 0 || j.Publication != nil || j.FlushPending {
		t.Fatalf("recovery did not finish: %#v", j)
	}
}

func catchPowerLoss(t *testing.T, operation func()) {
	t.Helper()
	defer func() {
		if recover() == nil {
			t.Fatal("missing injected crash")
		}
	}()
	operation()
}

func TestConfigdCollateralPreservesSeparateSearchAndOtherServices(t *testing.T) {
	m, s, b := nativeEffectsFixture()
	baselines := map[Target]Value{
		search("State"): array([]string{"state.original"}), search("Setup"): array([]string{"setup.original"}),
		extraSearch("second"): array([]string{"second.original"}), extraSearch("third"): array([]string{"third.original"}),
	}
	for target, value := range baselines {
		b.set(target, value)
	}
	b.set(manual("Ethernet"), array([]string{"192.0.2.53", "2001:db8::53"}))
	id := register(t, m, true)
	must(t, m.Apply(id, []string{"10.0.0.53"}, []string{"vpn.example"}, 0))
	expect(t, b, search("Setup"), array([]string{"vpn.example"}))
	expect(t, b, search("State"), array([]string{"vpn.example"}))
	for _, target := range []Target{extraSearch("second"), extraSearch("third")} {
		expect(t, b, target, baselines[target])
	}
	must(t, m.Release(id))
	for target, value := range baselines {
		expect(t, b, target, value)
	}
	expect(t, b, manual("Ethernet"), array([]string{"192.0.2.53", "2001:db8::53"}))
	assertRecoveryEmpty(t, s)
}

func TestConfigdCollateralKeepsEmptyAbsentAndUnownedFieldsDistinct(t *testing.T) {
	for _, baseline := range []Value{{}, {Dictionary: true}, {Present: true, Values: []string{}, Dictionary: true}, array([]string{"untouched.example"})} {
		t.Run(stringMustJSON(baseline), func(t *testing.T) {
			m, s, b := nativeEffectsFixture()
			target := extraSearch("second")
			b.set(target, baseline)
			id := register(t, m, true)
			// No VPN search domains: collateral protection must also cover
			// fields that the VPN itself never takes ownership of.
			must(t, m.Apply(id, []string{"10.0.0.53"}, nil, 0))
			got, _ := b.Read(target)
			if !equal(got, baseline) || got.Dictionary != baseline.Dictionary {
				t.Fatalf("changed unowned field: %#v", got)
			}
			must(t, m.Release(id))
			got, _ = b.Read(target)
			if !equal(got, baseline) || got.Dictionary != baseline.Dictionary {
				t.Fatalf("restore changed field: %#v", got)
			}
			assertRecoveryEmpty(t, s)
		})
	}
}

func TestConfigdCollateralSurvivesOverlapsAndSoftReconnect(t *testing.T) {
	m, s, b := nativeEffectsFixture()
	first, second := register(t, m, true), register(t, m, true)
	must(t, m.Apply(first, []string{"10.0.0.1"}, []string{"first.example"}, 0))
	must(t, m.Apply(second, []string{"10.0.0.2"}, []string{"second.example"}, 0))
	resolver := Target{Kind: "scutil", Key: "Setup:/Network/Service/fabriclink/DNS", Property: "ServerAddresses"}
	expect(t, b, resolver, array([]string{"10.0.0.2"}))
	must(t, m.Deactivate(second, 0))
	expect(t, b, resolver, array([]string{"10.0.0.1"}))
	must(t, m.Apply(second, []string{"10.0.0.3"}, []string{"third.example"}, 0))
	expect(t, b, resolver, array([]string{"10.0.0.3"}))
	must(t, m.Release(first))
	must(t, m.Release(second))
	expect(t, b, resolver, Value{})
	assertRecoveryEmpty(t, s)
}

func TestConfigdCollateralWaitsForDelayedPublicationAndRetainsTimeout(t *testing.T) {
	m, s, b := nativeEffectsFixture()
	original := array([]string{"setup.original"})
	b.set(search("Setup"), original)
	b.deferPublication, b.publicationError = true, true
	id := register(t, m, true)
	if m.Apply(id, []string{"10.0.0.53"}, []string{"vpn.example"}, 0) == nil {
		t.Fatal("unpublished write reported success")
	}
	j := readJournal(t, s)
	if j.Publication == nil || j.Publication.Confirmed || !j.Publication.Dispatched || len(j.Collateral) == 0 {
		t.Fatal("unconfirmed publication discarded")
	}
	expect(t, b, search("Setup"), original)
	// Reload the durable state and let the queued configd publication occur.
	b.publicationError = false
	restarted := &Manager{Storage: s, Backend: b, Session: m.Session, Daemon: m.Daemon}
	must(t, restarted.Recover())
	expect(t, b, search("Setup"), array([]string{"vpn.example"}))
	must(t, restarted.Release(id))
	expect(t, b, search("Setup"), original)
	assertRecoveryEmpty(t, s)
}

func TestConfigdCollateralPreservesUserEditsBeforeAndAfterSystemWrite(t *testing.T) {
	for _, when := range []string{"before-disconnect", "after-native-write"} {
		t.Run(when, func(t *testing.T) {
			m, s, b := nativeEffectsFixture()
			id := register(t, m, true)
			must(t, m.Apply(id, []string{"10.0.0.53"}, []string{"vpn.example"}, 0))
			user := array([]string{"user.example"})
			if when == "before-disconnect" {
				b.set(search("Setup"), user)
			} else {
				b.afterWrite = func(target Target, _ Value) {
					if target.Kind == "manual" {
						b.set(search("Setup"), user)
					}
				}
			}
			must(t, m.Release(id))
			expect(t, b, search("Setup"), user)
			assertRecoveryEmpty(t, s)
		})
	}
}

func TestConfigdCollateralDoesNotCompensateUnissuedCASFailure(t *testing.T) {
	m, s, b := nativeEffectsFixture()
	b.set(search("Setup"), array([]string{"before.example"}))
	id := register(t, m, true)
	b.beforeWrite = func(target Target, _ Value) {
		if target.Kind == "manual" {
			b.set(target, array([]string{"203.0.113.53"}))
			// Exactly the predicted system value, but this is a user edit
			// and the failing CAS proves our native command was never issued.
			b.set(search("Setup"), Value{})
		}
	}
	if err := m.Apply(id, []string{"10.0.0.53"}, nil, 0); !errors.Is(err, errNotWritten) {
		t.Fatalf("expected unissued CAS failure: %v", err)
	}
	expect(t, b, search("Setup"), Value{})
	j := readJournal(t, s)
	if len(j.Collateral) != 0 || j.Publication != nil {
		t.Fatal("unissued intent retained compensation")
	}
}

func TestConfigdCollateralCrashPhasesUsePersistedEvidence(t *testing.T) {
	for _, phase := range []string{"prepared", "dispatched-unknown", "published", "confirmed"} {
		t.Run(phase, func(t *testing.T) {
			m, s, b := nativeEffectsFixture()
			baseline := array([]string{"setup.original"})
			b.set(search("Setup"), baseline)
			id := register(t, m, true)
			s.afterSave = func(j *Journal) {
				if j.Publication == nil {
					return
				}
				if (phase == "prepared" && !j.Publication.Dispatched) || (phase == "dispatched-unknown" && j.Publication.Dispatched && !j.Publication.Confirmed) || (phase == "confirmed" && j.Publication.Confirmed) {
					panic("power loss")
				}
			}
			if phase == "published" {
				b.afterWrite = func(target Target, _ Value) {
					if target.Kind == "manual" {
						panic("power loss")
					}
				}
			}
			catchPowerLoss(t, func() { _ = m.Apply(id, []string{"10.0.0.53"}, []string{"vpn.example"}, 0) })
			s.afterSave, b.afterWrite = nil, nil
			delete(b.processes, m.Daemon.PID)
			restarted := &Manager{Storage: s, Backend: b, Session: "replacement"}
			if phase == "dispatched-unknown" {
				before := append([]byte(nil), s.data...)
				if restarted.Recover() == nil {
					t.Fatal("unknown issuance falsely confirmed")
				}
				if readJournal(t, s).Publication == nil {
					t.Fatal("uncertain recovery discarded its evidence")
				}
				if len(before) == 0 {
					t.Fatal("missing persisted checkpoint")
				}
				expect(t, b, search("Setup"), baseline)
				return
			}
			if phase == "confirmed" {
				// Publication is already durable: a later user manual-DNS
				// edit must not block recovery of unrelated collateral.
				b.publicationError = true
				b.set(manual("Ethernet"), array([]string{"203.0.113.53"}))
			}
			must(t, restarted.Recover())
			expect(t, b, search("Setup"), baseline)
			assertRecoveryEmpty(t, s)
		})
	}
}

func TestConfigdCollateralRestoreFailureAndFailedSaveRemainRecoverable(t *testing.T) {
	for _, kind := range []string{"write", "save-after-write"} {
		t.Run(kind, func(t *testing.T) {
			m, s, b := nativeEffectsFixture()
			baseline := array([]string{"setup.original"})
			b.set(search("Setup"), baseline)
			id := register(t, m, true)
			b.beforeWrite = func(target Target, _ Value) {
				if kind == "write" && target == search("Setup") {
					b.writeError = true
				}
			}
			b.afterWrite = func(target Target, _ Value) {
				if kind == "save-after-write" && target == search("Setup") {
					s.fail = true
				}
			}
			if m.Apply(id, []string{"10.0.0.53"}, []string{"vpn.example"}, 0) == nil {
				t.Fatal("injected restore failure ignored")
			}
			if len(readJournal(t, s).Collateral) == 0 {
				t.Fatal("failed restoration lost durable snapshot")
			}
			b.beforeWrite, b.afterWrite, b.writeError, s.fail = nil, nil, false, false
			must(t, m.Release(id))
			expect(t, b, search("Setup"), baseline)
			assertRecoveryEmpty(t, s)
		})
	}
}

func TestPreparedCrashDoesNotClaimUserValueEqualToUnissuedIntent(t *testing.T) {
	m, s, b := nativeEffectsFixture()
	id := register(t, m, true)
	s.afterSave = func(j *Journal) {
		if j.Publication != nil && !j.Publication.Dispatched {
			panic("power loss")
		}
	}
	catchPowerLoss(t, func() { _ = m.Apply(id, []string{"10.0.0.53"}, nil, 0) })
	s.afterSave = nil
	j := readJournal(t, s)
	target, wanted := j.Publication.Manual, j.Publication.Wanted
	b.set(target, wanted)
	delete(b.processes, m.Daemon.PID)
	must(t, m.Recover())
	expect(t, b, target, wanted)
	assertRecoveryEmpty(t, s)
}

func TestCollateralPreservesExternalEmptyDictionaryAfterPublication(t *testing.T) {
	m, _, b := nativeEffectsFixture()
	target := extraSearch("second")
	id := register(t, m, true)
	b.afterWrite = func(source Target, _ Value) {
		if source.Kind == "manual" {
			b.set(target, Value{Dictionary: true})
		}
	}
	must(t, m.Apply(id, []string{"10.0.0.53"}, nil, 0))
	value, _ := b.Read(target)
	if value.Present || !value.Dictionary {
		t.Fatal("external empty dictionary was removed")
	}
}

func TestCollateralPreflightDetectsDictionaryOnlyUserEdit(t *testing.T) {
	m, s, b := nativeEffectsFixture()
	target := extraSearch("second")
	id := register(t, m, true)
	s.afterSave = func(j *Journal) {
		if j.Publication != nil && !j.Publication.Dispatched {
			b.set(target, Value{Dictionary: true})
		}
	}
	if m.Apply(id, []string{"10.0.0.53"}, nil, 0) == nil {
		t.Fatal("preflight ignored dictionary-only edit")
	}
	if b.writes != 0 {
		t.Fatal("native write issued despite changed dictionary")
	}
	value, _ := b.Read(target)
	if !value.Dictionary {
		t.Fatal("external dictionary lost")
	}
}

func TestExistingResolverExternalStructureSurvivesReconfigureAndRelease(t *testing.T) {
	for _, externalDictionary := range []bool{true, false} {
		t.Run(map[bool]string{true: "created-empty", false: "deleted"}[externalDictionary], func(t *testing.T) {
			m, s, b := nativeEffectsFixture()
			key := "Setup:/Network/Service/fabriclink/DNS"
			properties := []string{"SearchDomains", "ServerAddresses", "SupplementalMatchDomains"}
			if !externalDictionary {
				// A persistent resolver has a nonempty original search field;
				// our first request removes it. A later external key deletion
				// must not restore that original merely because Last is absent.
				for _, property := range properties {
					target := Target{Kind: "scutil", Key: key, Property: property}
					b.sideEffects[target] = Value{Dictionary: true}
				}
				target := Target{Kind: "scutil", Key: key, Property: "SearchDomains"}
				b.sideEffects[target] = array([]string{"original.example"})
				b.set(target, b.sideEffects[target])
			}
			id := register(t, m, true)
			must(t, m.Apply(id, []string{"10.0.0.1"}, nil, 0))
			changed := false
			b.afterWrite = func(target Target, _ Value) {
				if target.Kind == "manual" && !changed {
					for _, property := range properties {
						b.set(Target{Kind: "scutil", Key: key, Property: property}, Value{Dictionary: externalDictionary})
					}
					changed = true
				}
			}
			must(t, m.Apply(id, []string{"10.0.0.2"}, []string{"new.example"}, 0))
			b.afterWrite = nil
			must(t, m.Release(id))
			for _, property := range properties {
				value, _ := b.Read(Target{Kind: "scutil", Key: key, Property: property})
				if value.Present || value.Dictionary != externalDictionary {
					t.Fatalf("external dictionary edit lost for %s: %#v", property, value)
				}
			}
			assertRecoveryEmpty(t, s)
		})
	}
}

func TestCollateralWriteCASPreservesExternalStructureAndClearsAttempt(t *testing.T) {
	m, s, b := nativeEffectsFixture()
	target := extraSearch("second")
	// Restoring this empty dictionary requires a structural compensation.
	b.set(target, Value{Dictionary: true})
	id := register(t, m, true)
	b.beforeWrite = func(field Target, _ Value) {
		if field == target {
			// The value matches both our snapshot and desired value, but the
			// dictionary was recreated externally before our CAS.
			b.set(target, Value{Dictionary: true})
		}
	}
	if err := m.Apply(id, []string{"10.0.0.53"}, nil, 0); !errors.Is(err, errNotWritten) {
		t.Fatalf("structural CAS failure was not detected: %v", err)
	}
	if effect, ok := readJournal(t, s).Collateral[target.id()]; !ok || effect.Pending {
		t.Fatal("unissued compensation retained an attempted-write claim")
	}
	b.beforeWrite = nil
	must(t, m.Release(id))
	value, _ := b.Read(target)
	if value.Present || !value.Dictionary {
		t.Fatal("recovery removed external empty dictionary")
	}
	assertRecoveryEmpty(t, s)
}

func TestCollateralStructuralWriteCrashAndFailedSaveRestoreSiblings(t *testing.T) {
	for _, failure := range []string{"crash-after-write", "save-after-write"} {
		t.Run(failure, func(t *testing.T) {
			m, s, b := nativeEffectsFixture()
			key := "Setup:/Network/Service/fabriclink/DNS"
			searchTarget := Target{Kind: "scutil", Key: key, Property: "SearchDomains"}
			serverTarget := Target{Kind: "scutil", Key: key, Property: "ServerAddresses"}
			b.set(searchTarget, Value{Dictionary: true})
			b.set(serverTarget, array([]string{"192.0.2.53"}))
			id := register(t, m, true)
			b.afterWrite = func(target Target, _ Value) {
				if target == searchTarget {
					if failure == "crash-after-write" {
						panic("power loss")
					}
					s.fail = true
				}
			}
			operation := func() {
				if err := m.Apply(id, []string{"10.0.0.53"}, nil, 0); err == nil {
					t.Fatal("injected failure ignored")
				}
			}
			if failure == "crash-after-write" {
				catchPowerLoss(t, operation)
			} else {
				operation()
			}
			if !readJournal(t, s).Collateral[searchTarget.id()].Pending {
				t.Fatal("successful structural write lost its durable attempt")
			}
			b.afterWrite, s.fail = nil, false
			must(t, m.Release(id))
			expect(t, b, serverTarget, array([]string{"192.0.2.53"}))
			value, _ := b.Read(searchTarget)
			if value.Present || !value.Dictionary {
				t.Fatal("shared dictionary restoration was not recovered")
			}
			assertRecoveryEmpty(t, s)
		})
	}
}

func stringMustJSON(value Value) string { data, _ := json.Marshal(value); return string(data) }
