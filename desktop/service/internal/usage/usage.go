// Package usage reports VPN usage to the FabricLink server for enterprises
// that ask for it (Profiles.telemetry): a session event when the tunnel
// comes up or goes down, and per-minute traffic uploaded every 5 minutes.
// Data waits in memory (at most 24 hours) while the server is unreachable.
// Failures are only logged; reporting never affects the tunnel.
package usage

import (
	"bytes"
	"context"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"fabriclink/desktop/service/internal/tunnel"
)

// Target says where and as whom to report; sent by the app with connect.
type Target struct {
	Server     string `json:"server"`
	Enterprise string `json:"enterprise"`
	Username   string `json:"username"`
}

func (t *Target) valid() error {
	u, err := url.Parse(t.Server)
	if err != nil || u.Host == "" || u.User != nil {
		return errors.New("bad server address")
	}
	// Plain HTTP only to a local test server.
	if u.Scheme != "https" && !(u.Scheme == "http" && isLoopback(u.Hostname())) {
		return errors.New("server must use https")
	}
	if t.Enterprise == "" || t.Username == "" {
		return errors.New("enterprise and username are required")
	}
	return nil
}

func isLoopback(host string) bool {
	ip := net.ParseIP(host)
	return host == "localhost" || (ip != nil && ip.IsLoopback())
}

// Timing.
const (
	UploadEvery  = 5 * time.Minute
	EventDelay   = 3 * time.Second
	MaxQueue     = 24 * 60 // minutes kept while offline
	maxEvents    = 200     // per upload
	maxPerUpload = 26 * 60
)

type event struct {
	T    int64  `json:"t"`
	K    string `json:"k"`
	S    string `json:"s"`
	Node string `json:"node,omitempty"`
	IP   string `json:"ip,omitempty"`
	U    string `json:"u,omitempty"`
}

type minute struct {
	s string
	t int64
	m [4]int64
}

// Device describes this installation at registration.
type Device struct {
	Name          string
	Platform      string
	OSVersion     string
	ClientVersion string
	// SystemID (MachineGuid, hardware UUID, machine-id) makes a reinstall
	// register as the same device; it is only sent hashed (Fingerprint).
	SystemID string
}

// Fingerprint is the SHA-256 the server matches devices by: the system id,
// server, enterprise and VPN username, each followed by a newline. Empty
// without a system id.
func Fingerprint(systemID string, t *Target) string {
	if systemID == "" {
		return ""
	}
	h := sha256.Sum256([]byte(systemID + "\n" + t.Server + "\n" + t.Enterprise + "\n" + t.Username + "\n"))
	return hex.EncodeToString(h[:])
}

// Reporter follows the tunnel and uploads usage.
type Reporter struct {
	Status func() tunnel.Status
	Now    func() time.Time
	HTTP   *http.Client
	Device Device
	// Dir keeps device credentials (one file); empty keeps them in memory.
	Dir string

	mu      sync.Mutex
	target  *Target
	ownerID string
	off     bool // the server said reporting is off for this target

	// current session
	key            string
	minStart       int64
	baseRx, baseTx uint64
	peakRx, peakTx int64
	lastRx, lastTx uint64

	events  []event
	minutes []minute
	due     time.Time // next upload
}

// SetTarget starts (t != nil) or stops reporting for the owner's next
// session. A different enterprise or server drops anything still queued.
func (r *Reporter) SetTarget(ownerID string, t *Target) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if t != nil {
		if err := t.valid(); err != nil {
			log.Printf("usage: not reporting: %v", err)
			t = nil
		}
	}
	if r.target != nil && (t == nil || r.target.Server != t.Server || r.target.Enterprise != t.Enterprise || ownerID != r.ownerID) {
		r.events, r.minutes = nil, nil
	}
	r.target, r.ownerID, r.off = t, ownerID, false
}

// Run samples every second until ctx is cancelled.
func (r *Reporter) Run(ctx context.Context) {
	t := time.NewTicker(time.Second)
	defer t.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-t.C:
			if r.Step() {
				r.Upload(ctx)
			}
		}
	}
}

