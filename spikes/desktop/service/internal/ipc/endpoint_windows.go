package ipc

import (
	"errors"
	"fmt"
	"log"
	"runtime"
	"unsafe"

	"golang.org/x/sys/windows"
)

// PipeName is the service endpoint. The DACL admits SYSTEM and interactively
// logged-on users only; the service additionally checks the impersonated token.
const PipeName = `\\.\pipe\fabriclink-service`

const pipeSDDL = "D:P(A;;GA;;;SY)(A;;GRGW;;;IU)"

var (
	advapi32                       = windows.NewLazySystemDLL("advapi32.dll")
	kernel32                       = windows.NewLazySystemDLL("kernel32.dll")
	procImpersonateNamedPipeClient = advapi32.NewProc("ImpersonateNamedPipeClient")
	procGetNamedPipeClientPID      = kernel32.NewProc("GetNamedPipeClientProcessId")
)

type pipeConn struct{ h windows.Handle }

func (p *pipeConn) Read(b []byte) (int, error) {
	var n uint32
	err := windows.ReadFile(p.h, b, &n, nil)
	if err == windows.ERROR_MORE_DATA {
		err = nil
	}
	return int(n), err
}

func (p *pipeConn) Write(b []byte) (int, error) {
	var n uint32
	err := windows.WriteFile(p.h, b, &n, nil)
	return int(n), err
}

// Listen serves the named pipe forever.
func Listen(authz Authorizer, h Handler) error {
	sd, err := windows.SecurityDescriptorFromString(pipeSDDL)
	if err != nil {
		return err
	}
	sa := &windows.SecurityAttributes{Length: uint32(unsafe.Sizeof(windows.SecurityAttributes{})), SecurityDescriptor: sd}
	name, _ := windows.UTF16PtrFromString(PipeName)
	first := true
	for {
		mode := uint32(windows.PIPE_ACCESS_DUPLEX)
		if first {
			mode |= windows.FILE_FLAG_FIRST_PIPE_INSTANCE
		}
		hp, err := windows.CreateNamedPipe(name, mode,
			windows.PIPE_TYPE_BYTE|windows.PIPE_READMODE_BYTE|windows.PIPE_WAIT|windows.PIPE_REJECT_REMOTE_CLIENTS,
			windows.PIPE_UNLIMITED_INSTANCES, 4096, 4096, 0, sa)
		if err != nil {
			return fmt.Errorf("CreateNamedPipe: %w", err)
		}
		first = false
		if err := windows.ConnectNamedPipe(hp, nil); err != nil && !errors.Is(err, windows.ERROR_PIPE_CONNECTED) {
			windows.CloseHandle(hp)
			continue
		}
		go func(hp windows.Handle) {
			defer windows.CloseHandle(hp)
			defer windows.DisconnectNamedPipe(hp)
			caller, err := identify(hp)
			if err != nil {
				log.Printf("identify: %v", err)
				return
			}
			serveConn(&pipeConn{hp}, caller, authz, h)
		}(hp)
	}
}

// identify impersonates the pipe client to read its token: user SID/name and
// whether the logon is interactive (member of S-1-5-4).
func identify(hp windows.Handle) (*Caller, error) {
	c := &Caller{}
	var pid uint32
	if r, _, _ := procGetNamedPipeClientPID.Call(uintptr(hp), uintptr(unsafe.Pointer(&pid))); r != 0 {
		c.PID = int(pid)
	}
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()
	if r, _, e := procImpersonateNamedPipeClient.Call(uintptr(hp)); r == 0 {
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
	c.UID = tu.User.Sid.String()
	if acct, dom, _, err := tu.User.Sid.LookupAccount(""); err == nil {
		c.User = dom + `\` + acct
	}
	interactive, _ := windows.CreateWellKnownSid(windows.WinInteractiveSid)
	c.Interactive, _ = tok.IsMember(interactive)
	return c, nil
}

// Dial connects to the service as a client.
func Dial() (*pipeConnClient, error) {
	name, _ := windows.UTF16PtrFromString(PipeName)
	h, err := windows.CreateFile(name, windows.GENERIC_READ|windows.GENERIC_WRITE, 0, nil, windows.OPEN_EXISTING, 0, 0)
	if err != nil {
		return nil, err
	}
	return &pipeConnClient{pipeConn{h}}, nil
}

type pipeConnClient struct{ pipeConn }

func (p *pipeConnClient) Close() error { return windows.CloseHandle(p.h) }
