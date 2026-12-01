package dnsmac

import (
	"encoding/json"
	"errors"
	"reflect"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"
)

// These tests never construct a native backend. They are safe on macOS hosts
// and model storage separately from system state, including crash boundaries.
type memoryStorage struct {
	mu        sync.Mutex
	data      []byte
	fail      bool
	saves     int
	afterSave func(*Journal)
}

func (s *memoryStorage) Locked(fn func() error) error { s.mu.Lock(); defer s.mu.Unlock(); return fn() }
func (s *memoryStorage) Load() (*Journal, error) {
	if s.data == nil {
		return newJournal(), nil
	}
	var j Journal
	err := json.Unmarshal(s.data, &j)
	return &j, err
}
func (s *memoryStorage) Save(j *Journal) error {
	if s.fail {
		return errors.New("disk unavailable")
	}
	data, err := json.Marshal(j)
	if err == nil {
		s.data = data
		s.saves++
		if s.afterSave != nil {
			s.afterSave(j)
		}
	}
	return err
}

type fakeBackend struct {
	flushError       bool
	values           map[string]Value
	dictionaries     map[string]bool
	processes        map[int]Process
	writeError       bool
	readError        bool
	stopError        bool
	processError     bool
	writes           int
	stopped          []Process
	beforeWrite      func(Target, Value)
	afterWrite       func(Target, Value)
	onStop           func(Process)
	sideEffects      map[Target]Value
	generation       uint64
	published        map[string]Value
	publicationError bool
	deferPublication bool
	publishPending   func()
}

func (b *fakeBackend) PlanWrite(target Target, wanted Value) (map[Target]Value, *Publication, error) {
	if target.Kind == "manual" && b.sideEffects != nil {
		server := Target{Kind: "scutil", Key: "Setup:/Network/Service/" + strings.ReplaceAll(target.Key, " ", "-") + "/DNS", Property: "ServerAddresses"}
		return b.sideEffects, &Publication{Generation: strconv.FormatUint(0x3ff0000000000000+b.generation, 16), Manual: target, Server: server, Wanted: wanted}, nil
	}
	return nil, nil, nil
}

func (b *fakeBackend) WaitForPublication(p Publication) error {
	if b.publicationError {
		return errors.New("publication unavailable")
	}
	if b.publishPending != nil {
		b.publishPending()
		b.publishPending = nil
	}
	snapshot := publicationSnapshot{Generation: strconv.FormatUint(0x3ff0000000000000+b.generation, 16), Servers: b.published}
	if !snapshot.contains(p) {
		return errors.New("publication not observed")
	}
	return nil
}

