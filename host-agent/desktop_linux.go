//go:build linux

package main

import (
	"errors"
	"fmt"
	"image"
	"os"
	"os/exec"
	"sync"
	"time"

	"github.com/jezek/xgb"
	"github.com/jezek/xgb/xproto"
	"github.com/jezek/xgb/xtest"

	proto "vpsdeck/shared-proto"
)

type linuxDesktop struct {
	allowXvfb bool
	mu        sync.Mutex
	conn      *xgb.Conn
	root      xproto.Window
	screenW   uint16
	screenH   uint16
	hasXTest  bool
	xvfbCmd   *exec.Cmd
	display   string
	xvfbOn    bool
}

func newDesktopBackend(allowXvfb bool) desktopBackend {
	return &linuxDesktop{allowXvfb: allowXvfb}
}

func (l *linuxDesktop) Probe() proto.DesktopStatus {
	disp := os.Getenv("DISPLAY")
	wayland := os.Getenv("WAYLAND_DISPLAY")
	if disp == "" && wayland == "" {
		msg := "Headless Linux VPS detected; capture disabled (0% CPU)."
		if l.allowXvfb {
			if _, err := exec.LookPath("Xvfb"); err == nil {
				msg = "Headless Linux VPS detected; Xvfb is available on demand."
			}
		}
		return proto.DesktopStatus{
			Available: false,
			Headless:  true,
			Backend:   "none",
			Message:   msg,
		}
	}
	if disp == "" && wayland != "" {
		return proto.DesktopStatus{
			Available: false,
			Headless:  false,
			Backend:   "wayland",
			Message:   "Wayland session detected without XWayland DISPLAY; enable XWayland or Xvfb.",
		}
	}
	return proto.DesktopStatus{
		Available: true,
		Headless:  false,
		Backend:   "x11",
		Message:   "X11 display ready: " + disp,
	}
}

func (l *linuxDesktop) Open(enableXvfb bool) (proto.DesktopStatus, error) {
	l.mu.Lock()
	defer l.mu.Unlock()

	disp := os.Getenv("DISPLAY")
	if disp == "" {
		if !enableXvfb {
			return l.Probe(), nil
		}
		xvfbPath, err := exec.LookPath("Xvfb")
		if err != nil {
			return proto.DesktopStatus{
				Available: false,
				Headless:  true,
				Backend:   "none",
				Message:   "Xvfb not installed on host",
			}, errors.New("Xvfb not installed")
		}
		disp = ":99"
		cmd := exec.Command(xvfbPath, disp, "-screen", "0", "1280x720x24", "-nolisten", "tcp")
		if err := cmd.Start(); err != nil {
			return proto.DesktopStatus{}, fmt.Errorf("start Xvfb: %w", err)
		}
		l.xvfbCmd = cmd
		l.xvfbOn = true
		time.Sleep(250 * time.Millisecond)
	}

	c, err := xgb.NewConnDisplay(disp)
	if err != nil {
		l.closeLocked()
		return proto.DesktopStatus{}, fmt.Errorf("connect X11 (%s): %w", disp, err)
	}
	setup := xproto.Setup(c)
	screen := setup.DefaultScreen(c)

	hasXTest := false
	if err := xtest.Init(c); err == nil {
		hasXTest = true
	}

	l.conn = c
	l.root = screen.Root
	l.screenW = screen.WidthInPixels
	l.screenH = screen.HeightInPixels
	l.hasXTest = hasXTest
	l.display = disp

	backendName := "x11"
	if l.xvfbOn {
		backendName = "xvfb"
	}
	return proto.DesktopStatus{
		Available:  true,
		Headless:   l.xvfbOn,
		XvfbActive: l.xvfbOn,
		Width:      int(l.screenW),
		Height:     int(l.screenH),
		Backend:    backendName,
	}, nil
}

