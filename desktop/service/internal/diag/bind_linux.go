package diag

import (
	"syscall"

	"golang.org/x/sys/unix"
)

// bindControl pins a socket to the interface with SO_BINDTODEVICE.
func bindControl(bind *binding, _ bool) func(network, address string, c syscall.RawConn) error {
	if bind == nil {
		return nil
	}
	return func(_, _ string, c syscall.RawConn) error {
		var sockErr error
		if err := c.Control(func(fd uintptr) {
			sockErr = unix.SetsockoptString(int(fd), unix.SOL_SOCKET, unix.SO_BINDTODEVICE, bind.Interface)
		}); err != nil {
			return err
		}
		return sockErr
	}
}
