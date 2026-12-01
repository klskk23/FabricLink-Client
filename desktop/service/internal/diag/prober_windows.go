package diag

import (
	"context"
	"encoding/binary"
	"net"
	"syscall"
	"time"
	"unsafe"

	"golang.org/x/sys/windows"
)

// Windows sends echo requests with the IP Helper API instead of raw
// sockets: IcmpSendEcho2Ex (IPv4) and Icmp6SendEcho2 (IPv6), whose options
// carry the TTL used by traceroute.
var (
	iphlpapi           = windows.NewLazySystemDLL("iphlpapi.dll")
	procIcmpCreateFile = iphlpapi.NewProc("IcmpCreateFile")
	procIcmp6Create    = iphlpapi.NewProc("Icmp6CreateFile")
	procIcmpClose      = iphlpapi.NewProc("IcmpCloseHandle")
	procIcmpSendEcho2  = iphlpapi.NewProc("IcmpSendEcho2Ex")
	procIcmp6SendEcho2 = iphlpapi.NewProc("Icmp6SendEcho2")
)

// IP_STATUS values (ipexport.h). IPv6 reuses the same numbers.
const (
	ipSuccess             = 0
	ipDestNetUnreachable  = 11002
	ipDestHostUnreachable = 11003
	ipDestProtUnreachable = 11004
	ipDestPortUnreachable = 11005
	ipReqTimedOut         = 11010
	ipBadRoute            = 11012
	ipTTLExpiredTransit   = 11013
	ipTTLExpiredReassem   = 11014
)

// ipOptionInformation is IP_OPTION_INFORMATION on 64-bit Windows.
type ipOptionInformation struct {
	Ttl         uint8
	Tos         uint8
	Flags       uint8
	OptionsSize uint8
	OptionsData uintptr
}

// icmpEchoReply is ICMP_ECHO_REPLY on 64-bit Windows (40 bytes).
type icmpEchoReply struct {
	Address       uint32 // IPAddr, network byte order in memory
	Status        uint32
	RoundTripTime uint32
	DataSize      uint16
	Reserved      uint16
	Data          uintptr
	Options       ipOptionInformation
}

// ICMPV6_ECHO_REPLY: IPV6_ADDRESS_EX is byte packed (26 bytes: port,
// flowinfo, 16 address bytes, scope id), then ULONG Status at offset 28 and
// RoundTripTime at offset 32.
const (
	icmp6ReplyAddress = 6
	icmp6ReplyStatus  = 28
	icmp6ReplyRTT     = 32
	icmp6ReplySize    = 36
)

type windowsProber struct {
	dst    net.IP
	source net.IP
	data   []byte
}

func openProber(cfg proberConfig) (prober, error) {
	if err := iphlpapi.Load(); err != nil {
		return nil, newError(CodeUnsupported, "the IP Helper API is unavailable: %v", err)
	}
	p := &windowsProber{dst: cfg.Dst, data: payload(cfg.Size)}
	if cfg.Bind != nil {
		p.source = cfg.Bind.Source
	}
	return p, nil
}

func (p *windowsProber) Close() error { return nil }

func statusOf(code uint32) string {
	switch code {
	case ipSuccess:
		return StatusReply
	case ipTTLExpiredTransit, ipTTLExpiredReassem:
		return StatusTTLExceeded
	case ipDestNetUnreachable, ipDestHostUnreachable, ipDestProtUnreachable, ipDestPortUnreachable, ipBadRoute:
		return StatusUnreachable
	case ipReqTimedOut:
		return StatusTimeout
	}
	return StatusError
}

// Probe blocks in the API for at most timeout; a cancelled context abandons
// the wait. Each probe opens its own handle so probes can run in parallel.
func (p *windowsProber) Probe(ctx context.Context, seq, ttl int, timeout time.Duration) probeResult {
	done := make(chan probeResult, 1)
	go func() { done <- p.send(ttl, timeout) }()
	select {
	case result := <-done:
		return result
	case <-ctx.Done():
		return probeResult{Status: StatusTimeout}
	}
}

func (p *windowsProber) send(ttl int, timeout time.Duration) probeResult {
	if p.dst.To4() != nil {
		return p.send4(ttl, timeout)
	}
	return p.send6(ttl, timeout)
}

