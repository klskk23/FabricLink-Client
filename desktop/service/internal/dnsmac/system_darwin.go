//go:build darwin

package dnsmac

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"time"

	"golang.org/x/sys/unix"
)

// journalDirectory and its parent are root-owned with mode 0700; files are 0600.
const journalDirectory = "/Library/Application Support/FabricLink/DNS"

type fileStorage struct {
	directory     string
	activeContext context.Context
	gate          chan struct{}
}
type darwinBackend struct{ commandBackend }

func nativeManager() (*Manager, error) {
	if os.Geteuid() != 0 {
		return nil, errors.New("DNS ownership requires root")
	}
	for _, directory := range []string{filepath.Dir(journalDirectory), journalDirectory} {
		if err := os.Mkdir(directory, 0700); err != nil && !os.IsExist(err) {
			return nil, err
		}
		var stat unix.Stat_t
		if err := unix.Lstat(directory, &stat); err != nil {
			return nil, err
		}
		// A root-owned real directory created with a wider mode (for example
		// by an installer) can safely be tightened; anything else is refused.
		if stat.Mode&unix.S_IFMT == unix.S_IFDIR && stat.Uid == 0 && stat.Mode&0077 != 0 {
			if err := tightenDirectory(directory, &stat); err != nil {
				return nil, err
			}
		}
		if stat.Mode&unix.S_IFMT != unix.S_IFDIR || stat.Uid != 0 || stat.Mode&0077 != 0 {
			return nil, fmt.Errorf("DNS journal directory is not root-protected: %s", directory)
		}
	}
	storage := &fileStorage{directory: journalDirectory, gate: make(chan struct{}, 1)}
	// An upgrade can replace or remove the installed files while a tunnel is
	// active. Keep the read-only snapshot helper beside the protected recovery
	// journal until DNS is restored.
	if err := cacheSnapshotHelper(); err != nil {
		return nil, err
	}
	return &Manager{Storage: storage, Backend: darwinBackend{commandBackend{run: storage.runNative}}}, nil
}

// tightenDirectory sets mode 0700 on a directory opened without following
// symlinks, then refreshes stat from the same descriptor.
func tightenDirectory(directory string, stat *unix.Stat_t) error {
	fd, err := unix.Open(directory, unix.O_RDONLY|unix.O_DIRECTORY|unix.O_NOFOLLOW|unix.O_CLOEXEC, 0)
	if err != nil {
		return err
	}
	defer unix.Close(fd)
	if err = unix.Fchmod(fd, 0700); err != nil {
		return fmt.Errorf("restrict DNS journal directory %s: %w", directory, err)
	}
	return unix.Fstat(fd, stat)
}

func cacheSnapshotHelper() error {
	executable, err := os.Executable()
	if err != nil {
		return err
	}
	source := filepath.Join(filepath.Dir(executable), snapshotBinary)
	// Unit-test executables are not the installed service and use mocked runners.
	if filepath.Base(executable) != serviceBinary {
		return nil
	}
	info, err := os.Lstat(source)
	if err != nil {
		return err
	}
	var stat unix.Stat_t
	if unix.Lstat(source, &stat) != nil || !info.Mode().IsRegular() || stat.Uid != 0 || info.Mode().Perm()&0022 != 0 {
		return errors.New("DNS snapshot helper is not a root-owned regular executable")
	}
	data, err := os.ReadFile(source)
	if err != nil {
		return err
	}
	file, err := os.CreateTemp(journalDirectory, ".snapshot-")
	if err != nil {
		return err
	}
	name := file.Name()
	defer os.Remove(name)
	if _, err = file.Write(data); err == nil {
		err = file.Chmod(0700)
	}
	if err == nil {
		err = file.Sync()
	}
	closeErr := file.Close()
	if err == nil {
		err = closeErr
	}
	if err != nil {
		return err
	}
	return os.Rename(name, filepath.Join(journalDirectory, snapshotBinary))
}

func (s *fileStorage) runNative(executable, input string, args ...string) (string, error) {
	if s.activeContext == nil {
		return "", errors.New("DNS command outside transaction")
	}
	ctx, cancel := context.WithTimeout(s.activeContext, 5*time.Second)
	defer cancel()
	if filepath.Base(executable) == snapshotBinary {
		cached := filepath.Join(s.directory, snapshotBinary)
		if info, err := os.Lstat(cached); err == nil {
			var stat unix.Stat_t
			if unix.Lstat(cached, &stat) != nil || !info.Mode().IsRegular() || stat.Uid != 0 || info.Mode().Perm() != 0700 {
				return "", errors.New("DNS cached helper permissions changed")
			}
			executable = cached
		}
	}
	cmd := exec.CommandContext(ctx, executable, args...)
	cmd.Env = []string{"PATH=/usr/bin:/bin:/usr/sbin:/sbin", "LANG=C", "LC_ALL=C"}
	cmd.Stdin = strings.NewReader(input)
	out, err := cmd.CombinedOutput()
	if err != nil {
		return "", fmt.Errorf("DNS command %s failed: %w: %s", executable, err, strings.TrimSpace(string(out)))
	}
	return string(out), nil
}

func protectedFile(path string, flags int) (*os.File, error) {
	fd, err := unix.Open(path, flags|unix.O_CLOEXEC|unix.O_NOFOLLOW, 0600)
	if err != nil {
		return nil, err
	}
	file := os.NewFile(uintptr(fd), path)
	var stat unix.Stat_t
	if err = unix.Fstat(fd, &stat); err != nil {
		file.Close()
		return nil, err
	}
	if stat.Mode&unix.S_IFMT != unix.S_IFREG || stat.Uid != 0 || stat.Mode&0077 != 0 || stat.Nlink != 1 {
		file.Close()
		return nil, errors.New("DNS journal file is not root-protected")
	}
	return file, nil
}

