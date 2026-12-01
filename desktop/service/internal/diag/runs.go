package diag

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"net"
	"sort"
	"sync"
	"time"
)

const (
	KindPing  = "ping"
	KindTrace = "trace"

	RunRunning   = "running"
	RunCompleted = "completed"
	RunCancelled = "cancelled"
	RunFailed    = "failed"

	maxSnapshotReplies = 500
)

func newRunID() string {
	var b [16]byte
	_, _ = rand.Read(b[:])
	return hex.EncodeToString(b[:])
}

// RunDone is the last event of a run.
type RunDone struct {
	RunID   string `json:"run_id"`
	Kind    string `json:"kind"`
	Status  string `json:"status"` // completed, cancelled or failed
	Summary any    `json:"summary"`
	Error   *Error `json:"error,omitempty"`
}

// Run is the state of a ping or traceroute, as returned when it starts and
// by GetRun. Only its owner (the caller that started it) can see it.
type Run struct {
	ID        string      `json:"run_id"`
	Kind      string      `json:"kind"`
	Target    string      `json:"target"`
	Address   string      `json:"address"`
	Path      Path        `json:"path"`
	Status    string      `json:"status"`
	StartedAt int64       `json:"started_at"` // Unix milliseconds
	Replies   []PingReply `json:"replies,omitempty"`
	Hops      []TraceHop  `json:"hops,omitempty"`
	Summary   any         `json:"summary"`
	Error     *Error      `json:"error,omitempty"`

	owner    string
	lock     sync.Mutex
	cancel   context.CancelFunc
	finished time.Time
}

func (r *Run) publish(kind string, data any) { events.publish(r.owner, kind, data) }

func (r *Run) snapshot() *Run {
	r.lock.Lock()
	defer r.lock.Unlock()
	clone := &Run{
		ID: r.ID, Kind: r.Kind, Target: r.Target, Address: r.Address, Path: r.Path,
		Status: r.Status, StartedAt: r.StartedAt, Summary: r.Summary, Error: r.Error,
		Replies: append([]PingReply{}, r.Replies...),
		Hops:    append([]TraceHop{}, r.Hops...),
	}
	switch summary := r.Summary.(type) {
	case *PingSummary:
		value := *summary
		clone.Summary = &value
	case *TraceSummary:
		value := *summary
		clone.Summary = &value
	}
	return clone
}

func (r *Run) finish(status string, err *Error) {
	r.lock.Lock()
	if r.Status != RunRunning {
		r.lock.Unlock()
		return
	}
	r.Status = status
	r.Error = err
	r.finished = time.Now()
	done := RunDone{RunID: r.ID, Kind: r.Kind, Status: status, Error: err}
	switch summary := r.Summary.(type) {
	case *PingSummary:
		value := *summary
		done.Summary = &value
	case *TraceSummary:
		value := *summary
		done.Summary = &value
	}
	r.lock.Unlock()
	r.publish(EventDone, done)
}

type registry struct {
	lock sync.Mutex
	runs map[string]*Run
}

var runs = &registry{runs: map[string]*Run{}}

// add registers a new run, enforcing MaxRuns and pruning old results.
func (g *registry) add(run *Run) error {
	g.lock.Lock()
	defer g.lock.Unlock()
	active := 0
	finished := []*Run{}
	for id, existing := range g.runs {
		existing.lock.Lock()
		status, ended := existing.Status, existing.finished
		existing.lock.Unlock()
		if status == RunRunning {
			active++
		} else if time.Since(ended) > RunRetention {
			delete(g.runs, id)
		} else {
			finished = append(finished, existing)
		}
	}
	if active >= MaxRuns {
		return newError(CodeTooManyRuns, "%d diagnostics are already running", MaxRuns)
	}
	sort.Slice(finished, func(i, j int) bool { return finished[i].finished.Before(finished[j].finished) })
	for len(finished) >= MaxRetainedRuns {
		delete(g.runs, finished[0].ID)
		finished = finished[1:]
	}
	g.runs[run.ID] = run
	return nil
}

// get returns owner's run; other owners' runs do not exist for them.
func (g *registry) get(owner, id string) (*Run, error) {
	g.lock.Lock()
	defer g.lock.Unlock()
	run := g.runs[id]
	if run == nil || run.owner != owner {
		return nil, newError(CodeRunNotFound, "no diagnostic run %s", id)
	}
	return run, nil
}

// GetRun returns a copy of the state of one of owner's runs.
func GetRun(owner, id string) (*Run, error) {
	run, err := runs.get(owner, id)
	if err != nil {
		return nil, err
	}
	return run.snapshot(), nil
}

// CancelRun stops one of owner's runs; it finishes with status "cancelled".
// Cancelling a finished run is not an error.
func CancelRun(owner, id string) (*Run, error) {
	run, err := runs.get(owner, id)
	if err != nil {
		return nil, err
	}
	run.cancel()
	return run.snapshot(), nil
}

// prepared is a validated target with its address, path and prober.
type prepared struct {
	target  string
	address net.IP
	path    Path
	prober  prober
}

func prepare(ctx context.Context, target, family string, forceLocal bool, size int) (*prepared, error) {
	target, err := normalizeTarget(target)
	if err != nil {
		return nil, err
	}
	family, err = validFamily(family)
	if err != nil {
		return nil, err
	}
	ip, err := resolveTarget(ctx, target, family)
	if err != nil {
		return nil, err
	}
	path, bind := detectPath(ip, forceLocal)
	probe, err := newProber(proberConfig{Dst: ip, Size: size, Bind: bind})
	if err != nil {
		return nil, err
	}
	return &prepared{target: target, address: ip, path: path, prober: probe}, nil
}

func startRun(owner, kind string, p *prepared, summary any) (*Run, context.Context, error) {
	ctx, cancel := context.WithCancel(context.Background())
	run := &Run{
		ID: newRunID(), Kind: kind, Target: p.target, Address: ipString(p.address), Path: p.path,
		Status: RunRunning, StartedAt: time.Now().UnixMilli(), Summary: summary,
		owner: owner, cancel: cancel,
	}
	if err := runs.add(run); err != nil {
		cancel()
		p.prober.Close()
		return nil, nil, err
	}
	return run, ctx, nil
}