func ipAddr(ip net.IP) uint32 {
	if ip = ip.To4(); ip == nil {
		return 0
	}
	return binary.LittleEndian.Uint32(ip) // the in-memory bytes are the address bytes
}

func (p *windowsProber) send4(ttl int, timeout time.Duration) probeResult {
	handle, _, err := procIcmpCreateFile.Call()
	if windows.Handle(handle) == windows.InvalidHandle {
		return probeResult{Status: StatusError}
	}
	defer procIcmpClose.Call(handle)

	options := ipOptionInformation{Ttl: uint8(ttl)}
	reply := make([]byte, int(unsafe.Sizeof(icmpEchoReply{}))+len(p.data)+8+16)
	request := p.data
	if len(request) == 0 {
		request = []byte{0}
	}
	start := time.Now()
	count, _, err := procIcmpSendEcho2.Call(handle, 0, 0, 0,
		uintptr(ipAddr(p.source)), uintptr(ipAddr(p.dst)),
		uintptr(unsafe.Pointer(&request[0])), uintptr(len(p.data)),
		uintptr(unsafe.Pointer(&options)),
		uintptr(unsafe.Pointer(&reply[0])), uintptr(len(reply)), uintptr(timeout.Milliseconds()))
	elapsed := time.Since(start)
	if count == 0 {
		if errno, ok := err.(syscall.Errno); ok {
			return probeResult{Status: statusOf(uint32(errno))}
		}
		return probeResult{Status: StatusError}
	}
	echo := (*icmpEchoReply)(unsafe.Pointer(&reply[0]))
	from := make(net.IP, 4)
	binary.LittleEndian.PutUint32(from, echo.Address)
	rtt := time.Duration(echo.RoundTripTime) * time.Millisecond
	if rtt == 0 && elapsed < time.Millisecond {
		rtt = elapsed
	}
	return probeResult{Status: statusOf(echo.Status), From: from, RTT: rtt, TTL: int(echo.Options.Ttl)}
}

func sockaddr6(ip net.IP) windows.RawSockaddrInet6 {
	addr := windows.RawSockaddrInet6{Family: windows.AF_INET6}
	if ip != nil {
		copy(addr.Addr[:], ip.To16())
	}
	return addr
}

func (p *windowsProber) send6(ttl int, timeout time.Duration) probeResult {
	handle, _, _ := procIcmp6Create.Call()
	if windows.Handle(handle) == windows.InvalidHandle {
		return probeResult{Status: StatusError}
	}
	defer procIcmpClose.Call(handle)

	source := sockaddr6(p.source)
	dst := sockaddr6(p.dst)
	options := ipOptionInformation{Ttl: uint8(ttl)}
	reply := make([]byte, icmp6ReplySize+len(p.data)+8+16)
	request := p.data
	if len(request) == 0 {
		request = []byte{0}
	}
	start := time.Now()
	count, _, err := procIcmp6SendEcho2.Call(handle, 0, 0, 0,
		uintptr(unsafe.Pointer(&source)), uintptr(unsafe.Pointer(&dst)),
		uintptr(unsafe.Pointer(&request[0])), uintptr(len(p.data)),
		uintptr(unsafe.Pointer(&options)),
		uintptr(unsafe.Pointer(&reply[0])), uintptr(len(reply)), uintptr(timeout.Milliseconds()))
	elapsed := time.Since(start)
	if count == 0 {
		if errno, ok := err.(syscall.Errno); ok {
			return probeResult{Status: statusOf(uint32(errno))}
		}
		return probeResult{Status: StatusError}
	}
	from := net.IP(append([]byte{}, reply[icmp6ReplyAddress:icmp6ReplyAddress+16]...))
	status := binary.LittleEndian.Uint32(reply[icmp6ReplyStatus:])
	rtt := time.Duration(binary.LittleEndian.Uint32(reply[icmp6ReplyRTT:])) * time.Millisecond
	if rtt == 0 && elapsed < time.Millisecond {
		rtt = elapsed
	}
	return probeResult{Status: statusOf(status), From: from, RTT: rtt}
}
