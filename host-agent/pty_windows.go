//go:build windows

package main

import (
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"strings"
	"syscall"
	"unsafe"
)

type platformPTY interface {
	Read(p []byte) (int, error)
	Write(p []byte) (int, error)
	Resize(cols, rows uint16) error
	Signal(sig string) error
	Close() error
}

var (
	modKernel32                          = syscall.NewLazyDLL("kernel32.dll")
	procCreatePseudoConsole              = modKernel32.NewProc("CreatePseudoConsole")
	procResizePseudoConsole              = modKernel32.NewProc("ResizePseudoConsole")
	procClosePseudoConsole               = modKernel32.NewProc("ClosePseudoConsole")
	procInitializeProcThreadAttributeLst = modKernel32.NewProc("InitializeProcThreadAttributeList")
	procUpdateProcThreadAttribute        = modKernel32.NewProc("UpdateProcThreadAttribute")
	procDeleteProcThreadAttributeList    = modKernel32.NewProc("DeleteProcThreadAttributeList")
	procCreateProcessW                   = modKernel32.NewProc("CreateProcessW")
)

const (
	extendedStartupInfoPresent       = 0x00080000
	procThreadAttributePseudoConsole = 0x00020016
)

type coord struct {
	X int16
	Y int16
}

func packCoord(cols, rows uint16) uintptr {
	c := coord{X: int16(cols), Y: int16(rows)}
	return *(*uintptr)(unsafe.Pointer(&c))
}

type startupInfoEx struct {
	StartupInfo   syscall.StartupInfo
	AttributeList uintptr
}

type conPTY struct {
	hpc    syscall.Handle
	inW    *os.File
	outR   *os.File
	proc   syscall.Handle
	thread syscall.Handle
}

type pipeShell struct {
	cmd    *exec.Cmd
	stdin  io.WriteCloser
	stdout io.ReadCloser
}

func startPlatformPTY(shell, _ string, cols, rows uint16, _ bool) (platformPTY, error) {
	if cols == 0 {
		cols = 80
	}
	if rows == 0 {
		rows = 24
	}
	if shell == "" {
		if ps, err := exec.LookPath("powershell.exe"); err == nil {
			shell = ps + " -NoLogo"
		} else {
			shell = "cmd.exe"
		}
	}

	if procCreatePseudoConsole.Find() == nil {
		if cp, err := startConPTY(shell, cols, rows); err == nil {
			return cp, nil
		}
	}
	return startPipeShell(shell)
}

func startConPTY(cmdLine string, cols, rows uint16) (*conPTY, error) {
	inR, inW, err := os.Pipe()
	if err != nil {
		return nil, err
	}
	outR, outW, err := os.Pipe()
	if err != nil {
		_ = inR.Close()
		_ = inW.Close()
		return nil, err
	}

	var hpc syscall.Handle
	hr, _, _ := procCreatePseudoConsole.Call(
		packCoord(cols, rows),
		inR.Fd(),
		outW.Fd(),
		0,
		uintptr(unsafe.Pointer(&hpc)),
	)
	// Child owns the console ends once attached.
	_ = inR.Close()
	_ = outW.Close()
	if hr != 0 {
		_ = inW.Close()
		_ = outR.Close()
		return nil, fmt.Errorf("CreatePseudoConsole failed: 0x%x", hr)
	}

	var attrListSize uintptr
	_, _, _ = procInitializeProcThreadAttributeLst.Call(0, 1, 0, uintptr(unsafe.Pointer(&attrListSize)))
	if attrListSize == 0 {
		procClosePseudoConsole.Call(uintptr(hpc))
		_ = inW.Close()
		_ = outR.Close()
		return nil, errors.New("InitializeProcThreadAttributeList size query failed")
	}

	attrList := make([]byte, attrListSize)
	attrPtr := uintptr(unsafe.Pointer(&attrList[0]))
	r, _, callErr := procInitializeProcThreadAttributeLst.Call(attrPtr, 1, 0, uintptr(unsafe.Pointer(&attrListSize)))
	if r == 0 {
		procClosePseudoConsole.Call(uintptr(hpc))
		_ = inW.Close()
		_ = outR.Close()
		return nil, callErr
	}
	defer procDeleteProcThreadAttributeList.Call(attrPtr)

	r, _, callErr = procUpdateProcThreadAttribute.Call(
		attrPtr,
		0,
		procThreadAttributePseudoConsole,
		uintptr(hpc),
		unsafe.Sizeof(hpc),
		0,
		0,
	)
	if r == 0 {
		procClosePseudoConsole.Call(uintptr(hpc))
		_ = inW.Close()
		_ = outR.Close()
		return nil, callErr
	}

	var siEx startupInfoEx
	siEx.StartupInfo.Cb = uint32(unsafe.Sizeof(siEx))
	siEx.AttributeList = attrPtr

	var pi syscall.ProcessInformation
	cmdUTF16, err := syscall.UTF16PtrFromString(cmdLine)
	if err != nil {
		procClosePseudoConsole.Call(uintptr(hpc))
		_ = inW.Close()
		_ = outR.Close()
		return nil, err
	}

	r, _, callErr = procCreateProcessW.Call(
		0,
		uintptr(unsafe.Pointer(cmdUTF16)),
		0,
		0,
		0,
		extendedStartupInfoPresent,
		0,
		0,
		uintptr(unsafe.Pointer(&siEx)),
		uintptr(unsafe.Pointer(&pi)),
	)
	if r == 0 {
		procClosePseudoConsole.Call(uintptr(hpc))
		_ = inW.Close()
		_ = outR.Close()
		return nil, fmt.Errorf("CreateProcessW ConPTY: %w", callErr)
	}

	return &conPTY{
		hpc:    hpc,
		inW:    inW,
		outR:   outR,
		proc:   pi.Process,
		thread: pi.Thread,
	}, nil
}