func (s *fileStorage) Locked(fn func() error) error {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	select {
	case s.gate <- struct{}{}:
	case <-ctx.Done():
		return errors.New("timed out waiting for in-process DNS journal lock")
	}
	defer func() { <-s.gate }()
	// The lock inode is never replaced with the atomically renamed journal.
	file, err := protectedFile(filepath.Join(s.directory, "journal.lock"), unix.O_CREAT|unix.O_RDWR)
	if err != nil {
		return err
	}
	defer file.Close()
	for {
		err = unix.Flock(int(file.Fd()), unix.LOCK_EX|unix.LOCK_NB)
		if err == nil {
			break
		}
		if err != unix.EWOULDBLOCK && err != unix.EAGAIN {
			return err
		}
		if ctx.Err() != nil {
			return errors.New("timed out waiting for DNS journal lock")
		}
		time.Sleep(25 * time.Millisecond)
	}
	defer unix.Flock(int(file.Fd()), unix.LOCK_UN)
	s.activeContext = ctx
	defer func() { s.activeContext = nil }()
	return fn()
}

func (s *fileStorage) Load() (*Journal, error) {
	file, err := protectedFile(filepath.Join(s.directory, "journal.json"), unix.O_RDONLY)
	if errors.Is(err, os.ErrNotExist) {
		return newJournal(), nil
	}
	if err != nil {
		return nil, err
	}
	defer file.Close()
	var j Journal
	if err := json.NewDecoder(file).Decode(&j); err != nil {
		return nil, fmt.Errorf("read DNS recovery journal: %w", err)
	}
	return &j, nil
}

func (s *fileStorage) Save(j *Journal) error {
	data, err := json.Marshal(j)
	if err != nil {
		return err
	}
	file, err := os.CreateTemp(s.directory, ".journal-*")
	if err != nil {
		return err
	}
	name := file.Name()
	defer os.Remove(name)
	if _, err = file.Write(data); err == nil {
		err = file.Sync()
	}
	closeErr := file.Close()
	if err != nil {
		return err
	}
	if closeErr != nil {
		return closeErr
	}
	if err = os.Rename(name, filepath.Join(s.directory, "journal.json")); err != nil {
		return err
	}
	dir, err := os.Open(s.directory)
	if err != nil {
		return err
	}
	defer dir.Close()
	return dir.Sync()
}

// The slice API returns an empty result for a departed PID; the single-record
// API reports EIO for that normal case, indistinguishable from real I/O errors.
func processInfo(pid int) (*unix.KinfoProc, error) {
	infos, err := unix.SysctlKinfoProcSlice("kern.proc.pid", pid)
	if errors.Is(err, unix.ESRCH) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	if len(infos) == 0 {
		return nil, nil
	}
	if len(infos) != 1 || int(infos[0].Proc.P_pid) != pid {
		return nil, errors.New("process identity lookup mismatch")
	}
	if infos[0].Proc.P_stat == 5 {
		return nil, nil
	} // SZOMB has exited.
	return &infos[0], nil
}

func (b darwinBackend) Process(pid int) (*Process, error) {
	if pid <= 1 {
		return nil, errors.New("invalid managed process PID")
	}
	info, err := processInfo(pid)
	if err != nil || info == nil {
		return nil, err
	}
	args, argsErr := unix.SysctlRaw("kern.procargs2", pid)
	// The process can exit (or the PID can be reused) between these queries.
	after, err := processInfo(pid)
	if err != nil || after == nil {
		return nil, err
	}
	if info.Proc.P_starttime != after.Proc.P_starttime {
		return nil, errors.New("process identity changed during lookup")
	}
	if argsErr != nil {
		return nil, argsErr
	}
	if len(args) < 5 {
		return nil, errors.New("missing managed process executable")
	}
	end := bytes.IndexByte(args[4:], 0)
	if end < 0 {
		return nil, errors.New("invalid managed process executable")
	}
	path := string(args[4 : 4+end])
	if resolved, err := filepath.EvalSymlinks(path); err == nil {
		path = resolved
	}
	if !filepath.IsAbs(path) {
		return nil, errors.New("managed process executable is not absolute")
	}
	return &Process{PID: pid, Seconds: info.Proc.P_starttime.Sec, Microseconds: int64(info.Proc.P_starttime.Usec), Executable: path}, nil
}

func (b darwinBackend) Alive(process Process) (bool, error) {
	current, err := b.Process(process.PID)
	return current != nil && *current == process, err
}

func (b darwinBackend) Stop(process Process) error {
	for _, step := range []struct {
		signal unix.Signal
		grace  time.Duration
	}{{unix.SIGINT, 5 * time.Second}, {unix.SIGKILL, 2 * time.Second}} {
		alive, err := b.Alive(process)
		if err != nil || !alive {
			return err
		}
		// Revalidate PID, kernel birth time and executable before EACH signal.
		if err := unix.Kill(process.PID, step.signal); err != nil && !errors.Is(err, unix.ESRCH) {
			return err
		}
		deadline := time.Now().Add(step.grace)
		for time.Now().Before(deadline) {
			alive, err = b.Alive(process)
			if err != nil || !alive {
				return err
			}
			time.Sleep(50 * time.Millisecond)
		}
	}
	return errors.New("managed orphan OpenVPN did not exit before cleanup deadline")
}