// Step takes one sample and reports whether an upload is due.
func (r *Reporter) Step() bool {
	st := r.Status()
	now := r.Now()
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.target == nil || r.off {
		r.key = ""
		return false
	}
	up := st.State == tunnel.Connected && st.Owner != nil && st.Owner.ID == r.ownerID
	switch {
	case up && r.key == "":
		r.key = newKey()
		r.minStart = now.Unix() / 60 * 60
		r.baseRx, r.baseTx, r.lastRx, r.lastTx = st.RxBytes, st.TxBytes, st.RxBytes, st.TxBytes
		r.peakRx, r.peakTx = 0, 0
		node := ""
		if st.Node != nil {
			node = st.Node.ID
		}
		r.events = append(r.events, event{T: now.Unix(), K: "up", S: r.key, Node: node, IP: st.TunnelIP, U: r.target.Username})
		r.soon(now)
	case up:
		if st.RxBytes < r.lastRx || st.TxBytes < r.lastTx { // counters restarted
			r.baseRx, r.baseTx = 0, 0
		}
		r.lastRx, r.lastTx = st.RxBytes, st.TxBytes
		r.peakRx = max(r.peakRx, int64(st.RxRate))
		r.peakTx = max(r.peakTx, int64(st.TxRate))
		if m := now.Unix() / 60 * 60; m > r.minStart {
			r.closeMinute()
			r.minStart = m
		}
	case r.key != "":
		r.closeMinute()
		r.events = append(r.events, event{T: now.Unix(), K: "down", S: r.key})
		r.key = ""
		r.soon(now)
	}
	if r.due.IsZero() && len(r.minutes) > 0 {
		r.due = now.Add(UploadEvery)
	}
	return !r.due.IsZero() && !now.Before(r.due)
}

// closeMinute queues the traffic since the start of the current minute.
func (r *Reporter) closeMinute() {
	rx, tx := r.lastRx-r.baseRx, r.lastTx-r.baseTx
	r.minutes = append(r.minutes, minute{s: r.key, t: r.minStart, m: [4]int64{int64(rx), int64(tx), r.peakRx, r.peakTx}})
	if over := len(r.minutes) - MaxQueue; over > 0 {
		r.minutes = r.minutes[over:]
	}
	r.baseRx, r.baseTx, r.peakRx, r.peakTx = r.lastRx, r.lastTx, 0, 0
}

func (r *Reporter) soon(now time.Time) {
	if at := now.Add(EventDelay); r.due.IsZero() || at.Before(r.due) {
		r.due = at
	}
}

type run struct {
	S string     `json:"s"`
	T int64      `json:"t"`
	M [][4]int64 `json:"m"`
}

// Upload sends what is queued; on failure it is kept for the next period.
func (r *Reporter) Upload(ctx context.Context) {
	r.mu.Lock()
	t := r.target
	nev, nmin := min(len(r.events), maxEvents), min(len(r.minutes), maxPerUpload)
	events := append([]event(nil), r.events[:nev]...)
	mins := append([]minute(nil), r.minutes[:nmin]...)
	owner := r.ownerID
	now := r.Now()
	r.due = now.Add(UploadEvery)
	r.mu.Unlock()
	if t == nil || (len(events) == 0 && len(mins) == 0) {
		r.mu.Lock()
		if len(r.minutes) == 0 && len(r.events) == 0 {
			r.due = time.Time{}
		}
		r.mu.Unlock()
		return
	}
	runs := []run{}
	for _, m := range mins {
		if n := len(runs); n > 0 && runs[n-1].S == m.s && runs[n-1].T+int64(len(runs[n-1].M))*60 == m.t {
			runs[n-1].M = append(runs[n-1].M, m.m)
			continue
		}
		runs = append(runs, run{S: m.s, T: m.t, M: [][4]int64{m.m}})
	}
	status, err := r.send(ctx, owner, t, events, runs)
	r.mu.Lock()
	defer r.mu.Unlock()
	switch {
	case err != nil:
		log.Printf("usage: upload: %v", err)
		return
	case status == http.StatusForbidden:
		log.Printf("usage: reporting is off for this enterprise")
		r.off, r.events, r.minutes, r.due = true, nil, nil, time.Time{}
		return
	case status >= 400 && status < 500 && status != http.StatusTooManyRequests:
		// Rejected for good (malformed): drop it rather than retry forever.
		log.Printf("usage: upload rejected (%d); dropping %d events and %d minutes", status, len(events), len(mins))
	case status >= 300:
		log.Printf("usage: upload: HTTP %d", status)
		return
	}
	if r.target != t {
		return // the target changed meanwhile; its queue was dropped
	}
	r.events = r.events[min(nev, len(r.events)):]
	r.minutes = r.minutes[min(nmin, len(r.minutes)):]
	if len(r.events) == 0 && len(r.minutes) == 0 {
		r.due = time.Time{}
	}
}

