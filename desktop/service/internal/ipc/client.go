package ipc

import (
	"bufio"
	"encoding/json"
	"fmt"
	"io"
	"sync"
	"sync/atomic"
)

// Client is a Go caller of the service (flctl, tests). The desktop app has its
// own implementation of the same protocol.
type Client struct {
	rw     io.ReadWriteCloser
	enc    *json.Encoder
	wmu    sync.Mutex
	seq    atomic.Int64
	mu     sync.Mutex
	wait   map[int64]chan Message
	events chan Message
	done   chan struct{}
	err    error
}

// NewClient starts reading from rw.
func NewClient(rw io.ReadWriteCloser) *Client {
	c := &Client{rw: rw, enc: json.NewEncoder(rw), wait: map[int64]chan Message{},
		events: make(chan Message, 256), done: make(chan struct{})}
	go c.read()
	return c
}

func (c *Client) read() {
	sc := bufio.NewScanner(c.rw)
	sc.Buffer(make([]byte, 64<<10), MaxLine)
	for sc.Scan() {
		var m Message
		if err := json.Unmarshal(sc.Bytes(), &m); err != nil {
			continue
		}
		if m.Event != "" {
			select {
			case c.events <- m:
			default: // slow consumer: drop; status events are snapshots
			}
			continue
		}
		c.mu.Lock()
		ch := c.wait[m.ID]
		delete(c.wait, m.ID)
		if ch == nil && m.ID == 0 && m.Error != nil {
			// Rejected before any request was matched (forbidden).
			for id, w := range c.wait {
				w <- m
				delete(c.wait, id)
			}
		}
		c.mu.Unlock()
		if ch != nil {
			ch <- m
		}
	}
	c.mu.Lock()
	c.err = sc.Err()
	if c.err == nil {
		c.err = io.EOF
	}
	for id, w := range c.wait {
		close(w)
		delete(c.wait, id)
	}
	c.mu.Unlock()
	close(c.events)
	close(c.done)
}

// Call sends method with params and decodes the result into out (may be nil).
func (c *Client) Call(method string, params, out any) error {
	id := c.seq.Add(1)
	req := Request{ID: id, Method: method}
	if params != nil {
		b, err := json.Marshal(params)
		if err != nil {
			return err
		}
		req.Params = b
	}
	ch := make(chan Message, 1)
	c.mu.Lock()
	if c.err != nil {
		c.mu.Unlock()
		return fmt.Errorf("connection closed: %w", c.err)
	}
	c.wait[id] = ch
	c.mu.Unlock()
	c.wmu.Lock()
	err := c.enc.Encode(&req)
	c.wmu.Unlock()
	if err != nil {
		return err
	}
	m, ok := <-ch
	if !ok {
		return fmt.Errorf("connection closed: %w", c.err)
	}
	if m.Error != nil {
		return m.Error
	}
	if out != nil && m.Result != nil {
		b, _ := json.Marshal(m.Result)
		return json.Unmarshal(b, out)
	}
	return nil
}

// Events delivers pushed events after "subscribe"; closed with the connection.
func (c *Client) Events() <-chan Message { return c.events }

// Close closes the connection.
func (c *Client) Close() error { return c.rw.Close() }
