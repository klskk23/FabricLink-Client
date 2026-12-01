// Package service maps IPC methods to the tunnel manager.
//
// Methods (params → result):
//
//	hello                         → {protocol, version, caller}
//	status                        → Status (with is_owner)
//	connect {profile, username, password, node:{id,name}} → Status
//	disconnect                    → Status
//	logs {after, limit}           → {entries}
//	subscribe {logs}              → {} then events "status" (Status) and, with logs, "log" (Entry)
//
// Any interactive user may read status and logs; only the tunnel's owner may
// change it. Non-owners see that the tunnel is in use and by whom, but not
// which node or its addresses.
package service

import (
	"context"
	"encoding/json"
	"errors"
	"time"

	"fabriclink/desktop/service/internal/ipc"
	"fabriclink/desktop/service/internal/tunnel"
)

// Version is set at build time.
var Version = "dev"

// Service is the IPC handler.
type Service struct {
	M *tunnel.Manager
}

// Authorize admits the interactive console user and administrators.
func Authorize(c *ipc.Caller) error {
	if c.Interactive || c.Admin {
		return nil
	}
	return errors.New("only the user logged in at this computer may use FabricLink")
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
	switch method {
	case "hello":
		return map[string]any{"protocol": ipc.Protocol, "version": Version,
			"caller": map[string]any{"id": c.ID, "name": c.Name}}, nil, nil
	case "status":
		return view(s.M.Status(), c), nil, nil
	case "connect":
		var req tunnel.ConnectRequest
		if err := decode(params, &req); err != nil {
			return nil, nil, err
		}
		st, err := s.M.Connect(owner(c), req)
		if err != nil {
			return nil, nil, err
		}
		return view(st, c), nil, nil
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
		}
		if err := decode(params, &p); err != nil {
			return nil, nil, err
		}
		return map[string]any{}, func(ctx context.Context, emit func(string, any) error) { s.stream(ctx, c, p.Logs, emit) }, nil
	}
	return nil, nil, ipc.Errorf("unknown_method", "unknown method "+method)
}

// stream pushes status snapshots on change (at most every 200ms) and, when
// asked, new log lines.
func (s *Service) stream(ctx context.Context, c *ipc.Caller, logs bool, emit func(string, any) error) {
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
