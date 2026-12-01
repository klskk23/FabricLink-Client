package diag

import (
	"context"
	"math"
	"net"
	"sync"
	"time"
)

type PingRequest struct {
	Target     string `json:"target"`
	Count      int    `json:"count"`       // 0: 4; at most 100; ignored when continuous
	Continuous bool   `json:"continuous"`  // until cancelled, at most 10 minutes
	IntervalMs int    `json:"interval_ms"` // 0: 1000; 200..10000
	Size       *int   `json:"size"`        // payload bytes, null: 56; 0..1400
	TimeoutMs  int    `json:"timeout_ms"`  // per reply, 0: 2000; 200..5000
	Family     string `json:"family"`      // auto (default), ipv4, ipv6
	ForceLocal bool   `json:"force_local"`
}

// PingReply is published as diagnostics_ping for every echo request.
type PingReply struct {
	RunID  string  `json:"run_id"`
	Seq    int     `json:"seq"` // from 1
	Status string  `json:"status"`
	RttMs  float64 `json:"rtt_ms,omitempty"`
	TTL    int     `json:"ttl,omitempty"`
	From   string  `json:"from,omitempty"`
}

type PingSummary struct {
	Sent        int     `json:"sent"`
	Received    int     `json:"received"`
	LossPercent float64 `json:"loss_percent"`
	MinMs       float64 `json:"min_ms"`
	AvgMs       float64 `json:"avg_ms"`
	MaxMs       float64 `json:"max_ms"`
	StddevMs    float64 `json:"stddev_ms"`

	sum, sumSquares float64
}

func (s *PingSummary) add(reply PingReply) {
	s.Sent++
	if reply.Status == StatusReply {
		s.Received++
		if s.Received == 1 || reply.RttMs < s.MinMs {
			s.MinMs = reply.RttMs
		}
		if reply.RttMs > s.MaxMs {
			s.MaxMs = reply.RttMs
		}
		s.sum += reply.RttMs
		s.sumSquares += reply.RttMs * reply.RttMs
		s.AvgMs = round(s.sum / float64(s.Received))
		variance := s.sumSquares/float64(s.Received) - math.Pow(s.sum/float64(s.Received), 2)
		s.StddevMs = round(math.Sqrt(math.Max(variance, 0)))
	}
	s.LossPercent = round(100 * float64(s.Sent-s.Received) / float64(s.Sent))
}

func round(value float64) float64 { return math.Round(value*1000) / 1000 }

type pingOptions struct {
	count      int
	continuous bool
	interval   time.Duration
	size       int
	timeout    time.Duration
}

func normalizePing(req PingRequest) (pingOptions, error) {
	options := pingOptions{count: req.Count, continuous: req.Continuous, size: PingDefaultSize,
		interval: PingDefaultInterval, timeout: PingDefaultTimeout}
	if options.count == 0 {
		options.count = PingDefaultCount
	}
	if !options.continuous && (options.count < 1 || options.count > PingMaxCount) {
		return options, newError(CodeInvalidRequest, "count must be between 1 and %d", PingMaxCount)
	}
	if req.IntervalMs != 0 {
		options.interval = time.Duration(req.IntervalMs) * time.Millisecond
		if options.interval < PingMinInterval || options.interval > PingMaxInterval {
			return options, newError(CodeInvalidRequest, "interval_ms must be between %d and %d",
				PingMinInterval.Milliseconds(), PingMaxInterval.Milliseconds())
		}
	}
	if req.Size != nil {
		options.size = *req.Size
		if options.size < 0 || options.size > PingMaxSize {
			return options, newError(CodeInvalidRequest, "size must be between 0 and %d", PingMaxSize)
		}
	}
	if req.TimeoutMs != 0 {
		options.timeout = time.Duration(req.TimeoutMs) * time.Millisecond
		if options.timeout < PingMinTimeout || options.timeout > PingMaxTimeout {
			return options, newError(CodeInvalidRequest, "timeout_ms must be between %d and %d",
				PingMinTimeout.Milliseconds(), PingMaxTimeout.Milliseconds())
		}
	}
	return options, nil
}

// StartPing validates the request, resolves the target and starts sending
// echo requests in the background on behalf of owner. Replies stream to
// owner's subscribers as diagnostics_ping events; diagnostics_done carries
// the summary.
func StartPing(ctx context.Context, owner string, req PingRequest) (*Run, error) {
	options, err := normalizePing(req)
	if err != nil {
		return nil, err
	}
	p, err := prepare(ctx, req.Target, req.Family, req.ForceLocal, options.size)
	if err != nil {
		return nil, err
	}
	summary := &PingSummary{}
	run, runCtx, err := startRun(owner, KindPing, p, summary)
	if err != nil {
		return nil, err
	}
	snapshot := run.snapshot()
	go runPing(runCtx, run, p.prober, summary, options)
	return snapshot, nil
}

func runPing(ctx context.Context, run *Run, probe prober, summary *PingSummary, options pingOptions) {
	defer run.cancel()
	deadline := time.Now().Add(PingMaxDuration)
	var wait sync.WaitGroup
	ticker := time.NewTicker(options.interval)
	defer ticker.Stop()

	for seq := 1; options.continuous || seq <= options.count; seq++ {
		if time.Now().After(deadline) {
			break
		}
		wait.Add(1)
		go func(seq int) {
			defer wait.Done()
			result := probe.Probe(ctx, seq, DefaultTTL, options.timeout)
			if ctx.Err() != nil && result.Status == StatusTimeout {
				return // cancelled while waiting: not a lost packet
			}
			reply := PingReply{RunID: run.ID, Seq: seq, Status: result.Status, TTL: result.TTL, From: ipString(result.From)}
			if result.Status == StatusReply {
				reply.RttMs = round(millis(result.RTT))
			}
			run.lock.Lock()
			summary.add(reply)
			run.Replies = append(run.Replies, reply)
			if len(run.Replies) > maxSnapshotReplies {
				run.Replies = run.Replies[len(run.Replies)-maxSnapshotReplies:]
			}
			run.lock.Unlock()
			run.publish(EventPing, reply)
		}(seq)
		if !options.continuous && seq == options.count {
			break
		}
		select {
		case <-ctx.Done():
		case <-ticker.C:
		}
		if ctx.Err() != nil {
			break
		}
	}
	wait.Wait()
	probe.Close() // release the socket before announcing the end
	if ctx.Err() != nil {
		run.finish(RunCancelled, nil)
	} else {
		run.finish(RunCompleted, nil)
	}
}

func ipString(ip net.IP) string {
	if ip == nil {
		return ""
	}
	return ip.String()
}
