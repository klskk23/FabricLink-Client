package ipc

import (
	"net"
	"os"
	"syscall"

	"golang.org/x/sys/unix"
)

func peerCred(uc *net.UnixConn) (uid, pid int, err error) {
	raw, err := uc.SyscallConn()
	if err != nil {
		return 0, 0, err
	}
	var serr error
	cerr := raw.Control(func(fd uintptr) {
		var cred *unix.Xucred
		cred, serr = unix.GetsockoptXucred(int(fd), unix.SOL_LOCAL, unix.LOCAL_PEERCRED)
		if serr != nil {
			return
		}
		uid = int(cred.Uid)
		pid, serr = unix.GetsockoptInt(int(fd), unix.SOL_LOCAL, unix.LOCAL_PEERPID)
	})
	if cerr != nil {
		return 0, 0, cerr
	}
	return uid, pid, serr
}

// interactive: the caller owns the console, i.e. is the logged-in GUI user.
func interactive(uid int) bool {
	st, err := os.Stat("/dev/console")
	if err != nil {
		return false
	}
	return int(st.Sys().(*syscall.Stat_t).Uid) == uid
}
