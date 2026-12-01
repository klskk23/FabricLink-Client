package diag

import "sync"

// Event types of a run, in Event.Type.
const (
	EventPing = "diagnostics_ping" // data: PingReply
	EventHop  = "diagnostics_hop"  // data: TraceHop
	EventDone = "diagnostics_done" // data: RunDone
)

// Event is one progress update of a ping or traceroute.
type Event struct {
	Type string `json:"type"`
	Data any    `json:"data"`
}

const subscriberBuffer = 64

type subscriber struct {
	owner string
	ch    chan Event
}

// broadcaster delivers run events to the subscribers of the run's owner.
// Sends never block: a subscriber that falls behind misses events and can
// catch up with GetRun.
type broadcaster struct {
	lock sync.Mutex
	subs map[*subscriber]struct{}
}

var events = &broadcaster{subs: map[*subscriber]struct{}{}}

// Subscribe returns the events of owner's runs until cancel is called.
func Subscribe(owner string) (<-chan Event, func()) {
	return events.subscribe(owner)
}

func (b *broadcaster) subscribe(owner string) (<-chan Event, func()) {
	s := &subscriber{owner: owner, ch: make(chan Event, subscriberBuffer)}
	b.lock.Lock()
	b.subs[s] = struct{}{}
	b.lock.Unlock()
	var once sync.Once
	return s.ch, func() {
		once.Do(func() {
			b.lock.Lock()
			delete(b.subs, s)
			b.lock.Unlock()
		})
	}
}

func (b *broadcaster) publish(owner, kind string, data any) {
	b.lock.Lock()
	defer b.lock.Unlock()
	for s := range b.subs {
		if s.owner != owner {
			continue
		}
		select {
		case s.ch <- Event{Type: kind, Data: data}:
		default:
		}
	}
}
