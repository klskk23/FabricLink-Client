package ipc

import (
	"fmt"
	"log"
	"net"
	"os"
	"os/exec"
	"os/user"
	"strconv"
	"strings"
	"syscall"

	"golang.org/x/sys/unix"
)

// SocketPath is the service endpoint. The socket itself is world-connectable;
// authorisation is done per connection from the kernel-reported peer credentials.
const SocketPath = "/var/run/fabriclink-service.sock"

// Listen serves the Unix socket forever.
func Listen(authz Authorizer, h Handler) error {
	_ = os.Remove(SocketPath)
	l, err := net.Listen("unix", SocketPath)
	if err != nil {
		return err
	}
	if err := os.Chmod(SocketPath, 0o666); err != nil {
		return err
	}
	for {
		conn, err := l.Accept()
		if err != nil {
			return err
		}
		go func(conn net.Conn) {
			defer conn.Close()
			caller, err := identify(conn.(*net.UnixConn))
			if err != nil {
				log.Printf("identify: %v", err)
				return
			}
			serveConn(conn, caller, authz, h)
		}(conn)
	}
}

// identify reads LOCAL_PEERCRED (getpeereid) and LOCAL_PEERPID, and treats the
// caller as interactive when it owns the console (the logged-in GUI user).
func identify(uc *net.UnixConn) (*Caller, error) {
	raw, err := uc.SyscallConn()
	if err != nil {
		return nil, err
	}
	var cred *unix.Xucred
	var pid int
	var serr error
	_ = raw.Control(func(fd uintptr) {
		cred, serr = unix.GetsockoptXucred(int(fd), unix.SOL_LOCAL, unix.LOCAL_PEERCRED)
		if serr == nil {
			pid, serr = unix.GetsockoptInt(int(fd), unix.SOL_LOCAL, unix.LOCAL_PEERPID)
		}
	})
	if serr != nil {
		return nil, serr
	}
	c := &Caller{UID: strconv.Itoa(int(cred.Uid)), PID: pid}
	if u, err := user.LookupId(c.UID); err == nil {
		c.User = u.Username
	}
	if st, err := os.Stat("/dev/console"); err == nil {
		c.Interactive = st.Sys().(*syscall.Stat_t).Uid == cred.Uid
	}
	if out, err := exec.Command("ps", "-p", strconv.Itoa(pid), "-o", "comm=").Output(); err == nil {
		c.Exe = strings.TrimSpace(string(out))
	}
	return c, nil
}

// Dial connects to the service as a client.
func Dial() (net.Conn, error) {
	c, err := net.Dial("unix", SocketPath)
	if err != nil {
		return nil, fmt.Errorf("dial %s: %w", SocketPath, err)
	}
	return c, nil
}
