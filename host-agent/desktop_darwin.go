//go:build darwin

package main

import (
	"bytes"
	"fmt"
	"image"
	"image/draw"
	"image/jpeg"
	"os/exec"
	"sync"

	proto "vpsdeck/shared-proto"
)

type darwinDesktop struct {
	mu   sync.Mutex
	open bool
}

func newDesktopBackend(_ bool) desktopBackend {
	return &darwinDesktop{}
}

func (d *darwinDesktop) Probe() proto.DesktopStatus {
	if _, err := exec.LookPath("/usr/sbin/screencapture"); err != nil {
		return proto.DesktopStatus{
			Available: false,
			Headless:  true,
			Backend:   "none",
			Message:   "macOS screencapture utility unavailable",
		}
	}
	return proto.DesktopStatus{
		Available: true,
		Headless:  false,
		Backend:   "screencapture",
		Message:   "macOS on-demand capture ready (requires Screen Recording permission)",
	}
}

func (d *darwinDesktop) Open(_ bool) (proto.DesktopStatus, error) {
	st := d.Probe()
	if !st.Available {
		return st, nil
	}
	d.mu.Lock()
	d.open = true
	d.mu.Unlock()
	return st, nil
}

func (d *darwinDesktop) Capture() (*image.RGBA, error) {
	d.mu.Lock()
	open := d.open
	d.mu.Unlock()
	if !open {
		return nil, nil
	}

	cmd := exec.Command("/usr/sbin/screencapture", "-x", "-t", "jpg", "-")
	var out bytes.Buffer
	cmd.Stdout = &out
	if err := cmd.Run(); err != nil {
		return nil, fmt.Errorf("screencapture: %w", err)
	}
	img, err := jpeg.Decode(&out)
	if err != nil {
		return nil, err
	}
	b := img.Bounds()
	rgba := image.NewRGBA(b)
	draw.Draw(rgba, b, img, b.Min, draw.Src)
	return rgba, nil
}

func (d *darwinDesktop) InjectMouse(_ proto.MouseEvent) error {
	return nil
}

func (d *darwinDesktop) InjectKey(ev proto.KeyEvent) error {
	if ev.Action != "text" || ev.Key == "" {
		return nil
	}
	script := fmt.Sprintf(`tell application "System Events" to keystroke %q`, ev.Key)
	return exec.Command("/usr/bin/osascript", "-e", script).Run()
}

func (d *darwinDesktop) Close() {
	d.mu.Lock()
	d.open = false
	d.mu.Unlock()
}
