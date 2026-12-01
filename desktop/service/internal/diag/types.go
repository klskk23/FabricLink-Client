// Package diag implements the desktop Diagnostics toolbox: DNS queries,
// ping, traceroute and server-list latency, each labelled with the network
// path it used. The service exposes it over IPC as the diag.* methods; ping
// and traceroute stream their progress as events (see Subscribe).
package diag

import (
	"errors"
	"fmt"
	"time"
)

// Limits. Requests outside a range are rejected, not clamped.
const (
	MaxRuns = 4 // concurrent ping/trace runs

	PingDefaultCount    = 4
	PingMaxCount        = 100
	PingDefaultInterval = time.Second
	PingMinInterval     = 200 * time.Millisecond
	PingMaxInterval     = 10 * time.Second
	PingDefaultSize     = 56
	PingMaxSize         = 1400
	PingDefaultTimeout  = 2 * time.Second
	PingMinTimeout      = 200 * time.Millisecond
	PingMaxTimeout      = 5 * time.Second
	PingMaxDuration     = 10 * time.Minute // continuous runs stop here

	TraceDefaultHops  = 30
	TraceMaxHops      = 64
	TraceProbes       = 3
	TraceProbeTimeout = 1500 * time.Millisecond
	TraceMaxDuration  = 3 * time.Minute
	TraceNameTimeout  = time.Second
	TraceProbeSize    = 32

	DNSServerTimeout = 2 * time.Second
	DNSMaxServers    = 3 // system servers tried in order
	DNSMaxAnswers    = 50
	DNSMaxTextLength = 512
	ResolveTimeout   = 3 * time.Second
	LatencyMaxHosts  = 64
	LatencyParallel  = 8
	LatencyTimeout   = 2 * time.Second
	RunRetention     = 5 * time.Minute
	MaxRetainedRuns  = 32
	DefaultTTL       = 64
	MaxTargetLength  = 253
)

// Error codes. The service returns them as IPC error codes; inside results
// (DNSResult.Error, RunDone.Error) an Error is {"error": code, "message": text}.
const (
	CodeInvalidRequest = "invalid_request"
	CodeInvalidTarget  = "invalid_target"
	CodeNotFound       = "dns_not_found" // the target name does not resolve
	CodeDNSTimeout     = "dns_timeout"   // resolving the target timed out
	CodeDNSError       = "dns_error"     // other resolution failure
	CodeNoAddress      = "no_address"    // no address of the requested family
	CodeNoTunnel       = "no_tunnel_dns" // resolver "tunnel" without pushed DNS
	CodeNoSystemDNS    = "no_system_dns" // no system DNS servers configured
	CodePermission     = "permission"    // ICMP needs privileges the service lacks
	CodeUnsupported    = "unsupported"   // not available on this platform
	CodeTooManyRuns    = "too_many_runs" // MaxRuns already active
	CodeRunNotFound    = "run_not_found" // unknown or expired run id
	CodeInternal       = "internal"
)

// Error is a failure the client can act on.
type Error struct {
	Code    string `json:"error"`
	Message string `json:"message"`
}

func (e *Error) Error() string { return e.Code + ": " + e.Message }

func newError(code, format string, args ...any) *Error {
	return &Error{Code: code, Message: fmt.Sprintf(format, args...)}
}

// AsError converts any error into an *Error.
func AsError(err error) *Error {
	var diag *Error
	if errors.As(err, &diag) {
		return diag
	}
	return &Error{Code: CodeInternal, Message: err.Error()}
}

// Path describes how traffic to a target left this computer.
type Path struct {
	// "tunnel": through the VPN; "local": through a local network
	// interface; "unknown": the route could not be determined.
	Kind      string `json:"kind"`
	Interface string `json:"interface,omitempty"`
	Source    string `json:"source,omitempty"`
	NodeID    string `json:"node_id,omitempty"` // the tunnel's node
	// Forced is true when force_local bound the probe to a local interface.
	Forced bool `json:"forced"`
	// Note explains a force_local request that could not be honoured.
	Note string `json:"note,omitempty"`
}

const (
	PathTunnel  = "tunnel"
	PathLocal   = "local"
	PathUnknown = "unknown"
)

// Probe outcomes shared by ping, traceroute and latency.
const (
	StatusReply       = "reply"        // echo reply from the target
	StatusTimeout     = "timeout"      // nothing within the timeout
	StatusTTLExceeded = "ttl_exceeded" // a router on the way answered (traceroute)
	StatusUnreachable = "unreachable"  // destination/network unreachable
	StatusError       = "error"        // local failure sending the probe
)

func millis(d time.Duration) float64 {
	return float64(d.Microseconds()) / 1000
}
