// Package dnsmac owns only macOS DNS values written by this service. Every
// mutation has a durable before/after record; reconnects and callbacks use a
// launch token rather than a reusable profile ID. See README.md.
package dnsmac

import (
	"crypto/rand"
	"encoding/hex"
	"errors"
	"fmt"
	"slices"
	"sort"
)

type Target struct {
	Kind     string `json:"kind"` // scutil property or networksetup manual servers
	Key      string `json:"key"`
	Property string `json:"property,omitempty"`
}

func (t Target) id() string { return t.Kind + "|" + t.Key + "|" + t.Property }

// Dictionary distinguishes an absent dictionary from an empty one. It is not
// compared when checking ownership: unrelated properties may have changed.
type Value struct {
	Present    bool     `json:"present"`
	Values     []string `json:"values,omitempty"`
	Dictionary bool     `json:"dictionary"`
}

func equal(a, b Value) bool {
	return a.Present == b.Present && (!a.Present || slices.Equal(a.Values, b.Values))
}

type Process struct {
	PID          int    `json:"pid"`
	Seconds      int64  `json:"seconds"`
	Microseconds int64  `json:"microseconds"`
	Executable   string `json:"executable"`
}

type Owner struct {
	Connection         string           `json:"connection"`
	Session            string           `json:"session"`
	Daemon             Process          `json:"daemon"`
	Child              *Process         `json:"child,omitempty"`
	ExpectedExecutable string           `json:"expected_executable,omitempty"`
	Force              bool             `json:"force"`
	Sequence           uint64           `json:"sequence"`
	Values             map[string]Value `json:"values,omitempty"`
	Relinquished       map[string]bool  `json:"relinquished,omitempty"`
	Retiring           bool             `json:"retiring,omitempty"`
}

type Pending struct {
	From Value `json:"from"`
	To   Value `json:"to"`
}
type Resource struct {
	Target           Target   `json:"target"`
	Original         Value    `json:"original"`
	Last             Value    `json:"last"`
	Pending          *Pending `json:"pending,omitempty"`
	Relinquished     bool     `json:"relinquished,omitempty"`
	ManualDictionary *bool    `json:"manual_dictionary,omitempty"`
}

type Journal struct {
	Version      int                   `json:"version"`
	Sequence     uint64                `json:"sequence"`
	Owners       map[string]*Owner     `json:"owners"`
	Resources    map[string]*Resource  `json:"resources"`
	FlushPending bool                  `json:"flush_pending,omitempty"`
	Collateral   map[string]Collateral `json:"collateral,omitempty"`
	Publication  *Publication          `json:"publication,omitempty"`
}

type Storage interface {
	Locked(func() error) error
	Load() (*Journal, error)
	Save(*Journal) error
}

type Backend interface {
	Read(Target) (Value, error)
	Write(Target, Value, Value) error
	PlanWrite(Target, Value) (map[Target]Value, *Publication, error)
	WaitForPublication(Publication) error
	PrimaryService() (string, error)
	NetworkServices() ([]string, error)
	Flush() error
	Process(int) (*Process, error)
	Alive(Process) (bool, error)
	Stop(Process) error
}

type Manager struct {
	Storage Storage
	Backend Backend
	Session string
	Daemon  Process
}

func token() (string, error) {
	b := make([]byte, 16)
	if _, err := rand.Read(b); err != nil {
		return "", err
	}
	return hex.EncodeToString(b), nil
}

func newJournal() *Journal {
	return &Journal{Version: 1, Owners: map[string]*Owner{}, Resources: map[string]*Resource{}}
}

