//go:build unix

package main

import (
	"fmt"
	"os"
	"os/exec"
	"strings"
	"syscall"

	"github.com/creack/pty"
)

type platformPTY interface {
	Read(p []byte) (int, error)
	Write(p []byte) (int, error)
	Resize(cols, rows uint16) error
	Signal(sig string) error
	Close() error
}

type unixPTY struct {
	ptmx *os.File
	cmd  *exec.Cmd
}

func startPlatformPTY(shell, term string, cols, rows uint16, autoSudo bool) (platformPTY, error) {
	if cols == 0 {
		cols = 80
	}
	if rows == 0 {
		rows = 24
	}
	if term == "" {
		term = "xterm-256color"
	}

	if shell == "" {
		if autoSudo && os.Geteuid() != 0 {
			if sudoPath, err := exec.LookPath("sudo"); err == nil {
				shell = sudoPath
			}
		}
		if shell == "" {
			for _, candidate := range []string{os.Getenv("SHELL"), "/bin/bash", "/bin/zsh", "/bin/sh"} {
				if candidate != "" {
					if _, err := os.Stat(candidate); err == nil {
						shell = candidate
						break
					}
				}
			}
		}
	}

	var cmd *exec.Cmd
	if strings.HasSuffix(shell, "/sudo") || shell == "sudo" {
		cmd = exec.Command(shell, "-i")
	} else {
		cmd = exec.Command(shell)
	}

	env := make([]string, 0, len(os.Environ())+2)
	for _, kv := range os.Environ() {
		if strings.HasPrefix(kv, "TERM=") {
			continue
		}
		env = append(env, kv)
	}
	env = append(env, "TERM="+term, "COLORTERM=truecolor")
	cmd.Env = env

	ptmx, err := pty.StartWithSize(cmd, &pty.Winsize{
		Rows: rows,
		Cols: cols,
	})
	if err != nil {
		return nil, fmt.Errorf("open unix pty (%s): %w", shell, err)
	}
	return &unixPTY{ptmx: ptmx, cmd: cmd}, nil
}

func (u *unixPTY) Read(p []byte) (int, error)  { return u.ptmx.Read(p) }
func (u *unixPTY) Write(p []byte) (int, error) { return u.ptmx.Write(p) }

func (u *unixPTY) Resize(cols, rows uint16) error {
	return pty.Setsize(u.ptmx, &pty.Winsize{Rows: rows, Cols: cols})
}

func (u *unixPTY) Signal(sig string) error {
	if u.cmd.Process == nil {
		return nil
	}
	var s syscall.Signal
	switch strings.ToUpper(strings.TrimPrefix(sig, "SIG")) {
	case "INT":
		s = syscall.SIGINT
	case "TERM":
		s = syscall.SIGTERM
	case "HUP":
		s = syscall.SIGHUP
	case "KILL":
		s = syscall.SIGKILL
	case "QUIT":
		s = syscall.SIGQUIT
	default:
		return fmt.Errorf("unsupported signal: %s", sig)
	}
	// Signal the process group; fallback to direct PID.
	if err := syscall.Kill(-u.cmd.Process.Pid, s); err != nil {
		return u.cmd.Process.Signal(s)
	}
	return nil
}

func (u *unixPTY) Close() error {
	if u.cmd.Process != nil {
		_ = syscall.Kill(-u.cmd.Process.Pid, syscall.SIGHUP)
		_ = u.cmd.Process.Kill()
	}
	err := u.ptmx.Close()
	_, _ = u.cmd.Process.Wait()
	return err
}

func isRootUser() bool {
	return os.Geteuid() == 0
}