// send registers when needed and posts one report; it returns the HTTP
// status of the report.
func (r *Reporter) send(ctx context.Context, owner string, t *Target, events []event, runs []run) (int, error) {
	creds, err := r.credentials(ctx, owner, t)
	if err != nil {
		return 0, err
	}
	if creds == nil {
		return http.StatusForbidden, nil
	}
	body := map[string]any{"device": creds.Device, "now": r.Now().Unix(), "username": t.Username,
		"client_version": r.Device.ClientVersion, "os_version": r.Device.OSVersion}
	if len(events) > 0 {
		body["events"] = events
	}
	if len(runs) > 0 {
		body["samples"] = runs
	}
	status, _, err := r.post(ctx, t.Server+"/client/v1/telemetry", creds.Token, body)
	if err != nil {
		return 0, err
	}
	if status == http.StatusNotFound || status == http.StatusUnauthorized {
		// Device forgotten by the server: register again next time.
		r.forget(owner, t)
		return 0, fmt.Errorf("device no longer known (HTTP %d)", status)
	}
	return status, nil
}

// Conflict is another device of the same account on a node.
type Conflict struct {
	Name      string    `json:"name"`
	Platform  string    `json:"platform"`
	StartedAt time.Time `json:"started_at"`
}

// Conflicts asks the server which other devices of t's account are connected
// to node now. Without usage reporting (nil target, reporting off) it
// returns nothing.
func (r *Reporter) Conflicts(ctx context.Context, owner string, t *Target, node string) ([]Conflict, error) {
	if t == nil || node == "" {
		return nil, nil
	}
	if err := t.valid(); err != nil {
		return nil, err
	}
	creds, err := r.credentials(ctx, owner, t)
	if err != nil || creds == nil {
		return nil, err
	}
	status, raw, err := r.post(ctx, t.Server+"/client/v1/conflicts", creds.Token,
		map[string]any{"device": creds.Device, "node": node, "username": t.Username})
	if err != nil {
		return nil, err
	}
	if status == http.StatusNotFound || status == http.StatusUnauthorized {
		r.forget(owner, t)
		return nil, fmt.Errorf("device no longer known (HTTP %d)", status)
	}
	if status != http.StatusOK {
		return nil, nil
	}
	var out struct {
		Devices []Conflict `json:"devices"`
	}
	if err := json.Unmarshal(raw, &out); err != nil {
		return nil, err
	}
	return out.Devices, nil
}

// KickPolls are when (after losing the tunnel) the server is asked whether
// another device took over. OpenVPN waits meanwhile, so the polls are short:
// a device that just connected reports so ~3 s after it is up.
var KickPolls = []time.Duration{0, 3 * time.Second, 6 * time.Second}

// TookOver reports the device that connected to node as the same account
// around the time the tunnel was lost (nodes allow one client per account),
// or nil. It polls for up to ~6 s and is meant for tunnel.Config.BeforeReconnect.
func (r *Reporter) TookOver(owner, node string, lost time.Time) *Conflict {
	r.mu.Lock()
	t := r.target
	same := t != nil && r.ownerID == owner && !r.off
	r.mu.Unlock()
	if !same || node == "" {
		return nil
	}
	start := time.Now()
	for _, at := range KickPolls {
		if d := at - time.Since(start); d > 0 {
			time.Sleep(d)
		}
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		list, err := r.Conflicts(ctx, owner, t, node)
		cancel()
		if err != nil {
			log.Printf("usage: take-over check: %v", err)
			continue
		}
		for _, c := range list {
			if c.StartedAt.After(lost.Add(-2 * time.Minute)) {
				return &c
			}
		}
	}
	return nil
}

