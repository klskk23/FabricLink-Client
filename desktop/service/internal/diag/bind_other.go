//go:build !linux && !darwin && !windows

package diag

import "syscall"

func bindControl(bind *binding, _ bool) func(network, address string, c syscall.RawConn) error {
	return nil
}
