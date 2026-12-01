package diag

import (
	"context"
	"encoding/binary"
	"net"
	"time"
)

type probeResult struct {
	Status string
	From   net.IP
	RTT    time.Duration
	TTL    int // TTL/hop limit of the reply, 0 when unknown
}

// prober sends ICMP echo requests to one destination. Probe may be called
// concurrently with distinct sequence numbers; probes that run at the same
// time must use the same ttl.
type prober interface {
	Probe(ctx context.Context, seq, ttl int, timeout time.Duration) probeResult
	Close() error
}

type proberConfig struct {
	Dst  net.IP
	Size int // payload bytes
	Bind *binding
}

// newProber opens a platform prober; tests replace it.
var newProber = openProber

func payload(size int) []byte {
	data := make([]byte, size)
	for i := range data {
		data[i] = byte('a' + i%23)
	}
	return data
}

// innerEcho reads the echo request quoted in an ICMP error: the original IP
// header followed by the first 8 bytes of our ICMP message.
func innerEcho(data []byte, v6 bool) (dst net.IP, id, seq int, ok bool) {
	if v6 {
		if len(data) < 48 || data[0]>>4 != 6 || data[6] != 58 || data[40] != 128 {
			return nil, 0, 0, false
		}
		return net.IP(append([]byte{}, data[24:40]...)), int(binary.BigEndian.Uint16(data[44:])),
			int(binary.BigEndian.Uint16(data[46:])), true
	}
	if len(data) < 20 || data[0]>>4 != 4 {
		return nil, 0, 0, false
	}
	headerLength := int(data[0]&0x0f) * 4
	if headerLength < 20 || len(data) < headerLength+8 || data[9] != 1 || data[headerLength] != 8 {
		return nil, 0, 0, false
	}
	return net.IP(append([]byte{}, data[16:20]...)), int(binary.BigEndian.Uint16(data[headerLength+4:])),
		int(binary.BigEndian.Uint16(data[headerLength+6:])), true
}
