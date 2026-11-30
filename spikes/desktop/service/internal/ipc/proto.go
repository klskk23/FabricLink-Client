// Package ipc carries the spike's local control protocol: one newline-terminated
// JSON request and one JSON response per connection.
package ipc

// Request is sent by an unprivileged client (UI or CLI) to the service.
type Request struct {
	Cmd      string `json:"cmd"` // whoami | connect | status | disconnect
	Profile  string `json:"profile,omitempty"`
	Username string `json:"username,omitempty"`
	Password string `json:"password,omitempty"`
}

// Caller is the identity the service resolved for the peer of a connection.
type Caller struct {
	User        string `json:"user"`
	UID         string `json:"uid"`
	PID         int    `json:"pid"`
	Interactive bool   `json:"interactive"`
	Exe         string `json:"exe,omitempty"`
}

// Response is the service's reply.
type Response struct {
	OK     bool     `json:"ok"`
	Error  string   `json:"error,omitempty"`
	Caller *Caller  `json:"caller,omitempty"`
	State  string   `json:"state,omitempty"` // idle | connecting | connected | exited
	DCO    bool     `json:"dco,omitempty"`
	Owner  string   `json:"owner,omitempty"`
	Log    []string `json:"log,omitempty"`
}
