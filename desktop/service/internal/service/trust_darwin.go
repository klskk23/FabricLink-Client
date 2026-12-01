package service

import (
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"syscall"
	"time"
)

// trustedPrefixes are where the FabricLink package installs the programs
// that may control the service (decisions §8: check the caller's signature).
var trustedPrefixes = []string{
	"/Applications/FabricLink.app/Contents/MacOS/",
	"/Library/FabricLink/",
}

type verdict struct {
	mod  time.Time
	size int64
	err  error
}

var (
	trustMu    sync.Mutex
	trustCache = map[string]verdict{}
)

// trustProgram accepts a caller whose executable is one of ours: installed in
// a FabricLink location, owned by root and not writable by others along the
// way, and carrying a valid code signature (ad-hoc until Developer ID).
func trustProgram(exe string) error {
	if exe == "" {
		return fmt.Errorf("cannot determine the calling program")
	}
	exe = filepath.Clean(exe)
	ok := false
	for _, p := range trustedPrefixes {
		if strings.HasPrefix(exe, p) {
			ok = true
		}
	}
	if !ok {
		return fmt.Errorf("%s is not a FabricLink program", exe)
	}
	fi, err := os.Stat(exe)
	if err != nil {
		return err
	}
	trustMu.Lock()
	v, hit := trustCache[exe]
	trustMu.Unlock()
	if hit && v.mod.Equal(fi.ModTime()) && v.size == fi.Size() {
		return v.err
	}
	err = checkOwnership(exe)
	if err == nil {
		args := []string{"--verify", "--strict"}
		if TeamID != "" {
			// Developer ID signature of our team, not just any valid one.
			args = append(args, "-R=anchor apple generic and certificate leaf[subject.OU] = \""+TeamID+"\"")
		}
		if out, cerr := exec.Command("/usr/bin/codesign", append(args, exe)...).CombinedOutput(); cerr != nil {
			err = fmt.Errorf("%s: invalid code signature: %s", exe, strings.TrimSpace(string(out)))
		}
	}
	trustMu.Lock()
	trustCache[exe] = verdict{fi.ModTime(), fi.Size(), err}
	trustMu.Unlock()
	return err
}

// checkOwnership requires the file and its parent directories to be owned by
// root and not writable by group or others (/Applications, writable by the
// admin group, is accepted: administrators can change the system anyway).
func checkOwnership(path string) error {
	for p := path; p != "/"; p = filepath.Dir(p) {
		fi, err := os.Lstat(p)
		if err != nil {
			return err
		}
		st, ok := fi.Sys().(*syscall.Stat_t)
		if !ok {
			return fmt.Errorf("%s: no ownership information", p)
		}
		if p == "/Applications" {
			continue
		}
		if st.Uid != 0 || fi.Mode().Perm()&0o022 != 0 {
			return fmt.Errorf("%s must be owned by root and not writable by others", p)
		}
	}
	return nil
}
