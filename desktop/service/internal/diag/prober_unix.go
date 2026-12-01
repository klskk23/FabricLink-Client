//go:build linux || darwin

package diag

import (
	"context"
	"crypto/rand"
	"encoding/binary"
	"errors"
	"net"
	"os"
	"sync"
	"syscall"
	"time"

	"golang.org/x/net/icmp"
	"golang.org/x/net/ipv4"
	"golang.org/x/net/ipv6"
)

const (
	protocolICMP   = 1
	protocolICMPv6 = 58
)

// icmpProber uses a raw ICMP socket (the service runs as root). Without
// privileges it falls back to an unprivileged datagram ICMP socket, which
// is enough for ping but usually not for traceroute.
type icmpProber struct {
	dst      net.IP
	v6       bool
	id       int
	data     []byte
	datagram bool
	conn     net.PacketConn
	p4       *ipv4.PacketConn
	p6       *ipv6.PacketConn

	sendLock sync.Mutex
	ttl      int

	waitLock sync.Mutex
	waiters  map[int]chan probeResult
	sent     map[int]time.Time

	closeOnce sync.Once
	closed    chan struct{}
}

func openProber(cfg proberConfig) (prober, error) {
	v6 := cfg.Dst.To4() == nil
	var random [2]byte
	_, _ = rand.Read(random[:])
	p := &icmpProber{
		dst:     cfg.Dst,
		v6:      v6,
		id:      int(binary.BigEndian.Uint16(random[:])),
		data:    payload(cfg.Size),
		waiters: map[int]chan probeResult{},
		sent:    map[int]time.Time{},
		closed:  make(chan struct{}),
	}
	network, address := "ip4:icmp", "0.0.0.0"
	if v6 {
		network, address = "ip6:ipv6-icmp", "::"
	}
	if cfg.Bind != nil && cfg.Bind.Source != nil {
		address = cfg.Bind.Source.String()
	}
	config := net.ListenConfig{Control: bindControl(cfg.Bind, v6)}
	conn, err := config.ListenPacket(context.Background(), network, address)
	if err != nil && permissionError(err) && cfg.Bind == nil {
		datagram := "udp4"
		if v6 {
			datagram = "udp6"
		}
		dconn, derr := icmp.ListenPacket(datagram, address)
		if derr != nil {
			return nil, newError(CodePermission, "ICMP needs administrator privileges: %v", err)
		}
		p.datagram = true
		p.conn = dconn
		if v6 {
			p.p6 = dconn.IPv6PacketConn()
		} else {
			p.p4 = dconn.IPv4PacketConn()
		}
	} else if err != nil {
		if permissionError(err) {
			return nil, newError(CodePermission, "ICMP needs administrator privileges: %v", err)
		}
		return nil, newError(CodeInternal, "opening an ICMP socket failed: %v", err)
	} else {
		p.conn = conn
		if v6 {
			p.p6 = ipv6.NewPacketConn(conn)
			_ = p.p6.SetControlMessage(ipv6.FlagHopLimit, true)
		} else {
			p.p4 = ipv4.NewPacketConn(conn)
			_ = p.p4.SetControlMessage(ipv4.FlagTTL, true)
		}
	}
	go p.read()
	return p, nil
}

func permissionError(err error) bool {
	return errors.Is(err, os.ErrPermission) || errors.Is(err, syscall.EPERM) || errors.Is(err, syscall.EACCES)
}

func (p *icmpProber) Close() error {
	p.closeOnce.Do(func() { close(p.closed) })
	return p.conn.Close()
}

func (p *icmpProber) setTTL(ttl int) error {
	if ttl == p.ttl {
		return nil
	}
	var err error
	if p.v6 {
		err = p.p6.SetHopLimit(ttl)
	} else {
		err = p.p4.SetTTL(ttl)
	}
	if err == nil {
		p.ttl = ttl
	}
	return err
}