func (m *Manager) transaction(fn func(*Journal) error) error {
	return m.Storage.Locked(func() error {
		j, err := m.Storage.Load()
		if err != nil {
			return err
		}
		if j.Version != 1 || j.Owners == nil || j.Resources == nil {
			return errors.New("unsupported or invalid DNS journal")
		}
		for _, owner := range j.Owners {
			if owner == nil {
				return errors.New("invalid null DNS owner in journal")
			}
		}
		for _, resource := range j.Resources {
			if resource == nil || !validTarget(resource.Target) {
				return errors.New("invalid DNS resource in journal")
			}
		}
		for key, effect := range j.Collateral {
			if !validCollateral(effect.Target) || key != effect.Target.id() {
				return errors.New("invalid collateral DNS target in journal")
			}
		}
		if j.Publication != nil && (!validPublication(*j.Publication) || j.Resources[j.Publication.Manual.id()] == nil) {
			return errors.New("invalid DNS publication record in journal")
		}
		return fn(j)
	})
}

func (m *Manager) Register(connection, executable string, force bool) (string, error) {
	id, err := token()
	if err != nil {
		return "", err
	}
	err = m.transaction(func(j *Journal) error {
		j.Owners[id] = &Owner{Connection: connection, Session: m.Session, Daemon: m.Daemon, ExpectedExecutable: executable, Force: force}
		return m.Storage.Save(j)
	})
	return id, err
}

func (m *Manager) bind(j *Journal, id string, pid int) error {
	o := j.Owners[id]
	if o == nil {
		return errors.New("DNS launch has already retired")
	}
	p, err := m.Backend.Process(pid)
	if err != nil {
		return err
	}
	if p == nil || p.Executable != o.ExpectedExecutable {
		return errors.New("DNS child executable does not match its registered owner")
	}
	if o.Child != nil && *o.Child != *p {
		return errors.New("DNS child identity changed")
	}
	o.Child = p
	return m.Storage.Save(j)
}

func (m *Manager) Bind(id string, pid int) error {
	return m.transaction(func(j *Journal) error { return m.bind(j, id, pid) })
}

func (m *Manager) Apply(id string, addresses, domains []string, childPID int) error {
	if err := validateOptions(addresses, domains); err != nil {
		return err
	}
	return m.transaction(func(j *Journal) error {
		o := j.Owners[id]
		if o == nil {
			return errors.New("DNS launch has already retired")
		}
		alive, err := m.Backend.Alive(o.Daemon)
		if err != nil {
			return err
		}
		if !alive {
			return errors.New("DNS owner daemon has exited")
		}
		if childPID != 0 {
			if err := m.bind(j, id, childPID); err != nil {
				return err
			}
		}
		// Finish previous write-ahead records before replacing an owner's request.
		if err := m.reconcile(j); err != nil {
			return err
		}
		targets := map[Target]Value{}
		if len(addresses) != 0 || len(domains) != 0 {
			for _, namespace := range []string{"State", "Setup"} {
				key := namespace + ":/Network/Service/" + resolverService + "/DNS"
				targets[Target{Kind: "scutil", Key: key, Property: "ServerAddresses"}] = array(addresses)
				targets[Target{Kind: "scutil", Key: key, Property: "SearchDomains"}] = array(domains)
				targets[Target{Kind: "scutil", Key: key, Property: "SupplementalMatchDomains"}] = array([]string{""})
			}
		}
		if len(domains) != 0 {
			primary, err := m.Backend.PrimaryService()
			if err != nil {
				return err
			}
			if primary != "" {
				for _, namespace := range []string{"State", "Setup"} {
					targets[Target{Kind: "scutil", Key: namespace + ":/Network/Service/" + primary + "/DNS", Property: "SearchDomains"}] = array(domains)
				}
			}
		}
		if o.Force && len(addresses) != 0 {
			services, err := m.Backend.NetworkServices()
			if err != nil {
				return err
			}
			for _, service := range services {
				targets[Target{Kind: "manual", Key: service}] = array(addresses)
			}
		}
		values := map[string]Value{}
		// Snapshot ALL fields before the first write, including absent keys.
		for target, value := range targets {
			key := target.id()
			if o.Relinquished[key] {
				continue
			}
			if j.Resources[key] == nil {
				original, err := m.Backend.Read(target)
				if err != nil {
					return err
				}
				j.Resources[key] = &Resource{Target: target, Original: original, Last: original}
			}
			values[key] = value
		}
		j.Sequence++
		o.Sequence, o.Values = j.Sequence, values
		if err := m.Storage.Save(j); err != nil {
			return err
		}
		return m.reconcile(j)
	})
}

