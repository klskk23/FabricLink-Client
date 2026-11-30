package ipc

import (
	"bufio"
	"encoding/json"
	"io"
	"log"
)

// Handler serves one authorised request.
type Handler func(c *Caller, r *Request) *Response

// Authorizer decides whether an identified caller may use the service.
type Authorizer func(c *Caller) error

// serveConn reads the request before identifying the peer: Windows only allows
// ImpersonateNamedPipeClient after data has been read from the pipe.
func serveConn(rw io.ReadWriter, identify func() (*Caller, error), authz Authorizer, h Handler) {
	enc := json.NewEncoder(rw)
	line, err := bufio.NewReader(rw).ReadBytes('\n')
	if err != nil && len(line) == 0 {
		return
	}
	caller, err := identify()
	if err != nil {
		log.Printf("identify: %v", err)
		_ = enc.Encode(&Response{Error: "cannot identify caller"})
		return
	}
	if err := authz(caller); err != nil {
		log.Printf("rejected caller %+v: %v", *caller, err)
		_ = enc.Encode(&Response{Error: "forbidden: " + err.Error(), Caller: caller})
		return
	}
	var req Request
	if err := json.Unmarshal(line, &req); err != nil {
		_ = enc.Encode(&Response{Error: "bad request"})
		return
	}
	log.Printf("request %q from %s (pid %d)", req.Cmd, caller.User, caller.PID)
	_ = enc.Encode(h(caller, &req))
}