func (b *fakeBackend) Read(target Target) (Value, error) {
	if b.readError {
		return Value{}, errors.New("read failed")
	}
	v := b.values[target.id()]
	if target.Kind == "scutil" {
		v.Dictionary = b.dictionaries[target.Key]
	}
	return v, nil
}
func (b *fakeBackend) set(target Target, value Value) {
	if value.Present {
		b.values[target.id()] = value
	} else {
		delete(b.values, target.id())
	}
	if target.Kind == "scutil" {
		b.dictionaries[target.Key] = value.Present || value.Dictionary
		for key := range b.values {
			if strings.HasPrefix(key, "scutil|"+target.Key+"|") {
				b.dictionaries[target.Key] = true
			}
		}
	}
}
func (b *fakeBackend) Write(target Target, expected, value Value) error {
	if b.beforeWrite != nil {
		b.beforeWrite(target, value)
	}
	if b.writeError {
		return errors.Join(errNotWritten, errors.New("write failed"))
	}
	current, _ := b.Read(target)
	if !equal(current, expected) || (target.Kind == "scutil" && current.Dictionary != expected.Dictionary) {
		return errors.Join(errNotWritten, errors.New("concurrent DNS change"))
	}
	b.writes++
	b.set(target, value)
	if target.Kind == "manual" {
		publish := func() {
			for field, system := range b.sideEffects {
				b.set(field, system)
			}
			if b.published == nil {
				b.published = map[string]Value{}
			}
			b.published["Setup:/Network/Service/"+strings.ReplaceAll(target.Key, " ", "-")+"/DNS"] = value
			b.generation++
		}
		if b.deferPublication {
			b.publishPending = publish
		} else {
			publish()
		}
	}
	if b.afterWrite != nil {
		b.afterWrite(target, value)
	}
	return nil
}
func (b *fakeBackend) PrimaryService() (string, error)    { return "primary", nil }
func (b *fakeBackend) NetworkServices() ([]string, error) { return []string{"Wi-Fi", "Ethernet"}, nil }
func (b *fakeBackend) Flush() error {
	if b.flushError {
		return errors.New("cache flush failed")
	}
	return nil
}
func (b *fakeBackend) Process(pid int) (*Process, error) {
	if b.processError {
		return nil, errors.New("cannot inspect process")
	}
	p, ok := b.processes[pid]
	if !ok {
		return nil, nil
	}
	return &p, nil
}
func (b *fakeBackend) Alive(p Process) (bool, error) {
	current, err := b.Process(p.PID)
	return current != nil && *current == p, err
}
func (b *fakeBackend) Stop(p Process) error {
	b.stopped = append(b.stopped, p)
	if b.stopError {
		return errors.New("orphan stop deadline exceeded")
	}
	if b.onStop != nil {
		b.onStop(p)
	}
	delete(b.processes, p.PID)
	return nil
}

func fixture() (*Manager, *memoryStorage, *fakeBackend) {
	s := &memoryStorage{}
	daemon := Process{PID: 101, Seconds: 1000, Microseconds: 321, Executable: "/app/service"}
	b := &fakeBackend{values: map[string]Value{}, dictionaries: map[string]bool{}, processes: map[int]Process{daemon.PID: daemon}}
	m := &Manager{Storage: s, Backend: b, Session: "session-1", Daemon: daemon}
	return m, s, b
}
func must(t *testing.T, err error) {
	t.Helper()
	if err != nil {
		t.Fatal(err)
	}
}
func register(t *testing.T, m *Manager, force bool) string {
	t.Helper()
	id, err := m.Register("same-profile", "", force)
	must(t, err)
	return id
}
func readJournal(t *testing.T, s *memoryStorage) *Journal {
	t.Helper()
	j, err := s.Load()
	must(t, err)
	return j
}
func expect(t *testing.T, b *fakeBackend, target Target, wanted Value) {
	t.Helper()
	got, err := b.Read(target)
	must(t, err)
	if !reflect.DeepEqual(got, wanted) {
		t.Fatalf("%s: got %#v, want %#v", target.id(), got, wanted)
	}
}
func search(namespace string) Target {
	return Target{Kind: "scutil", Key: namespace + ":/Network/Service/primary/DNS", Property: "SearchDomains"}
}
func manual(service string) Target { return Target{Kind: "manual", Key: service} }

func TestForceDNSRestoresManualDHCPAndSeparateSearchDomains(t *testing.T) {
	m, s, b := fixture()
	wifi := array([]string{"192.0.2.53", "2001:db8::53"})
	b.set(manual("Wi-Fi"), wifi)
	state, setup := array([]string{"dhcp.example"}), array([]string{"manual.example"})
	b.set(search("State"), state)
	b.set(search("Setup"), setup)
	id := register(t, m, true)
	must(t, m.Apply(id, []string{"10.0.0.53"}, []string{"vpn.example"}, 0))
	expect(t, b, manual("Ethernet"), array([]string{"10.0.0.53"}))
	must(t, m.Release(id))
	expect(t, b, manual("Wi-Fi"), wifi)
	expect(t, b, manual("Ethernet"), Value{})
	expect(t, b, search("State"), state)
	expect(t, b, search("Setup"), setup)
	if len(readJournal(t, s).Resources) != 0 {
		t.Fatal("restored snapshots were not retired")
	}
}