func array(values []string) Value {
	return Value{Present: len(values) != 0, Values: append([]string(nil), values...), Dictionary: true}
}

// Deactivate is a route-pre-down, not a final retirement: the same OpenVPN
// process may subsequently invoke route-up after a soft reconnect.
func (m *Manager) Deactivate(id string, childPID int) error {
	return m.transaction(func(j *Journal) error {
		if j.Owners[id] == nil {
			return m.reconcile(j)
		}
		if err := m.reconcile(j); err != nil {
			return err
		}
		if childPID != 0 {
			if err := m.bind(j, id, childPID); err != nil {
				return err
			}
		}
		j.Owners[id].Values = nil
		if err := m.Storage.Save(j); err != nil {
			return err
		}
		return m.reconcile(j)
	})
}

func (m *Manager) Release(id string) error {
	if id == "" {
		return nil
	}
	return m.transaction(func(j *Journal) error {
		delete(j.Owners, id)
		if err := m.Storage.Save(j); err != nil {
			return err
		}
		return m.reconcile(j)
	})
}

func (m *Manager) ReleaseSession() error {
	return m.transaction(func(j *Journal) error {
		for id, owner := range j.Owners {
			if owner.Session == m.Session {
				delete(j.Owners, id)
			}
		}
		if err := m.Storage.Save(j); err != nil {
			return err
		}
		return m.reconcile(j)
	})
}

// Recover uses process birth times and executable paths, never profile status
// or process names. A connecting/authenticating owner remains valid.
func (m *Manager) Recover() error {
	orphans := map[string]Process{}
	var failures []error
	err := m.transaction(func(j *Journal) error {
		dirty := false
		for id, owner := range j.Owners {
			daemonAlive, err := m.Backend.Alive(owner.Daemon)
			if err != nil {
				failures = append(failures, err)
				continue
			}
			if daemonAlive || owner.Child == nil {
				continue
			}
			childAlive, err := m.Backend.Alive(*owner.Child)
			if err != nil {
				failures = append(failures, err)
				continue
			}
			if !childAlive {
				continue
			}
			if owner.Child.Executable != owner.ExpectedExecutable {
				failures = append(failures, errors.New("orphan DNS executable identity mismatch"))
				continue
			}
			if !owner.Retiring {
				owner.Retiring = true
				dirty = true
			}
			orphans[id] = *owner.Child
		}
		if dirty {
			return m.Storage.Save(j)
		}
		return nil
	})
	if err != nil {
		return err
	}
	// A graceful child exit invokes the down helper, which needs the journal
	// lock. Never wait for a process while holding that lock.
	for _, process := range orphans {
		if err := m.Backend.Stop(process); err != nil {
			failures = append(failures, err)
		}
	}
	err = m.transaction(func(j *Journal) error {
		dirty := false
		for id, owner := range j.Owners {
			daemonAlive, err := m.Backend.Alive(owner.Daemon)
			if err != nil {
				failures = append(failures, err)
				continue
			}
			childAlive := false
			if owner.Child != nil {
				childAlive, err = m.Backend.Alive(*owner.Child)
				if err != nil {
					failures = append(failures, err)
					continue
				}
			}
			if childAlive || (daemonAlive && owner.Child == nil) {
				continue
			}
			delete(j.Owners, id)
			dirty = true
		}
		if dirty {
			if err := m.Storage.Save(j); err != nil {
				return err
			}
		}
		return m.reconcile(j)
	})
	failures = append(failures, err)
	return errors.Join(failures...)
}

