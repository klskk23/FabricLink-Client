// Package service maps IPC methods to the tunnel manager and diagnostics.
//
// Methods (params → result):
//
//	hello                         → {protocol, version, caller}
//	status                        → Status (with is_owner)
//	connect {profile, username, password, node:{id,name}} → Status
//	disconnect                    → Status
//	logs {after, limit}           → {entries}
//	subscribe {logs, diag}        → {} then events "status" (Status), with logs
//	                                "log" (Entry), with diag "diag" ({type, data})
//	diag.targets                  → {targets}
//	diag.dns {target, type, resolver, server, compare, force_local} → DNS result
//	diag.ping {target, count, continuous, interval_ms, size, timeout_ms, family, force_local} → Run
//	diag.trace {target, max_hops, resolve_names, family, force_local} → Run
//	diag.latency {hosts, family}  → {results}
//	diag.run {run_id}             → Run
//	diag.cancel {run_id}          → Run
//
// Any interactive user may read status and logs; only the tunnel's owner may
// change it. Non-owners see that the tunnel is in use and by whom, but not
// which node or its addresses (diag.targets is empty for them).
//
// Ping and traceroute runs belong to the caller that started them: only that
// caller can read or cancel them (others get run_not_found) and receive
// their "diag" events (diagnostics_ping, diagnostics_hop, diagnostics_done).
// diag.dns and diag.latency answer synchronously and may take several
// seconds; other requests on the connection are served meanwhile.
package service

import (
	"context"
	"encoding/json"
	"errors"
	"strings"
	"sync"
	"time"

	"fabriclink/desktop/service/internal/diag"
	"fabriclink/desktop/service/internal/ipc"
	"fabriclink/desktop/service/internal/tunnel"
	"fabriclink/desktop/service/internal/usage"
)

// Version is set at build time.
var Version = "dev"

// TeamID is the Apple Developer Team ID the macOS package is signed with
// (set at build time). When set, macOS callers must carry its signature.
var TeamID = ""

// Service is the IPC handler.
type Service struct {
	M *tunnel.Manager
	// Usage, when set, reports VPN usage for connects that ask for it.
	Usage *usage.Reporter

	diagOnce sync.Once
}

// trustCaller checks the calling program (replaced in tests).
var trustCaller = trustProgram

// Authorize admits administrators, and the interactive console user when
// the calling program is a FabricLink program (checked on macOS).
func Authorize(c *ipc.Caller) error {
	if c.Admin {
		return nil
	}
	if !c.Interactive {
		return errors.New("only the user logged in at this computer may use FabricLink")
	}
	return trustCaller(c.Exe)
}

// StatusView is Status as seen by one caller.
type StatusView struct {
	tunnel.Status
	IsOwner bool `json:"is_owner"`
}

func view(st tunnel.Status, c *ipc.Caller) StatusView {
	v := StatusView{Status: st}
	v.IsOwner = st.Owner != nil && st.Owner.ID == c.ID
	if st.Owner != nil && !v.IsOwner && !c.Admin {
		v.Node, v.TunnelIP, v.Interface, v.Error = nil, "", "", nil
	}
	return v
}

func owner(c *ipc.Caller) tunnel.Owner { return tunnel.Owner{ID: c.ID, Name: c.Name} }

// Serve implements ipc.Handler.
func (s *Service) Serve(ctx context.Context, c *ipc.Caller, method string, params json.RawMessage) (any, func(context.Context, func(string, any) error), error) {
	s.diagOnce.Do(func() { diag.SetTunnelSource(s.diagTunnels) })
	if strings.HasPrefix(method, "diag.") {
		res, err := s.serveDiag(ctx, c, method, params)
		if err != nil {
			return nil, nil, err
		}
		return res, nil, nil
	}
	switch method {
	case "hello":
		return map[string]any{"protocol": ipc.Protocol, "version": Version,
			"caller": map[string]any{"id": c.ID, "name": c.Name}}, nil, nil
	case "status":
		return view(s.M.Status(), c), nil, nil
	case "connect":
		var req struct {
			tunnel.ConnectRequest
			// Telemetry, when the enterprise asks for usage reports.
			Telemetry *usage.Target `json:"telemetry"`
		}
		if err := decode(params, &req); err != nil {
			return nil, nil, err
		}
		st, err := s.M.Connect(owner(c), req.ConnectRequest)
		if err != nil {
			return nil, nil, err
		}
		if s.Usage != nil {
			s.Usage.SetTarget(c.ID, req.Telemetry)
		}
		return view(st, c), nil, nil
	case "usage.conflicts":
		// Other devices of the account on a node (asked before connecting).
		var req struct {
			Telemetry *usage.Target `json:"telemetry"`
			Node      string        `json:"node"`
		}
		if err := decode(params, &req); err != nil {
			return nil, nil, err
		}
		list := []usage.Conflict{}
		if s.Usage != nil {
			cctx, cancel := context.WithTimeout(ctx, 3*time.Second)
			found, err := s.Usage.Conflicts(cctx, c.ID, req.Telemetry, req.Node)
			cancel()
			if err == nil && found != nil {
				list = found
			}
		}
		return map[string]any{"devices": list}, nil, nil
	case "disconnect":
		st, err := s.M.Disconnect(owner(c), c.Admin)
		if err != nil {
			return nil, nil, err
		}
		return view(st, c), nil, nil
	case "logs":
		var p struct {
			After uint64 `json:"after"`
			Limit int    `json:"limit"`
		}
		if err := decode(params, &p); err != nil {
			return nil, nil, err
		}
		if p.Limit <= 0 || p.Limit > 2000 {
			p.Limit = 2000
		}
		return map[string]any{"entries": s.M.Log().After(p.After, p.Limit)}, nil, nil
	case "subscribe":
		var p struct {
			Logs bool `json:"logs"`
			Diag bool `json:"diag"`
		}
		if err := decode(params, &p); err != nil {
			return nil, nil, err
		}
		// Subscribe to diagnostics now so that no event of a run started
		// right after this call is missed.
		var diagCh <-chan diag.Event
		stopDiag := func() {}
		if p.Diag {
			diagCh, stopDiag = diag.Subscribe(c.ID)
		}
		return map[string]any{}, func(ctx context.Context, emit func(string, any) error) {
			defer stopDiag()
			s.stream(ctx, c, p.Logs, diagCh, emit)
		}, nil
	}
	return nil, nil, ipc.Errorf("unknown_method", "unknown method "+method)
}