func (c *conPTY) Read(p []byte) (int, error)  { return c.outR.Read(p) }
func (c *conPTY) Write(p []byte) (int, error) { return c.inW.Write(p) }

func (c *conPTY) Resize(cols, rows uint16) error {
	hr, _, _ := procResizePseudoConsole.Call(uintptr(c.hpc), packCoord(cols, rows))
	if hr != 0 {
		return fmt.Errorf("ResizePseudoConsole failed: 0x%x", hr)
	}
	return nil
}

func (c *conPTY) Signal(sig string) error {
	switch strings.ToUpper(strings.TrimPrefix(sig, "SIG")) {
	case "INT":
		_, err := c.inW.Write([]byte{0x03})
		return err
	case "KILL", "TERM":
		return syscall.TerminateProcess(c.proc, 1)
	default:
		return nil
	}
}

func (c *conPTY) Close() error {
	_ = syscall.TerminateProcess(c.proc, 0)
	_ = syscall.CloseHandle(c.thread)
	_ = syscall.CloseHandle(c.proc)
	procClosePseudoConsole.Call(uintptr(c.hpc))
	_ = c.inW.Close()
	return c.outR.Close()
}

func startPipeShell(cmdLine string) (*pipeShell, error) {
	parts := strings.Fields(cmdLine)
	if len(parts) == 0 {
		parts = []string{"cmd.exe"}
	}
	cmd := exec.Command(parts[0], parts[1:]...)
	stdin, err := cmd.StdinPipe()
	if err != nil {
		return nil, err
	}
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		return nil, err
	}
	cmd.Stderr = cmd.Stdout
	if err := cmd.Start(); err != nil {
		return nil, err
	}
	return &pipeShell{cmd: cmd, stdin: stdin, stdout: stdout}, nil
}

func (p *pipeShell) Read(b []byte) (int, error)  { return p.stdout.Read(b) }
func (p *pipeShell) Write(b []byte) (int, error) { return p.stdin.Write(b) }
func (p *pipeShell) Resize(_, _ uint16) error    { return nil }
func (p *pipeShell) Signal(sig string) error {
	if strings.EqualFold(sig, "INT") {
		_, err := p.stdin.Write([]byte{0x03})
		return err
	}
	if p.cmd.Process != nil {
		return p.cmd.Process.Kill()
	}
	return nil
}
func (p *pipeShell) Close() error {
	if p.cmd.Process != nil {
		_ = p.cmd.Process.Kill()
		_, _ = p.cmd.Process.Wait()
	}
	_ = p.stdin.Close()
	return p.stdout.Close()
}

func isRootUser() bool {
	// Check membership in Administrators via token elevation probe.
	f, err := os.Open(`\\.\PHYSICALDRIVE0`)
	if err == nil {
		_ = f.Close()
		return true
	}
	return false
}