func (l *linuxDesktop) Capture() (*image.RGBA, error) {
	l.mu.Lock()
	defer l.mu.Unlock()
	if l.conn == nil {
		return nil, errors.New("X11 not open")
	}

	reply, err := xproto.GetImage(
		l.conn,
		xproto.ImageFormatZPixmap,
		xproto.Drawable(l.root),
		0, 0,
		l.screenW, l.screenH,
		0xffffffff,
	).Reply()
	if err != nil {
		return nil, err
	}

	w, h := int(l.screenW), int(l.screenH)
	img := image.NewRGBA(image.Rect(0, 0, w, h))
	data := reply.Data
	if len(data) < w*h*4 {
		return nil, errors.New("unexpected X11 image depth (expected 24/32-bit ZPixmap)")
	}
	// X11 ZPixmap on little-endian is BGRA -> convert to RGBA.
	for i := 0; i < w*h*4; i += 4 {
		img.Pix[i] = data[i+2]
		img.Pix[i+1] = data[i+1]
		img.Pix[i+2] = data[i]
		img.Pix[i+3] = 255
	}
	return img, nil
}

func (l *linuxDesktop) InjectMouse(ev proto.MouseEvent) error {
	l.mu.Lock()
	defer l.mu.Unlock()
	if l.conn == nil || !l.hasXTest {
		return nil
	}
	switch ev.Action {
	case "move":
		xtest.FakeInput(l.conn, xproto.MotionNotify, 0, xproto.TimeCurrentTime, l.root, int16(ev.X), int16(ev.Y), 0)
	case "down":
		btn := byte(ev.Button + 1)
		xtest.FakeInput(l.conn, xproto.MotionNotify, 0, xproto.TimeCurrentTime, l.root, int16(ev.X), int16(ev.Y), 0)
		xtest.FakeInput(l.conn, xproto.ButtonPress, btn, xproto.TimeCurrentTime, l.root, 0, 0, 0)
	case "up":
		btn := byte(ev.Button + 1)
		xtest.FakeInput(l.conn, xproto.ButtonRelease, btn, xproto.TimeCurrentTime, l.root, 0, 0, 0)
	case "click":
		btn := byte(ev.Button + 1)
		xtest.FakeInput(l.conn, xproto.MotionNotify, 0, xproto.TimeCurrentTime, l.root, int16(ev.X), int16(ev.Y), 0)
		xtest.FakeInput(l.conn, xproto.ButtonPress, btn, xproto.TimeCurrentTime, l.root, 0, 0, 0)
		xtest.FakeInput(l.conn, xproto.ButtonRelease, btn, xproto.TimeCurrentTime, l.root, 0, 0, 0)
	case "wheel":
		btn := byte(4)
		if ev.DeltaY > 0 {
			btn = 5
		}
		xtest.FakeInput(l.conn, xproto.ButtonPress, btn, xproto.TimeCurrentTime, l.root, 0, 0, 0)
		xtest.FakeInput(l.conn, xproto.ButtonRelease, btn, xproto.TimeCurrentTime, l.root, 0, 0, 0)
	}
	return nil
}

func (l *linuxDesktop) InjectKey(ev proto.KeyEvent) error {
	l.mu.Lock()
	defer l.mu.Unlock()
	if l.conn == nil || !l.hasXTest || ev.Code <= 0 || ev.Code > 255 {
		return nil
	}
	detail := byte(ev.Code)
	switch ev.Action {
	case "down":
		xtest.FakeInput(l.conn, xproto.KeyPress, detail, xproto.TimeCurrentTime, l.root, 0, 0, 0)
	case "up":
		xtest.FakeInput(l.conn, xproto.KeyRelease, detail, xproto.TimeCurrentTime, l.root, 0, 0, 0)
	case "tap":
		xtest.FakeInput(l.conn, xproto.KeyPress, detail, xproto.TimeCurrentTime, l.root, 0, 0, 0)
		xtest.FakeInput(l.conn, xproto.KeyRelease, detail, xproto.TimeCurrentTime, l.root, 0, 0, 0)
	}
	return nil
}

func (l *linuxDesktop) closeLocked() {
	if l.conn != nil {
		l.conn.Close()
		l.conn = nil
	}
	if l.xvfbCmd != nil && l.xvfbCmd.Process != nil {
		_ = l.xvfbCmd.Process.Kill()
		_, _ = l.xvfbCmd.Process.Wait()
		l.xvfbCmd = nil
		l.xvfbOn = false
	}
}

func (l *linuxDesktop) Close() {
	l.mu.Lock()
	defer l.mu.Unlock()
	l.closeLocked()
}
