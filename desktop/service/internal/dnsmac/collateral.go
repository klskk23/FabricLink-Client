package dnsmac

import (
	"errors"
	"fmt"
	"sort"
)

// Collateral is a dynamic field that configd may republish when networksetup
// changes preferences. It is independent of long-lived VPN ownership: even a
// field relinquished to a user must survive our next manual DNS restore.
type Collateral struct {
	Target            Target `json:"target"`
	Before            Value  `json:"before"`
	System            Value  `json:"system"`
	RestoreDictionary *bool  `json:"restore_dictionary,omitempty"`
	Pending           bool   `json:"pending,omitempty"`
}

func validCollateral(target Target) bool {
	return validTarget(target) && target.Kind == "scutil"
}

func (m *Manager) prepareCollateral(j *Journal, target Target, wanted Value, active bool) error {
	effects, publication, err := m.Backend.PlanWrite(target, wanted)
	if err != nil {
		return err
	}
	resource := j.Resources[target.id()]
	if publication != nil && resource.ManualDictionary == nil {
		original, err := m.Backend.Read(publication.Server)
		if err != nil {
			return err
		}
		resource.ManualDictionary = &original.Dictionary
	}
	plan := map[string]Collateral{}
	for field, system := range effects {
		if !validCollateral(field) {
			return errors.New("invalid predicted DNS side effect")
		}
		before, err := m.Backend.Read(field)
		if err != nil {
			return err
		}
		effect := Collateral{Target: field, Before: before, System: system}
		if publication != nil && field.Key == publication.Server.Key && !active {
			// The source dictionary may exist only because our manual DNS
			// created ServerAddresses. Final DHCP restore must not leave an
			// empty dictionary; a pre-existing empty dictionary must survive.
			effect.RestoreDictionary = resource.ManualDictionary
		}
		plan[field.id()] = effect
	}
	j.Collateral, j.Publication = plan, publication
	return nil
}

// Recheck after persisting the write-ahead record and before changing manual
// DNS. This narrows the same external-edit race checked by Backend.Write.
func (m *Manager) checkCollateral(j *Journal) error {
	for _, effect := range j.Collateral {
		current, err := m.Backend.Read(effect.Target)
		if err != nil {
			return err
		}
		if !equal(current, effect.Before) || current.Dictionary != effect.Before.Dictionary {
			return errors.New("DNS search domains changed before manual DNS mutation")
		}
	}
	return nil
}

// A distinguishable external structural edit replaces the shared dictionary,
// including properties that happened to be absent in our last write. Giving
// up only the property that exposed the edit could restore another property's
// original value later and recreate a dictionary the user explicitly removed.
func relinquishDictionary(j *Journal, target Target, current Value) {
	for key, resource := range j.Resources {
		if resource.Target.Kind != "scutil" || resource.Target.Key != target.Key {
			continue
		}
		resource.Relinquished = true
		for _, owner := range j.Owners {
			if _, ok := owner.Values[key]; ok {
				if owner.Relinquished == nil {
					owner.Relinquished = map[string]bool{}
				}
				owner.Relinquished[key] = true
			}
		}
	}
	if j.Publication != nil && j.Publication.Server.Key == target.Key {
		// The dynamic key and persistent manual DNS have separate ownership.
		// Restoring the latter must preserve the newly observed key existence.
		j.Resources[j.Publication.Manual.id()].ManualDictionary = &current.Dictionary
	}
	for key, sibling := range j.Collateral {
		if sibling.Target.Key == target.Key {
			delete(j.Collateral, key)
		}
	}
}

func (m *Manager) restoreCollateral(j *Journal) error {
	if j.Publication != nil {
		if !j.Publication.Dispatched {
			// No native command could have run after this persisted phase.
			if resource := j.Resources[j.Publication.Manual.id()]; resource != nil {
				resource.Pending = nil
			}
			j.Publication, j.Collateral = nil, nil
			return m.Storage.Save(j)
		}
		if !j.Publication.Confirmed {
			if err := m.Backend.WaitForPublication(*j.Publication); err != nil {
				return err
			}
			j.Publication.Confirmed = true
			if err := m.Storage.Save(j); err != nil {
				return err
			}
		}
	}
	keys := make([]string, 0, len(j.Collateral))
	for key := range j.Collateral {
		keys = append(keys, key)
	}
	sort.Strings(keys)
	for _, key := range keys {
		effect, ok := j.Collateral[key]
		if !ok {
			continue
		}
		restore := effect.Before
		if effect.RestoreDictionary != nil {
			restore.Dictionary = *effect.RestoreDictionary
		}
		current, err := m.Backend.Read(effect.Target)
		if err != nil {
			return err
		}
		ownDictionary := effect.Pending && equal(current, restore) && (!equal(restore, effect.System) || (restore.Dictionary != effect.System.Dictionary && current.Dictionary == restore.Dictionary))
		if !ownDictionary && current.Dictionary != effect.System.Dictionary {
			relinquishDictionary(j, effect.Target, current)
			if err := m.Storage.Save(j); err != nil {
				return err
			}
			continue
		}
		if (!equal(current, restore) || current.Dictionary != restore.Dictionary) && equal(current, effect.System) && current.Dictionary == effect.System.Dictionary {
			// This evidence also distinguishes recovery of our own shared-key
			// change from an external dictionary created before any attempt.
			effect.Pending = true
			j.Collateral[key] = effect
			if err := m.Storage.Save(j); err != nil {
				return err
			}
			if err := m.Backend.Write(effect.Target, current, restore); err != nil {
				if errors.Is(err, errNotWritten) {
					effect.Pending = false
					j.Collateral[key] = effect
					if saveErr := m.Storage.Save(j); saveErr != nil {
						return errors.Join(err, saveErr)
					}
				}
				return err
			}
			actual, err := m.Backend.Read(effect.Target)
			if err != nil {
				return err
			}
			if !equal(actual, restore) || (restore.Dictionary && !actual.Dictionary) {
				return fmt.Errorf("collateral DNS restoration failed for %s", key)
			}
			current, ownDictionary = actual, true
		}
		if ownDictionary {
			// Restoring one property may create or remove the shared key.
			// Persist that expected structural change for remaining fields;
			// an external empty dictionary must not be mistaken for ours.
			for siblingKey, sibling := range j.Collateral {
				if sibling.Target.Key == effect.Target.Key {
					sibling.System.Dictionary = current.Dictionary
					j.Collateral[siblingKey] = sibling
				}
			}
		}
		// Before means no change or a completed restoration. A third value
		// is an external edit; leave it for normal ownership reconciliation.
		delete(j.Collateral, key)
		if err := m.Storage.Save(j); err != nil {
			return err
		}
	}
	if j.Publication != nil {
		j.Publication = nil
		return m.Storage.Save(j)
	}
	return nil
}