func TestAbsentAndEmptyPrimaryDictionariesRemainDistinct(t *testing.T) {
	m, _, b := fixture()
	b.dictionaries[search("Setup").Key] = true
	id := register(t, m, false)
	must(t, m.Apply(id, []string{"10.0.0.53"}, []string{"vpn.example"}, 0))
	must(t, m.Release(id))
	expect(t, b, search("State"), Value{})
	expect(t, b, search("Setup"), Value{Dictionary: true})
	for _, namespace := range []string{"State", "Setup"} {
		if b.dictionaries[namespace+":/Network/Service/fabriclink/DNS"] {
			t.Fatal("new resolver dictionary survived cleanup")
		}
	}
}

func TestOverlappingGenerationsRestoreRemainingConnection(t *testing.T) {
	for _, order := range []string{"old-first", "new-first"} {
		t.Run(order, func(t *testing.T) {
			m, _, b := fixture()
			baseline := array([]string{"192.0.2.53"})
			b.set(manual("Wi-Fi"), baseline)
			old, next := register(t, m, true), register(t, m, true)
			if old == next {
				t.Fatal("profile reconnect reused DNS token")
			}
			must(t, m.Apply(old, []string{"10.0.0.1"}, []string{"old.example"}, 0))
			must(t, m.Apply(next, []string{"10.0.0.2"}, []string{"new.example"}, 0))
			if order == "old-first" {
				must(t, m.Release(old))
				expect(t, b, manual("Wi-Fi"), array([]string{"10.0.0.2"}))
				must(t, m.Deactivate(old, 0))
				expect(t, b, manual("Wi-Fi"), array([]string{"10.0.0.2"}))
				if m.Apply(old, []string{"10.9.9.9"}, nil, 0) == nil {
					t.Fatal("late up resurrected retired launch")
				}
				must(t, m.Release(next))
			} else {
				must(t, m.Release(next))
				expect(t, b, manual("Wi-Fi"), array([]string{"10.0.0.1"}))
				must(t, m.Release(old))
			}
			expect(t, b, manual("Wi-Fi"), baseline)
		})
	}
}

func TestExternalEditRelinquishesAllOwnersAcrossSoftReconnect(t *testing.T) {
	m, _, b := fixture()
	first, second := register(t, m, true), register(t, m, true)
	must(t, m.Apply(first, []string{"10.0.0.1"}, []string{"first.example"}, 0))
	must(t, m.Apply(second, []string{"10.0.0.2"}, []string{"second.example"}, 0))
	external := array([]string{"203.0.113.53"})
	domains := array([]string{"user.example"})
	b.set(manual("Wi-Fi"), external)
	b.set(search("Setup"), domains)
	must(t, m.Deactivate(second, 0))
	must(t, m.Apply(second, []string{"10.0.0.3"}, []string{"third.example"}, 0))
	expect(t, b, manual("Wi-Fi"), external)
	expect(t, b, search("Setup"), domains)
	must(t, m.Release(first))
	must(t, m.Release(second))
	expect(t, b, manual("Wi-Fi"), external)
	expect(t, b, search("Setup"), domains)
}

func TestSoftReconnectCanReapplyUntilFinalRetirement(t *testing.T) {
	m, _, b := fixture()
	id := register(t, m, true)
	must(t, m.Apply(id, []string{"10.0.0.1"}, nil, 0))
	must(t, m.Deactivate(id, 0))
	expect(t, b, manual("Wi-Fi"), Value{})
	must(t, m.Apply(id, []string{"10.0.0.2"}, nil, 0))
	expect(t, b, manual("Wi-Fi"), array([]string{"10.0.0.2"}))
	must(t, m.Release(id))
	if m.Apply(id, []string{"10.0.0.3"}, nil, 0) == nil {
		t.Fatal("retired token accepted")
	}
}

