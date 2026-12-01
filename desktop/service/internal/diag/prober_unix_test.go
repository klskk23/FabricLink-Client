//go:build linux || darwin

package diag

import (
	"net"
	"testing"
	"time"

	"golang.org/x/net/icmp"
	"golang.org/x/net/ipv4"
)

func waitingProber(dst string, seq int) (*icmpProber, chan probeResult) {
	p := &icmpProber{dst: net.ParseIP(dst).To4(), id: 0x4242, waiters: map[int]chan probeResult{},
		sent: map[int]time.Time{}, closed: make(chan struct{})}
	reply := make(chan probeResult, 1)
	p.waiters[seq] = reply
	p.sent[seq] = time.Now().Add(-5 * time.Millisecond)
	return p, reply
}

func quoted(dst net.IP, id, seq int) []byte {
	request, _ := (&icmp.Message{Type: ipv4.ICMPTypeEcho, Body: &icmp.Echo{ID: id, Seq: seq}}).Marshal(nil)
	header := make([]byte, 20)
	header[0], header[9] = 0x45, 1
	copy(header[16:], dst.To4())
	return append(header, request[:8]...)
}

func TestDispatchMatchesOwnReplies(t *testing.T) {
	dst := net.ParseIP("203.0.113.10")
	p, reply := waitingProber("203.0.113.10", 7)

	foreign, _ := (&icmp.Message{Type: ipv4.ICMPTypeEchoReply, Body: &icmp.Echo{ID: 0x1111, Seq: 7}}).Marshal(nil)
	p.dispatch(foreign, dst, 50, time.Now())
	select {
	case <-reply:
		t.Fatal("another process's reply was accepted")
	default:
	}

	own, _ := (&icmp.Message{Type: ipv4.ICMPTypeEchoReply, Body: &icmp.Echo{ID: 0x4242, Seq: 7}}).Marshal(nil)
	// Some platforms include the IPv4 header; its TTL is used when no
	// control message carried one.
	withHeader := append([]byte{0x45, 0, 0, 0, 0, 0, 0, 0, 57, 1, 0, 0, 203, 0, 113, 10, 192, 0, 2, 5}, own...)
	p.dispatch(withHeader, dst, 0, time.Now())
	result := <-reply
	if result.Status != StatusReply || result.TTL != 57 || result.RTT < 5*time.Millisecond || !result.From.Equal(dst) {
		t.Fatalf("reply = %+v", result)
	}

	p, reply = waitingProber("203.0.113.10", 9)
	router := net.ParseIP("198.51.100.1")
	exceeded, _ := (&icmp.Message{Type: ipv4.ICMPTypeTimeExceeded, Body: &icmp.TimeExceeded{Data: quoted(dst, 0x4242, 9)}}).Marshal(nil)
	p.dispatch(exceeded, router, 254, time.Now())
	if result := <-reply; result.Status != StatusTTLExceeded || !result.From.Equal(router) {
		t.Fatalf("time exceeded = %+v", result)
	}

	p, reply = waitingProber("203.0.113.10", 3)
	unreachable, _ := (&icmp.Message{Type: ipv4.ICMPTypeDestinationUnreachable, Body: &icmp.DstUnreach{Data: quoted(net.ParseIP("192.0.2.1"), 0x4242, 3)}}).Marshal(nil)
	p.dispatch(unreachable, router, 254, time.Now())
	select {
	case <-reply:
		t.Fatal("an error about another destination was accepted")
	default:
	}
	unreachable, _ = (&icmp.Message{Type: ipv4.ICMPTypeDestinationUnreachable, Body: &icmp.DstUnreach{Data: quoted(dst, 0x4242, 3)}}).Marshal(nil)
	p.dispatch(unreachable, router, 254, time.Now())
	if result := <-reply; result.Status != StatusUnreachable {
		t.Fatalf("unreachable = %+v", result)
	}
}
