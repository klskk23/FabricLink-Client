// Package ipc is the local transport between the desktop app and the
// privileged service: newline-delimited JSON over a Windows named pipe or a
// Unix socket. The peer is identified by the operating system, never by
// anything it sends.
//
// A connection carries any number of requests. Each request gets exactly one
// response with the same id; after a successful "subscribe" the service also
// pushes events (id 0, "event" set) on that connection.
package ipc

import (
	"encoding/json"
	"errors"
)

// Protocol is bumped on incompatible changes; the app checks it via "hello".
const Protocol = 1

// MaxLine bounds one request (profiles are a few KiB).
const MaxLine = 1 << 20

// MaxInFlight bounds concurrent requests on one connection; a subscription
// occupies one slot for its lifetime.
const MaxInFlight = 8

// Request is one call from the app.
type Request struct {
	ID     int64           `json:"id"`
	Method string          `json:"method"`
	Params json.RawMessage `json:"params,omitempty"`
}

// Message is a response (ID set) or a pushed event (Event set).
type Message struct {
	ID     int64  `json:"id,omitempty"`
	Result any    `json:"result,omitempty"`
	Error  *Error `json:"error,omitempty"`
	Event  string `json:"event,omitempty"`
	Data   any    `json:"data,omitempty"`
}

// Error is a machine-readable failure. Code is stable and localised by the
// app; Message is English detail for logs.
type Error struct {
	Code    string `json:"code"`
	Message string `json:"message"`
	Details any    `json:"details,omitempty"`
}

func (e *Error) Error() string { return e.Code + ": " + e.Message }

// Errorf builds an *Error.
func Errorf(code, msg string) *Error { return &Error{Code: code, Message: msg} }

// AsError converts any error into an *Error ("internal" when untyped).
func AsError(err error) *Error {
	var e *Error
	if errors.As(err, &e) {
		return e
	}
	return &Error{Code: "internal", Message: err.Error()}
}

// Caller is the operating-system identity of the peer process.
type Caller struct {
	// ID is the user's SID (Windows) or uid (Unix).
	ID          string `json:"id"`
	Name        string `json:"name"`
	PID         int    `json:"pid,omitempty"`
	Interactive bool   `json:"interactive"`
	// Exe is the caller's executable (macOS; used to check its signature).
	Exe string `json:"-"`
	// Admin is SYSTEM/root; allowed for maintenance tools.
	Admin bool `json:"-"`
}