func TestRestoreFailureRetainsJournalAndRetries(t *testing.T) {
	m, s, b := fixture()
	baseline := array([]string{"192.0.2.53"})
	b.set(manual("Wi-Fi"), baseline)
	id := register(t, m, true)
	must(t, m.Apply(id, []string{"10.0.0.53"}, nil, 0))
	b.writeError = true
	if m.Release(id) == nil {
		t.Fatal("restore failure reported success")
	}
	j := readJournal(t, s)
	if len(j.Owners) != 0 || len(j.Resources) == 0 {
		t.Fatal("failed restoration lost its journal")
	}
	b.writeError = false
	must(t, m.Recover())
	expect(t, b, manual("Wi-Fi"), baseline)
	if len(readJournal(t, s).Resources) != 0 {
		t.Fatal("retry left owned changes")
	}
}

func TestWriteAheadSnapshotPrecedesEverySystemMutation(t *testing.T) {
	m, s, b := fixture()
	id := register(t, m, true)
	b.beforeWrite = func(target Target, value Value) {
		j := readJournal(t, s)
		r := j.Resources[target.id()]
		if r == nil || r.Pending == nil || !equal(r.Pending.To, value) {
			t.Fatalf("system write has no durable intent: %s", target.id())
		}
		current, _ := b.Read(target)
		if !equal(r.Pending.From, current) {
			t.Fatal("intent omitted original value")
		}
	}
	must(t, m.Apply(id, []string{"10.0.0.53"}, []string{"corp.example"}, 0))
	must(t, m.Release(id))
	s.fail = true
	writes := b.writes
	if _, err := m.Register("new-profile", "", true); err == nil {
		t.Fatal("journal failure accepted")
	}
	if b.writes != writes {
		t.Fatal("system changed despite failed journal write")
	}
}

func TestCrashBeforeAndAfterDNSWriteRecoversFromPersistedIntent(t *testing.T) {
	for _, after := range []bool{false, true} {
		t.Run(map[bool]string{false: "before", true: "after"}[after], func(t *testing.T) {
			m, s, b := fixture()
			baseline := array([]string{"192.0.2.53"})
			b.set(manual("Wi-Fi"), baseline)
			id := register(t, m, true)
			crash := func(Target, Value) { panic("power loss") }
			if after {
				b.afterWrite = crash
			} else {
				b.beforeWrite = crash
			}
			func() {
				defer func() {
					if recover() == nil {
						t.Fatal("missing injected crash")
					}
				}()
				_ = m.Apply(id, []string{"10.0.0.53"}, nil, 0)
			}()
			b.afterWrite = nil
			b.beforeWrite = nil
			delete(b.processes, m.Daemon.PID)
			restarted := &Manager{Storage: s, Backend: b, Session: "new-daemon"}
			must(t, restarted.Recover())
			expect(t, b, manual("Wi-Fi"), baseline)
			if len(readJournal(t, s).Resources) != 0 {
				t.Fatal("crash recovery retained completed intent")
			}
		})
	}
}

func managedChild(t *testing.T, m *Manager, b *fakeBackend) (string, Process) {
	t.Helper()
	p := Process{PID: 201, Seconds: 2000, Microseconds: 123, Executable: "/app/openvpn"}
	b.processes[p.PID] = p
	id, err := m.Register("vpn-profile", p.Executable, true)
	must(t, err)
	must(t, m.Bind(id, p.PID))
	must(t, m.Apply(id, []string{"10.0.0.53"}, nil, p.PID))
	return id, p
}

