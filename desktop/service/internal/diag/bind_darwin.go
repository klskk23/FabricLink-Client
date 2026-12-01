package diag

import (
	"syscall"

	"golang.org/x/sys/unix"
)

// bindControl pins a socket to the interface with IP_BOUND_IF/IPV6_BOUND_IF.
func bindControl(bind *binding, ipv6 bool) func(network, address string, c syscall.RawConn) error {
	if bind == nil {
		return nil
	}
	return func(_, _ string, c syscall.RawConn) error {
		var sockErr error
		if err := c.Control(func(fd uintptr) {
			if ipv6 {
				sockErr = unix.SetsockoptInt(int(fd), unix.IPPROTO_IPV6, unix.IPV6_BOUND_IF, bind.Index)
			} else {
				sockErr = unix.SetsockoptInt(int(fd), unix.IPPROTO_IP, unix.IP_BOUND_IF, bind.Index)
			}
		}); err != nil {
			return err
		}
		return sockErr
	}
}