type credentials struct {
	Device string `json:"device"`
	Token  string `json:"token"`
}

// credentials returns the device of owner at t, registering it first; nil
// with no error when the server has reporting off.
func (r *Reporter) credentials(ctx context.Context, owner string, t *Target) (*credentials, error) {
	all := r.load()
	key := credKey(owner, t)
	if c, ok := all[key]; ok {
		return &c, nil
	}
	var out credentials
	reg := map[string]any{
		"enterprise": t.Enterprise, "username": t.Username, "name": r.Device.Name, "platform": r.Device.Platform,
		"os_version": r.Device.OSVersion, "client_version": r.Device.ClientVersion,
	}
	if fp := Fingerprint(r.Device.SystemID, t); fp != "" {
		reg["fingerprint"] = fp
	}
	status, raw, err := r.post(ctx, t.Server+"/client/v1/devices", "", reg)
	if err != nil {
		return nil, err
	}
	switch {
	case status == http.StatusForbidden:
		return nil, nil
	case status != http.StatusCreated:
		return nil, fmt.Errorf("register: HTTP %d", status)
	}
	if err := json.Unmarshal(raw, &out); err != nil || out.Device == "" || out.Token == "" {
		return nil, fmt.Errorf("register: bad response")
	}
	all[key] = out
	r.save(all)
	return &out, nil
}

func (r *Reporter) forget(owner string, t *Target) {
	all := r.load()
	delete(all, credKey(owner, t))
	r.save(all)
}

// credKey: one device per OS user, server, enterprise and VPN account.
func credKey(owner string, t *Target) string {
	h := sha256.Sum256([]byte(owner + "\x00" + t.Server + "\x00" + t.Enterprise + "\x00" + t.Username))
	return hex.EncodeToString(h[:16])
}

var (
	memMu    sync.Mutex
	memCreds = map[string]credentials{}
)

func (r *Reporter) path() string { return filepath.Join(r.Dir, "devices.json") }

func (r *Reporter) load() map[string]credentials {
	out := map[string]credentials{}
	if r.Dir == "" {
		memMu.Lock()
		for k, v := range memCreds {
			out[k] = v
		}
		memMu.Unlock()
		return out
	}
	if b, err := os.ReadFile(r.path()); err == nil {
		_ = json.Unmarshal(b, &out)
	}
	return out
}

func (r *Reporter) save(all map[string]credentials) {
	if r.Dir == "" {
		memMu.Lock()
		memCreds = all
		memMu.Unlock()
		return
	}
	b, _ := json.Marshal(all)
	tmp := r.path() + ".tmp"
	if err := os.WriteFile(tmp, b, 0o600); err != nil {
		log.Printf("usage: save device: %v", err)
		return
	}
	if err := os.Rename(tmp, r.path()); err != nil {
		log.Printf("usage: save device: %v", err)
	}
}

func (r *Reporter) post(ctx context.Context, u, token string, body any) (int, []byte, error) {
	raw, err := json.Marshal(body)
	if err != nil {
		return 0, nil, err
	}
	ctx, cancel := context.WithTimeout(ctx, 30*time.Second)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, u, bytes.NewReader(raw))
	if err != nil {
		return 0, nil, err
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("User-Agent", "FabricLink/"+r.Device.ClientVersion+" ("+r.Device.Platform+"; service)")
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	resp, err := r.HTTP.Do(req)
	if err != nil {
		var ue *url.Error
		if errors.As(err, &ue) {
			err = ue.Err
		}
		return 0, nil, err
	}
	defer resp.Body.Close()
	var buf bytes.Buffer
	_, _ = buf.ReadFrom(http.MaxBytesReader(nil, resp.Body, 64<<10))
	return resp.StatusCode, buf.Bytes(), nil
}

func newKey() string {
	b := make([]byte, 8)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

// Hostname is the device name reported at registration.
func Hostname() string {
	h, _ := os.Hostname()
	h = strings.TrimSpace(h)
	if i := strings.IndexByte(h, '.'); i > 0 {
		h = h[:i]
	}
	if h == "" {
		h = "unknown"
	}
	return h
}
