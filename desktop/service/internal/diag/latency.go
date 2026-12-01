package diag

import (
	"context"
	"sync"
)

type LatencyRequest struct {
	Hosts  []string `json:"hosts"` // at most 64; duplicates are measured once
	Family string   `json:"family"`
}

type LatencyResult struct {
	Host    string `json:"host"`
	Address string `json:"address,omitempty"`
	// reply, timeout, unreachable, error, or the error code of an invalid
	// or unresolvable host (invalid_target, dns_not_found, dns_timeout,
	// dns_error, no_address, permission).
	Status string  `json:"status"`
	RttMs  float64 `json:"rtt_ms,omitempty"`
	Path   string  `json:"path,omitempty"` // tunnel, local or unknown
}

type LatencyResponse struct {
	Results []LatencyResult `json:"results"`
}

// MeasureLatency sends one echo request to each host, LatencyParallel at a
// time, and returns the results in request order.
func MeasureLatency(ctx context.Context, req LatencyRequest) (*LatencyResponse, error) {
	if len(req.Hosts) == 0 || len(req.Hosts) > LatencyMaxHosts {
		return nil, newError(CodeInvalidRequest, "hosts must list 1 to %d entries", LatencyMaxHosts)
	}
	family, err := validFamily(req.Family)
	if err != nil {
		return nil, err
	}

	unique := []string{}
	seen := map[string]bool{}
	for _, host := range req.Hosts {
		if !seen[host] {
			seen[host] = true
			unique = append(unique, host)
		}
	}
	measured := make(map[string]LatencyResult, len(unique))
	var lock sync.Mutex
	var wait sync.WaitGroup
	slots := make(chan struct{}, LatencyParallel)
	for _, host := range unique {
		wait.Add(1)
		go func(host string) {
			defer wait.Done()
			slots <- struct{}{}
			defer func() { <-slots }()
			result := measureOne(ctx, host, family)
			lock.Lock()
			measured[host] = result
			lock.Unlock()
		}(host)
	}
	wait.Wait()

	response := &LatencyResponse{Results: make([]LatencyResult, 0, len(req.Hosts))}
	for _, host := range req.Hosts {
		response.Results = append(response.Results, measured[host])
	}
	return response, nil
}

func measureOne(ctx context.Context, host, family string) LatencyResult {
	result := LatencyResult{Host: host}
	p, err := prepare(ctx, host, family, false, PingDefaultSize)
	if err != nil {
		result.Status = AsError(err).Code
		return result
	}
	defer p.prober.Close()
	result.Address = ipString(p.address)
	result.Path = p.path.Kind
	probe := p.prober.Probe(ctx, 1, DefaultTTL, LatencyTimeout)
	result.Status = probe.Status
	if probe.Status == StatusReply {
		result.RttMs = round(millis(probe.RTT))
	}
	return result
}