// serveDiag handles the diag.* methods.
func (s *Service) serveDiag(ctx context.Context, c *ipc.Caller, method string, params json.RawMessage) (any, error) {
	var (
		res any
		err error
	)
	switch method {
	case "diag.targets":
		if st := s.M.Status(); st.Owner != nil && st.Owner.ID != c.ID && !c.Admin {
			return &diag.TargetsResponse{Targets: []diag.QuickTarget{}}, nil
		}
		return diag.QuickTargets(), nil
	case "diag.dns":
		var req diag.DNSRequest
		if err = decodeDiag(params, &req); err == nil {
			res, err = diag.LookupDNS(ctx, req)
		}
	case "diag.ping":
		var req diag.PingRequest
		if err = decodeDiag(params, &req); err == nil {
			res, err = diag.StartPing(ctx, c.ID, req)
		}
	case "diag.trace":
		var req diag.TraceRequest
		if err = decodeDiag(params, &req); err == nil {
			res, err = diag.StartTrace(ctx, c.ID, req)
		}
	case "diag.latency":
		var req diag.LatencyRequest
		if err = decodeDiag(params, &req); err == nil {
			res, err = diag.MeasureLatency(ctx, req)
		}
	case "diag.run", "diag.cancel":
		var p struct {
			RunID string `json:"run_id"`
		}
		if err = decodeDiag(params, &p); err == nil {
			if method == "diag.run" {
				res, err = diag.GetRun(c.ID, p.RunID)
			} else {
				res, err = diag.CancelRun(c.ID, p.RunID)
			}
		}
	default:
		return nil, ipc.Errorf("unknown_method", "unknown method "+method)
	}
	if err != nil {
		return nil, diagError(err)
	}
	return res, nil
}

// diagTunnels lists the connected tunnel for path detection, tunnel DNS and
// quick targets.
func (s *Service) diagTunnels() []diag.Tunnel {
	info := s.M.Tunnel()
	if info == nil {
		return nil
	}
	return []diag.Tunnel{{
		NodeID: info.NodeID, Interface: info.Interface, TunnelIP: info.TunnelIP, Remote: []string{info.Remote},
		RouteGateway: info.RouteGateway, DNSServers: info.DNSServers, Routes: info.Routes,
	}}
}

// diagError turns a diagnostics error into an IPC error with the same code.
func diagError(err error) error {
	var e *diag.Error
	if errors.As(err, &e) {
		return ipc.Errorf(e.Code, e.Message)
	}
	return ipc.AsError(err)
}

// decodeDiag is decode with the diagnostics error code for bad params.
func decodeDiag(params json.RawMessage, v any) error {
	if err := decode(params, v); err != nil {
		return ipc.Errorf(diag.CodeInvalidRequest, ipc.AsError(err).Message)
	}
	return nil
}

// stream pushes status snapshots on change (at most every 200ms), when asked
// new log lines, and the events of the caller's diagnostic runs from diagCh
// (nil when not asked).
func (s *Service) stream(ctx context.Context, c *ipc.Caller, logs bool, diagCh <-chan diag.Event, emit func(string, any) error) {
	stCh, stop := s.M.Notify()
	defer stop()
	var logCh <-chan struct{}
	var lastSeq uint64
	if logs {
		ch, stopLogs := s.M.Log().Notify()
		defer stopLogs()
		logCh = ch
		if tail := s.M.Log().Tail(1); len(tail) > 0 {
			lastSeq = tail[0].Seq
		}
	}
	if emit("status", view(s.M.Status(), c)) != nil {
		return
	}
	tick := time.NewTicker(200 * time.Millisecond)
	defer tick.Stop()
	dirty := false
	for {
		select {
		case <-ctx.Done():
			return
		case <-stCh:
			dirty = true
		case ev := <-diagCh:
			if emit("diag", ev) != nil {
				return
			}
		case <-logCh:
			for _, e := range s.M.Log().After(lastSeq, 500) {
				if emit("log", e) != nil {
					return
				}
				lastSeq = e.Seq
			}
		case <-tick.C:
			if dirty {
				dirty = false
				if emit("status", view(s.M.Status(), c)) != nil {
					return
				}
			}
		}
	}
}

func decode(params json.RawMessage, v any) error {
	if len(params) == 0 {
		return nil
	}
	if err := json.Unmarshal(params, v); err != nil {
		return ipc.Errorf("bad_request", "invalid params: "+err.Error())
	}
	return nil
}
