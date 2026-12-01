package diag

import (
	"math/bits"
	"syscall"

	"golang.org/x/sys/windows"
)

const (
	ipUnicastIf   = 31 // IP_UNICAST_IF, IPPROTO_IP; index in network byte order
	ipv6UnicastIf = 31 // IPV6_UNICAST_IF, IPPROTO_IPV6; index in host byte order
)

// bindControl asks Windows to send through the interface (IP_UNICAST_IF).
// Windows may still choose another route, so callers report the path that
// was actually used; the dialer also binds the interface's source address.
func bindControl(bind *binding, ipv6 bool) func(network, address string, c syscall.RawConn) error {
	if bind == nil {
		return nil
	}
	return func(_, _ string, c syscall.RawConn) error {
		var sockErr error
		if err := c.Control(func(fd uintptr) {
			if ipv6 {
				sockErr = windows.SetsockoptInt(windows.Handle(fd), windows.IPPROTO_IPV6, ipv6UnicastIf, bind.Index)
			} else {
				sockErr = windows.SetsockoptInt(windows.Handle(fd), windows.IPPROTO_IP, ipUnicastIf,
					int(bits.ReverseBytes32(uint32(bind.Index))))
			}
		}); err != nil {
			return err
		}
		return sockErr
	}
}
