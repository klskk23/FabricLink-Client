package ipc

import (
	"bufio"
	"context"
	"encoding/json"
	"io"
	"log"
	"sync"
)

// Handler serves one request of an authorised caller. Returning a non-nil
// stream makes the connection a subscription: the stream runs until ctx ends
// (the peer disconnected) and pushes events through emit.
type Handler interface {
	Serve(ctx context.Context, c *Caller, method string, params json.RawMessage) (result any, stream func(ctx context.Context, emit func(event string, data any) error), err error)
}

// Authorizer decides whether an identified caller may use the service.
type Authorizer func(c *Caller) error

// Conn serialises writes of one connection.
type conn struct {
	mu  sync.Mutex
	enc *json.Encoder
}

func (c *conn) send(m *Message) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.enc.Encode(m)
}

// serveConn handles one connection. The first request is read before the peer
// is identified: Windows only allows ImpersonateNamedPipeClient after data has
// been read from the pipe.
func serveConn(rw io.ReadWriteCloser, identify func() (*Caller, error), authz Authorizer, h Handler) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	c := &conn{enc: json.NewEncoder(rw)}
	sc := bufio.NewScanner(rw)
	sc.Buffer(make([]byte, 64<<10), MaxLine)
	if !sc.Scan() {
		return
	}
	caller, err := identify()
	if err != nil {
		log.Printf("ipc: cannot identify caller: %v", err)
		_ = c.send(&Message{Error: Errorf("forbidden", "cannot identify caller")})
		return
	}
	if err := authz(caller); err != nil {
		log.Printf("ipc: rejected %s (%s, pid %d): %v", caller.Name, caller.ID, caller.PID, err)
		_ = c.send(&Message{Error: Errorf("forbidden", err.Error())})
		return
	}
	var wg sync.WaitGroup
	defer wg.Wait()
	defer cancel()
	// Requests run concurrently (responses carry their id), so a slow call
	// such as a DNS diagnostic does not hold up status or disconnect.
	sem := make(chan struct{}, MaxInFlight)
	line := sc.Bytes()
	for {
		var req Request
		if err := json.Unmarshal(line, &req); err != nil || req.ID == 0 || req.Method == "" {
			_ = c.send(&Message{ID: req.ID, Error: Errorf("bad_request", "malformed request")})
		} else {
			sem <- struct{}{}
			wg.Add(1)
			go func(req Request) {
				defer wg.Done()
				defer func() { <-sem }()
				if req.Method != "status" && req.Method != "logs" {
					log.Printf("ipc: %s from %s (pid %d)", req.Method, caller.Name, caller.PID)
				}
				res, stream, err := h.Serve(ctx, caller, req.Method, req.Params)
				if err != nil {
					_ = c.send(&Message{ID: req.ID, Error: AsError(err)})
					return
				}
				_ = c.send(&Message{ID: req.ID, Result: res})
				if stream != nil {
					stream(ctx, func(event string, data any) error {
						return c.send(&Message{Event: event, Data: data})
					})
				}
			}(req)
		}
		if !sc.Scan() {
			return
		}
		line = sc.Bytes()
	}
}