func TestDaemonCrashStopsOnlyRecordedChildOutsideJournalLock(t *testing.T) {
	m, s, b := fixture()
	id, child := managedChild(t, m, b)
	delete(b.processes, m.Daemon.PID)
	b.onStop = func(p Process) { must(t, m.Deactivate(id, p.PID)) }
	done := make(chan error, 1)
	go func() { done <- m.Recover() }()
	select {
	case err := <-done:
		must(t, err)
	case <-time.After(time.Second):
		t.Fatal("recovery held journal lock while waiting for down helper")
	}
	if !reflect.DeepEqual(b.stopped, []Process{child}) {
		t.Fatalf("unexpected stopped processes: %v", b.stopped)
	}
	if len(readJournal(t, s).Owners) != 0 || len(readJournal(t, s).Resources) != 0 {
		t.Fatal("orphan cleanup incomplete")
	}
}

func TestReusedPIDAndAliveDaemonAreNeverKilled(t *testing.T) {
	for _, scenario := range []string{"new-birth", "new-executable", "live-daemon", "unknown-identity"} {
		t.Run(scenario, func(t *testing.T) {
			m, s, b := fixture()
			_, child := managedChild(t, m, b)
			if scenario != "live-daemon" {
				delete(b.processes, m.Daemon.PID)
			}
			switch scenario {
			case "new-birth":
				child.Microseconds++
				b.processes[child.PID] = child
			case "new-executable":
				child.Executable = "/other/vpn"
				b.processes[child.PID] = child
			case "unknown-identity":
				b.processError = true
			}
			err := m.Recover()
			if scenario == "unknown-identity" {
				if err == nil {
					t.Fatal("unknown identity accepted")
				}
			} else {
				must(t, err)
			}
			if len(b.stopped) != 0 {
				t.Fatal("unproven process was signalled")
			}
			if scenario == "live-daemon" || scenario == "unknown-identity" {
				if len(readJournal(t, s).Owners) != 1 {
					t.Fatal("live/unknown owner removed")
				}
			}
		})
	}
}

func TestOrphanStopFailureKeepsOwnerAndDNSForRetry(t *testing.T) {
	m, s, b := fixture()
	_, _ = managedChild(t, m, b)
	delete(b.processes, m.Daemon.PID)
	b.stopError = true
	if m.Recover() == nil {
		t.Fatal("stop timeout accepted")
	}
	if len(readJournal(t, s).Owners) != 1 {
		t.Fatal("failed stop lost recovery ownership")
	}
	expect(t, b, manual("Wi-Fi"), array([]string{"10.0.0.53"}))
	b.stopError = false
	must(t, m.Recover())
	expect(t, b, manual("Wi-Fi"), Value{})
}

func TestHelperRejectsChildWithWrongExecutableAndRetiredDaemon(t *testing.T) {
	m, _, b := fixture()
	id, child := managedChild(t, m, b)
	child.Executable = "/other/program"
	b.processes[child.PID] = child
	if m.Apply(id, []string{"10.0.0.2"}, nil, child.PID) == nil {
		t.Fatal("unexpected helper parent accepted")
	}
	delete(b.processes, m.Daemon.PID)
	if m.Apply(id, []string{"10.0.0.2"}, nil, 0) == nil {
		t.Fatal("dead daemon accepted late up")
	}
}

func TestProcesslessOwnerSurvivesRecovery(t *testing.T) {
	m, s, _ := fixture()
	id := register(t, m, false)
	must(t, m.Recover())
	if readJournal(t, s).Owners[id] == nil {
		t.Fatal("connecting owner treated as abandoned")
	}
	must(t, m.Apply(id, []string{"10.0.0.53"}, []string{"actual-domain.example"}, 0))
	must(t, m.ReleaseSession())
	if len(readJournal(t, s).Owners) != 0 {
		t.Fatal("daemon shutdown did not retire the processless owner")
	}
}

