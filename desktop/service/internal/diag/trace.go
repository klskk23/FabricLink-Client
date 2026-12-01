package diag

import (
	"context"
	"net"
	"strings"
	"sync"
	"time"
)

type TraceRequest struct {
	Target       string `json:"target"`
	MaxHops      int    `json:"max_hops"`      // 0: 30; at most 64
	ResolveNames *bool  `json:"resolve_names"` // reverse DNS per hop, null: true
	Family       string `json:"family"`
	ForceLocal   bool   `json:"force_local"`
}

type TraceProbe struct {
	Status string  `json:"status"` // reply, ttl_exceeded, unreachable, timeout, error
	RttMs  float64 `json:"rtt_ms,omitempty"`
	From   string  `json:"from,omitempty"`
}

// TraceHop is published as diagnostics_hop once all probes of a hop finish.
type TraceHop struct {
	RunID    string       `json:"run_id"`
	Hop      int          `json:"hop"` // from 1
	Address  string       `json:"address,omitempty"`
	Hostname string       `json:"hostname,omitempty"`
	Probes   []TraceProbe `json:"probes"`
	Reached  bool         `json:"reached"` // the target answered
}

type TraceSummary struct {
	Hops    int  `json:"hops"`
	Reached bool `json:"reached"`
	MaxHops int  `json:"max_hops"`
}

// lookupAddr does reverse DNS for hop names; tests replace it.
var lookupAddr = func(ctx context.Context, addr string) ([]string, error) {
	return net.DefaultResolver.LookupAddr(ctx, addr)
}

// StartTrace starts a traceroute on behalf of owner: TraceProbes echo
// requests per TTL, in parallel, until the target answers or MaxHops is
// reached. Each hop streams to owner's subscribers as diagnostics_hop.
func StartTrace(ctx context.Context, owner string, req TraceRequest) (*Run, error) {
	maxHops := req.MaxHops
	if maxHops == 0 {
		maxHops = TraceDefaultHops
	}
	if maxHops < 1 || maxHops > TraceMaxHops {
		return nil, newError(CodeInvalidRequest, "max_hops must be between 1 and %d", TraceMaxHops)
	}
	resolveNames := req.ResolveNames == nil || *req.ResolveNames
	p, err := prepare(ctx, req.Target, req.Family, req.ForceLocal, TraceProbeSize)
	if err != nil {
		return nil, err
	}
	summary := &TraceSummary{MaxHops: maxHops}
	run, runCtx, err := startRun(owner, KindTrace, p, summary)
	if err != nil {
		return nil, err
	}
	snapshot := run.snapshot()
	go runTrace(runCtx, run, p, summary, maxHops, resolveNames)
	return snapshot, nil
}

func runTrace(ctx context.Context, run *Run, p *prepared, summary *TraceSummary, maxHops int, resolveNames bool) {
	defer run.cancel()
	deadline := time.Now().Add(TraceMaxDuration)
	dst := p.address

	for hop := 1; hop <= maxHops && ctx.Err() == nil && time.Now().Before(deadline); hop++ {
		results := make([]probeResult, TraceProbes)
		var wait sync.WaitGroup
		for i := range results {
			wait.Add(1)
			go func(i int) {
				defer wait.Done()
				results[i] = p.prober.Probe(ctx, hop*TraceProbes+i, hop, TraceProbeTimeout)
			}(i)
		}
		wait.Wait()
		if ctx.Err() != nil {
			break
		}

		entry := TraceHop{RunID: run.ID, Hop: hop, Probes: []TraceProbe{}}
		for _, result := range results {
			probe := TraceProbe{Status: result.Status, From: ipString(result.From)}
			if result.Status == StatusReply || result.Status == StatusTTLExceeded || result.Status == StatusUnreachable {
				probe.RttMs = round(millis(result.RTT))
			}
			if entry.Address == "" && result.From != nil {
				entry.Address = result.From.String()
			}
			// The target answers with an echo reply; an unreachable from the
			// target itself also ends the trace.
			if result.From != nil && result.From.Equal(dst) &&
				(result.Status == StatusReply || result.Status == StatusUnreachable) {
				entry.Reached = true
			}
			entry.Probes = append(entry.Probes, probe)
		}
		if resolveNames && entry.Address != "" {
			nameCtx, cancel := context.WithTimeout(ctx, TraceNameTimeout)
			if hosts, err := lookupAddr(nameCtx, entry.Address); err == nil && len(hosts) > 0 {
				entry.Hostname = strings.TrimSuffix(hosts[0], ".")
			}
			cancel()
		}

		run.lock.Lock()
		run.Hops = append(run.Hops, entry)
		summary.Hops = hop
		summary.Reached = entry.Reached
		run.lock.Unlock()
		run.publish(EventHop, entry)
		if entry.Reached {
			break
		}
	}
	p.prober.Close() // release the socket before announcing the end
	if ctx.Err() != nil {
		run.finish(RunCancelled, nil)
	} else {
		run.finish(RunCompleted, nil)
	}
}
