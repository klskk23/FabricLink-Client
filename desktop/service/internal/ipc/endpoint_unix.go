//go:build darwin || linux

package ipc

import (
	"fmt"
	"net"
	"os"
	"os/user"
	"strconv"
)

// SocketPath is the service endpoint. The socket is world-connectable;
// authorisation is per connection from the kernel-reported peer credentials.
var SocketPath = "/var/run/fabriclink-service.sock"

// Listen serves the Unix socket until the listener fails.
func Listen(authz Authorizer, h Handler) error {
	l, err := ListenUnix(SocketPath)
	if err != nil {
		return err
	}
	return Serve(l, authz, h)
}

// ListenUnix creates the socket, replacing a stale one. It is bound under a
// temporary name and renamed once its mode is set, so clients never see a
// socket they cannot connect to yet.
func ListenUnix(path string) (*net.UnixListener, error) {
	tmp := path + ".new"
	_ = os.Remove(tmp)
	l, err := net.ListenUnix("unix", &net.UnixAddr{Name: tmp, Net: "unix"})
	if err != nil {
		return nil, err
	}
	l.SetUnlinkOnClose(false)
	if err := os.Chmod(tmp, 0o666); err != nil {
		l.Close()
		return nil, err
	}
	if err := os.Rename(tmp, path); err != nil {
		l.Close()
		return nil, err
	}
	return l, nil
}

// Serve accepts connections from l.
func Serve(l *net.UnixListener, authz Authorizer, h Handler) error {
	for {
		c, err := l.AcceptUnix()
		if err != nil {
			return err
		}
		go func() {
			defer c.Close()
			serveConn(c, func() (*Caller, error) { return identify(c) }, authz, h)
		}()
	}
}

func identify(uc *net.UnixConn) (*Caller, error) {
	uid, pid, err := peerCred(uc)
	if err != nil {
		return nil, err
	}
	c := &Caller{ID: strconv.Itoa(uid), PID: pid, Admin: uid == 0}
	c.Name = c.ID
	if u, err := user.LookupId(c.ID); err == nil {
		c.Name = u.Username
	}
	c.Interactive = interactive(uid)
	c.Exe = executable(pid)
	return c, nil
}

// Dial connects to the service as a client.
func Dial() (net.Conn, error) { return DialPath(SocketPath) }

// DialPath connects to a socket at path.
func DialPath(path string) (net.Conn, error) {
	c, err := net.Dial("unix", path)
	if err != nil {
		return nil, fmt.Errorf("cannot reach the FabricLink service (%s): %w", path, err)
	}
	return c, nil
}
