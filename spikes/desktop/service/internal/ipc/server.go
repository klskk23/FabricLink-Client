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

func serveConn(rw io.ReadWriter, caller *Caller, authz Authorizer, h Handler) {
	enc := json.NewEncoder(rw)
	if err := authz(caller); err != nil {
		log.Printf("rejected caller %+v: %v", *caller, err)
		_ = enc.Encode(&Response{Error: "forbidden: " + err.Error(), Caller: caller})
		return
	}
	line, err := bufio.NewReader(rw).ReadBytes('\n')
	if err != nil && len(line) == 0 {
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
