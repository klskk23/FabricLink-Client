package tunnel

import (
	"io"
	"os/exec"
)

// process is a running OpenVPN.
type process struct {
	cmd       *exec.Cmd
	out       io.Reader // stdout+stderr; EOF once the process has exited
	terminate func()    // graceful OS-level stop (SIGTERM / exit event)
	waited    chan error
}

// wait returns the exit status; call once.
func (p *process) wait() error { return <-p.waited }

func (p *process) kill() { _ = p.cmd.Process.Kill() }

// mgmtEndpoint is where OpenVPN's management interface listens.
type mgmtEndpoint struct {
	args                    []string
	network, addr, password string
	cleanup                 func()
}

// startOpenVPN starts bin with args, stdout and stderr combined.
func startOpenVPN(bin string, args []string) (*process, error) {
	cmd, terminate, release, err := newCommand(bin, args)
	if err != nil {
		return nil, err
	}
	pr, pw := io.Pipe()
	cmd.Stdout, cmd.Stderr = pw, pw
	if err := cmd.Start(); err != nil {
		pw.Close()
		release()
		return nil, err
	}
	p := &process{cmd: cmd, out: pr, terminate: func() { _ = terminate(cmd) }, waited: make(chan error, 1)}
	go func() {
		err := cmd.Wait()
		pw.Close()
		release()
		p.waited <- err
	}()
	return p, nil
}
