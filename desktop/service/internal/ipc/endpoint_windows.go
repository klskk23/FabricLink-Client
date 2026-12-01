package ipc

import (
	"context"
	"fmt"
	"net"
	"runtime"
	"time"
	"unsafe"

	"github.com/Microsoft/go-winio"
	"golang.org/x/sys/windows"
)

// PipeName is the service endpoint. The DACL admits SYSTEM and interactively
// logged-on users only; the service additionally checks the impersonated token.
// go-winio creates the first instance with FILE_FLAG_FIRST_PIPE_INSTANCE (no
// squatting) and rejects remote clients.
const PipeName = `\\.\pipe\fabriclink-service`

const pipeSDDL = "D:P(A;;GA;;;SY)(A;;GRGW;;;IU)"

var (
	advapi32                       = windows.NewLazySystemDLL("advapi32.dll")
	kernel32                       = windows.NewLazySystemDLL("kernel32.dll")
	procImpersonateNamedPipeClient = advapi32.NewProc("ImpersonateNamedPipeClient")
	procGetNamedPipeClientPID      = kernel32.NewProc("GetNamedPipeClientProcessId")
)

// Listen serves the named pipe until the listener fails.
func Listen(authz Authorizer, h Handler) error {
	l, err := winio.ListenPipe(PipeName, &winio.PipeConfig{
		SecurityDescriptor: pipeSDDL,
		InputBufferSize:    64 << 10,
		OutputBufferSize:   64 << 10,
	})
	if err != nil {
		return fmt.Errorf("listen %s: %w", PipeName, err)
	}
	for {
		c, err := l.Accept()
		if err != nil {
			return err
		}
		go func(c net.Conn) {
			defer c.Close()
			serveConn(c, func() (*Caller, error) { return identify(c) }, authz, h)
		}(c)
	}
}

// identify impersonates the pipe client to read its token: user SID/name and
// whether the logon is interactive (member of S-1-5-4).
func identify(c net.Conn) (*Caller, error) {
	f, ok := c.(interface{ Fd() uintptr })
	if !ok {
		return nil, fmt.Errorf("pipe connection exposes no handle")
	}
	hp := f.Fd()
	caller := &Caller{}
	var pid uint32
	if r, _, _ := procGetNamedPipeClientPID.Call(hp, uintptr(unsafe.Pointer(&pid))); r != 0 {
		caller.PID = int(pid)
	}
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()
	if r, _, e := procImpersonateNamedPipeClient.Call(hp); r == 0 {
		return nil, fmt.Errorf("ImpersonateNamedPipeClient: %v", e)
	}
	var tok windows.Token
	err := windows.OpenThreadToken(windows.CurrentThread(), windows.TOKEN_QUERY, true, &tok)
	windows.RevertToSelf()
	if err != nil {
		return nil, fmt.Errorf("OpenThreadToken: %w", err)
	}
	defer tok.Close()
	tu, err := tok.GetTokenUser()
	if err != nil {
		return nil, err
	}
	caller.ID = tu.User.Sid.String()
	caller.Name = caller.ID
	if acct, dom, _, err := tu.User.Sid.LookupAccount(""); err == nil {
		caller.Name = dom + `\` + acct
	}
	interactive, _ := windows.CreateWellKnownSid(windows.WinInteractiveSid)
	caller.Interactive, _ = tok.IsMember(interactive)
	system, _ := windows.CreateWellKnownSid(windows.WinLocalSystemSid)
	caller.Admin = tu.User.Sid.Equals(system)
	return caller, nil
}

// Dial connects to the service as a client. The identification impersonation
// level lets the service read the caller's token (go-winio's DialPipe uses
// anonymous, which the service would reject).
func Dial() (net.Conn, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	c, err := winio.DialPipeAccessImpLevel(ctx, PipeName, windows.GENERIC_READ|windows.GENERIC_WRITE, winio.PipeImpLevelIdentification)
	if err != nil {
		return nil, fmt.Errorf("cannot reach the FabricLink service: %w", err)
	}
	return c, nil
}
