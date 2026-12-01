// Package logbuf keeps the recent connection log in memory, numbered so the
// app can page through it and follow new lines.
package logbuf

import (
	"sync"
	"time"
)

// Entry is one log line.
type Entry struct {
	Seq  uint64    `json:"seq"`
	Time time.Time `json:"time"`
	Line string    `json:"line"`
}

// Buffer is a bounded ring of entries with change notification.
type Buffer struct {
	mu      sync.Mutex
	max     int
	entries []Entry
	next    uint64
	subs    map[chan struct{}]struct{}
	sink    func(Entry)
}

// New returns a buffer keeping the last max entries. sink (optional) also
// receives every entry, e.g. to write the service log.
func New(max int, sink func(Entry)) *Buffer {
	return &Buffer{max: max, next: 1, subs: map[chan struct{}]struct{}{}, sink: sink}
}

// Add appends a line.
func (b *Buffer) Add(line string) {
	b.mu.Lock()
	e := Entry{Seq: b.next, Time: time.Now(), Line: line}
	b.next++
	b.entries = append(b.entries, e)
	if len(b.entries) > b.max {
		b.entries = append(b.entries[:0:0], b.entries[len(b.entries)-b.max:]...)
	}
	for ch := range b.subs {
		select {
		case ch <- struct{}{}:
		default:
		}
	}
	sink := b.sink
	b.mu.Unlock()
	if sink != nil {
		sink(e)
	}
}

// After returns up to limit entries with Seq > after (oldest first).
func (b *Buffer) After(after uint64, limit int) []Entry {
	b.mu.Lock()
	defer b.mu.Unlock()
	out := []Entry{}
	for _, e := range b.entries {
		if e.Seq > after {
			out = append(out, e)
			if limit > 0 && len(out) == limit {
				break
			}
		}
	}
	return out
}

// Tail returns the last n entries.
func (b *Buffer) Tail(n int) []Entry {
	b.mu.Lock()
	defer b.mu.Unlock()
	if n > len(b.entries) {
		n = len(b.entries)
	}
	return append([]Entry{}, b.entries[len(b.entries)-n:]...)
}

// Notify returns a channel signalled (coalesced) after new entries, and a
// function to stop notifications.
func (b *Buffer) Notify() (<-chan struct{}, func()) {
	ch := make(chan struct{}, 1)
	b.mu.Lock()
	b.subs[ch] = struct{}{}
	b.mu.Unlock()
	return ch, func() {
		b.mu.Lock()
		delete(b.subs, ch)
		b.mu.Unlock()
	}
}
