package ipc

import (
	"net"
	"os"
	"strconv"

	"golang.org/x/sys/unix"
)

func peerCred(uc *net.UnixConn) (uid, pid int, err error) {
	raw, err := uc.SyscallConn()
	if err != nil {
		return 0, 0, err
	}
	var serr error
	cerr := raw.Control(func(fd uintptr) {
		var cred *unix.Ucred
		cred, serr = unix.GetsockoptUcred(int(fd), unix.SOL_SOCKET, unix.SO_PEERCRED)
		if serr == nil {
			uid, pid = int(cred.Uid), int(cred.Pid)
		}
	})
	if cerr != nil {
		return 0, 0, cerr
	}
	return uid, pid, serr
}

// interactive: Linux is only used for integration tests so far; regular
// accounts (uid >= 1000) count as interactive, system accounts do not.
func interactive(uid int) bool { return uid >= 1000 && uid != 65534 }

func executable(pid int) string {
	p, _ := os.Readlink("/proc/" + strconv.Itoa(pid) + "/exe")
	return p
}