func (p *icmpProber) Probe(ctx context.Context, seq, ttl int, timeout time.Duration) probeResult {
	seq &= 0xffff
	reply := make(chan probeResult, 1)
	var typ icmp.Type = ipv4.ICMPTypeEcho
	if p.v6 {
		typ = ipv6.ICMPTypeEchoRequest
	}
	message, err := (&icmp.Message{Type: typ, Body: &icmp.Echo{ID: p.id, Seq: seq, Data: p.data}}).Marshal(nil)
	if err != nil {
		return probeResult{Status: StatusError}
	}
	var dst net.Addr = &net.IPAddr{IP: p.dst}
	if p.datagram {
		dst = &net.UDPAddr{IP: p.dst}
	}

	p.waitLock.Lock()
	p.waiters[seq] = reply
	p.waitLock.Unlock()
	defer func() {
		p.waitLock.Lock()
		delete(p.waiters, seq)
		delete(p.sent, seq)
		p.waitLock.Unlock()
	}()

	p.sendLock.Lock()
	err = p.setTTL(ttl)
	if err == nil {
		p.waitLock.Lock()
		p.sent[seq] = time.Now()
		p.waitLock.Unlock()
		_, err = p.conn.WriteTo(message, dst)
	}
	p.sendLock.Unlock()
	if err != nil {
		if errors.Is(err, syscall.EHOSTUNREACH) || errors.Is(err, syscall.ENETUNREACH) {
			return probeResult{Status: StatusUnreachable}
		}
		return probeResult{Status: StatusError}
	}

	timer := time.NewTimer(timeout)
	defer timer.Stop()
	select {
	case result := <-reply:
		return result
	case <-timer.C:
	case <-ctx.Done():
	case <-p.closed:
	}
	return probeResult{Status: StatusTimeout}
}

func (p *icmpProber) read() {
	buffer := make([]byte, 1500)
	for {
		select {
		case <-p.closed:
			return
		default:
		}
		_ = p.conn.SetReadDeadline(time.Now().Add(250 * time.Millisecond))
		var (
			n    int
			from net.Addr
			err  error
			ttl  int
		)
		switch {
		case p.datagram:
			n, from, err = p.conn.ReadFrom(buffer)
		case p.v6:
			var cm *ipv6.ControlMessage
			n, cm, from, err = p.p6.ReadFrom(buffer)
			if cm != nil {
				ttl = cm.HopLimit
			}
		default:
			var cm *ipv4.ControlMessage
			n, cm, from, err = p.p4.ReadFrom(buffer)
			if cm != nil {
				ttl = cm.TTL
			}
		}
		received := time.Now()
		if err != nil {
			var netErr net.Error
			if errors.As(err, &netErr) && netErr.Timeout() {
				continue
			}
			select {
			case <-p.closed:
				return
			default:
			}
			time.Sleep(50 * time.Millisecond)
			continue
		}
		p.dispatch(buffer[:n], addrIP(from), ttl, received)
	}
}

func addrIP(addr net.Addr) net.IP {
	switch a := addr.(type) {
	case *net.IPAddr:
		return a.IP
	case *net.UDPAddr:
		return a.IP
	}
	return nil
}

func (p *icmpProber) dispatch(packet []byte, from net.IP, ttl int, received time.Time) {
	// Some platforms deliver raw IPv4 packets with their header.
	if !p.v6 && len(packet) >= 20 && packet[0]>>4 == 4 {
		headerLength := int(packet[0]&0x0f) * 4
		if headerLength >= 20 && len(packet) > headerLength {
			if ttl == 0 {
				ttl = int(packet[8])
			}
			packet = packet[headerLength:]
		}
	}
	protocol := protocolICMP
	if p.v6 {
		protocol = protocolICMPv6
	}
	message, err := icmp.ParseMessage(protocol, packet)
	if err != nil {
		return
	}

	var (
		seq    int
		status string
	)
	switch body := message.Body.(type) {
	case *icmp.Echo:
		if message.Type != ipv4.ICMPTypeEchoReply && message.Type != ipv6.ICMPTypeEchoReply {
			return
		}
		// Datagram sockets rewrite the identifier and only receive their own replies.
		if !p.datagram && body.ID != p.id {
			return
		}
		if from != nil && !from.Equal(p.dst) {
			return
		}
		seq, status = body.Seq, StatusReply
	case *icmp.TimeExceeded:
		dst, id, s, ok := innerEcho(body.Data, p.v6)
		if !ok || !dst.Equal(p.dst) || !p.datagram && id != p.id {
			return
		}
		seq, status = s, StatusTTLExceeded
	case *icmp.DstUnreach:
		dst, id, s, ok := innerEcho(body.Data, p.v6)
		if !ok || !dst.Equal(p.dst) || !p.datagram && id != p.id {
			return
		}
		seq, status = s, StatusUnreachable
	default:
		return
	}

	p.waitLock.Lock()
	reply, waiting := p.waiters[seq]
	sent := p.sent[seq]
	if waiting {
		delete(p.waiters, seq)
	}
	p.waitLock.Unlock()
	if !waiting {
		return
	}
	reply <- probeResult{Status: status, From: from, RTT: received.Sub(sent), TTL: ttl}
}