func (m *Manager) reconcile(j *Journal) error {
	if err := m.restoreCollateral(j); err != nil {
		return err
	}
	keys := make([]string, 0, len(j.Resources))
	for key := range j.Resources {
		keys = append(keys, key)
	}
	sort.Strings(keys)
	var failures []error
	for _, key := range keys {
		r := j.Resources[key]
		dirty := false
		wanted, sequence, active := r.Original, uint64(0), false
		for _, owner := range j.Owners {
			if value, ok := owner.Values[key]; ok && owner.Sequence >= sequence {
				wanted, sequence, active = value, owner.Sequence, true
			}
		}
		current, err := m.Backend.Read(r.Target)
		if err != nil {
			failures = append(failures, err)
			continue
		}
		if r.Pending != nil {
			switch {
			case equal(current, r.Pending.To):
				r.Last = r.Pending.To
			case equal(current, r.Pending.From):
				r.Last = r.Pending.From
			default:
				r.Relinquished = true
			}
			r.Pending = nil
			dirty = true
		}
		if !equal(current, r.Last) && !r.Relinquished {
			r.Relinquished = true
			dirty = true
		}
		if r.Relinquished {
			for _, owner := range j.Owners {
				if _, ok := owner.Values[key]; ok {
					if owner.Relinquished == nil {
						owner.Relinquished = map[string]bool{}
					}
					if !owner.Relinquished[key] {
						owner.Relinquished[key] = true
						dirty = true
					}
				}
			}
			// All stacked owners relinquish this field, not just the departing
			// owner. A later reaper must never overwrite this external edit.
			if !active {
				delete(j.Resources, key)
				dirty = true
			}
			if dirty {
				if err := m.Storage.Save(j); err != nil {
					return err
				}
			}
			continue
		}
		if !equal(current, wanted) {
			if err := m.prepareCollateral(j, r.Target, wanted, active); err != nil {
				return err
			}
			r.Pending = &Pending{From: current, To: wanted}
			j.FlushPending = true
			if err := m.Storage.Save(j); err != nil {
				return err
			}
			if err := m.checkCollateral(j); err != nil {
				// The native command has not run. Do not mistake an edit made
				// during preparation for an effect of a command we never ran.
				j.Collateral, j.Publication, r.Pending = nil, nil, nil
				if saveErr := m.Storage.Save(j); saveErr != nil {
					return errors.Join(err, saveErr)
				}
				return err
			}
			if j.Publication != nil {
				j.Publication.Dispatched = true
				if err := m.Storage.Save(j); err != nil {
					return err
				}
			}
			writeErr := m.Backend.Write(r.Target, current, wanted)
			if errors.Is(writeErr, errNotWritten) {
				j.Collateral, j.Publication, r.Pending = nil, nil, nil
				if err := m.Storage.Save(j); err != nil {
					return errors.Join(writeErr, err)
				}
				return writeErr
			}
			// A command can report failure after committing preferences. Its
			// collateral writes have their own durable before/system values.
			if err := m.restoreCollateral(j); err != nil {
				return errors.Join(writeErr, err)
			}
			if writeErr != nil {
				failures = append(failures, writeErr)
				continue
			}
			actual, err := m.Backend.Read(r.Target)
			if err != nil {
				failures = append(failures, err)
				continue
			}
			if !equal(actual, wanted) {
				failures = append(failures, fmt.Errorf("DNS write verification failed for %s", key))
				continue
			}
			r.Last, r.Pending = wanted, nil
			dirty = true
		}
		if !active {
			delete(j.Resources, key)
			dirty = true
		}
		if dirty {
			if err := m.Storage.Save(j); err != nil {
				return err
			}
		}
	}
	if j.FlushPending {
		if err := m.Backend.Flush(); err != nil {
			failures = append(failures, err)
		} else {
			j.FlushPending = false
			if err := m.Storage.Save(j); err != nil {
				return err
			}
		}
	}
	return errors.Join(failures...)
}