func TestStableRecoveryDoesNotRewriteJournal(t *testing.T) {
	m, s, _ := fixture()
	must(t, m.Recover())
	must(t, m.Recover())
	if s.saves != 0 {
		t.Fatal("idle watcher writes to disk")
	}
	id := register(t, m, true)
	must(t, m.Apply(id, []string{"10.0.0.53"}, []string{"corp.example"}, 0))
	saves := s.saves
	must(t, m.Recover())
	must(t, m.Recover())
	if s.saves != saves {
		t.Fatal("unchanged active DNS rewrites journal")
	}
	must(t, m.Release(id))
	saves = s.saves
	must(t, m.Recover())
	must(t, m.Recover())
	if s.saves != saves {
		t.Fatal("clean journal keeps rewriting")
	}
}

func TestEmptyArrayBaselineSurvivesJSONRoundTrip(t *testing.T) {
	m, s, b := fixture()
	baseline := Value{Present: true, Values: []string{}, Dictionary: true}
	b.set(search("Setup"), baseline)
	id := register(t, m, false)
	must(t, m.Apply(id, []string{"10.0.0.53"}, []string{"corp.example"}, 0))
	j := readJournal(t, s)
	if !equal(j.Resources[search("Setup").id()].Original, baseline) {
		t.Fatal("JSON round-trip changed empty array meaning")
	}
	must(t, m.Release(id))
	actual, err := b.Read(search("Setup"))
	must(t, err)
	if !equal(actual, baseline) || !actual.Dictionary {
		t.Fatalf("empty baseline not restored: %#v", actual)
	}
}

func TestExternalChangeBetweenJournalAndWriteIsPreserved(t *testing.T) {
	m, _, b := fixture()
	id := register(t, m, true)
	must(t, m.Apply(id, []string{"10.0.0.53"}, nil, 0))
	external := array([]string{"203.0.113.53"})
	b.beforeWrite = func(target Target, value Value) {
		if target == manual("Wi-Fi") {
			b.set(target, external)
		}
	}
	if m.Release(id) == nil {
		t.Fatal("concurrent write falsely reported completed")
	}
	b.beforeWrite = nil
	must(t, m.Recover())
	expect(t, b, manual("Wi-Fi"), external)
}

func TestUnknownValueDuringPendingCrashRecoveryIsPreserved(t *testing.T) {
	m, s, b := fixture()
	id := register(t, m, true)
	b.afterWrite = func(Target, Value) { panic("crash") }
	func() { defer func() { _ = recover() }(); _ = m.Apply(id, []string{"10.0.0.53"}, nil, 0) }()
	b.afterWrite = nil
	j := readJournal(t, s)
	var pending Target
	for _, resource := range j.Resources {
		if resource.Pending != nil {
			pending = resource.Target
			break
		}
	}
	if pending.Kind == "" {
		t.Fatal("no pending write to recover")
	}
	external := array([]string{"203.0.113.53"})
	b.set(pending, external)
	delete(b.processes, m.Daemon.PID)
	must(t, m.Recover())
	expect(t, b, pending, external)
}

func TestCorruptJournalIsRetainedWithoutPanicOrDNSChanges(t *testing.T) {
	for _, data := range []string{`{"version":1,"owners":{"bad":null},"resources":{}}`, `{"version":1,"owners":{},"resources":{"bad":null}}`, `{"version":2,"owners":{},"resources":{}}`} {
		m, s, b := fixture()
		s.data = []byte(data)
		if m.Recover() == nil {
			t.Fatal("corrupt journal accepted")
		}
		if b.writes != 0 || string(s.data) != data {
			t.Fatal("corrupt recovery changed DNS or discarded evidence")
		}
	}
}

func TestCacheFlushFailureRetainsDurableRetry(t *testing.T) {
	m, s, b := fixture()
	id := register(t, m, true)
	must(t, m.Apply(id, []string{"10.0.0.53"}, nil, 0))
	b.flushError = true
	if m.Release(id) == nil {
		t.Fatal("flush failure ignored")
	}
	if !readJournal(t, s).FlushPending {
		t.Fatal("flush retry discarded")
	}
	b.flushError = false
	must(t, m.Recover())
	if readJournal(t, s).FlushPending {
		t.Fatal("flush retry did not complete")
	}
}
