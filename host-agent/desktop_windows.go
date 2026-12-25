//go:build windows

package main

import (
	"errors"
	"image"
	"sync"
	"syscall"
	"unsafe"

	proto "vpsdeck/shared-proto"
)

var (
	modUser32               = syscall.NewLazyDLL("user32.dll")
	modGdi32                = syscall.NewLazyDLL("gdi32.dll")
	procGetSystemMetrics    = modUser32.NewProc("GetSystemMetrics")
	procGetDC               = modUser32.NewProc("GetDC")
	procReleaseDC           = modUser32.NewProc("ReleaseDC")
	procSetCursorPos        = modUser32.NewProc("SetCursorPos")
	procMouseEvent          = modUser32.NewProc("mouse_event")
	procKeybdEvent          = modUser32.NewProc("keybd_event")
	procCreateCompatibleDC  = modGdi32.NewProc("CreateCompatibleDC")
	procCreateCompatibleBmp = modGdi32.NewProc("CreateCompatibleBitmap")
	procSelectObject        = modGdi32.NewProc("SelectObject")
	procBitBlt              = modGdi32.NewProc("BitBlt")
	procGetDIBits           = modGdi32.NewProc("GetDIBits")
	procDeleteObject        = modGdi32.NewProc("DeleteObject")
	procDeleteDC            = modGdi32.NewProc("DeleteDC")
)

const (
	smCXScreen     = 0
	smCYScreen     = 1
	srccopy        = 0x00CC0020
	dibRGBColors   = 0
	mouseLeftDown  = 0x0002
	mouseLeftUp    = 0x0004
	mouseRightDown = 0x0008
	mouseRightUp   = 0x0010
	mouseMidDown   = 0x0020
	mouseMidUp     = 0x0040
	mouseWheel     = 0x0800
	keyeventfKeyUp = 0x0002
)

type bitmapInfoHeader struct {
	BiSize          uint32
	BiWidth         int32
	BiHeight        int32
	BiPlanes        uint16
	BiBitCount      uint16
	BiCompression   uint32
	BiSizeImage     uint32
	BiXPelsPerMeter int32
	BiYPelsPerMeter int32
	BiClrUsed       uint32
	BiClrImportant  uint32
}

type windowsDesktop struct {
	mu     sync.Mutex
	open   bool
	width  int
	height int
}

func newDesktopBackend(_ bool) desktopBackend {
	return &windowsDesktop{}
}

func (w *windowsDesktop) Probe() proto.DesktopStatus {
	cx, _, _ := procGetSystemMetrics.Call(smCXScreen)
	cy, _, _ := procGetSystemMetrics.Call(smCYScreen)
	if cx == 0 || cy == 0 {
		return proto.DesktopStatus{Available: false, Headless: true, Backend: "none", Message: "No active Windows desktop session"}
	}
	return proto.DesktopStatus{
		Available: true,
		Headless:  false,
		Width:     int(cx),
		Height:    int(cy),
		Backend:   "gdi",
	}
}

func (w *windowsDesktop) Open(_ bool) (proto.DesktopStatus, error) {
	st := w.Probe()
	if !st.Available {
		return st, errors.New("desktop session unavailable")
	}
	w.mu.Lock()
	w.open = true
	w.width = st.Width
	w.height = st.Height
	w.mu.Unlock()
	return st, nil
}

func (w *windowsDesktop) Capture() (*image.RGBA, error) {
	w.mu.Lock()
	defer w.mu.Unlock()
	if !w.open || w.width <= 0 || w.height <= 0 {
		return nil, errors.New("windows desktop not open")
	}

	hdcScreen, _, _ := procGetDC.Call(0)
	if hdcScreen == 0 {
		return nil, errors.New("GetDC failed")
	}
	defer procReleaseDC.Call(0, hdcScreen)

	hdcMem, _, _ := procCreateCompatibleDC.Call(hdcScreen)
	if hdcMem == 0 {
		return nil, errors.New("CreateCompatibleDC failed")
	}
	defer procDeleteDC.Call(hdcMem)

	hbm, _, _ := procCreateCompatibleBmp.Call(hdcScreen, uintptr(w.width), uintptr(w.height))
	if hbm == 0 {
		return nil, errors.New("CreateCompatibleBitmap failed")
	}
	defer procDeleteObject.Call(hbm)

	oldObj, _, _ := procSelectObject.Call(hdcMem, hbm)
	defer procSelectObject.Call(hdcMem, oldObj)

	procBitBlt.Call(hdcMem, 0, 0, uintptr(w.width), uintptr(w.height), hdcScreen, 0, 0, srccopy)

	hdr := bitmapInfoHeader{
		BiSize:     uint32(unsafe.Sizeof(bitmapInfoHeader{})),
		BiWidth:    int32(w.width),
		BiHeight:   -int32(w.height), // Top-down DIB
		BiPlanes:   1,
		BiBitCount: 32,
	}
	buf := make([]byte, w.width*w.height*4)
	procGetDIBits.Call(hdcMem, hbm, 0, uintptr(w.height), uintptr(unsafe.Pointer(&buf[0])), uintptr(unsafe.Pointer(&hdr)), dibRGBColors)

	img := image.NewRGBA(image.Rect(0, 0, w.width, w.height))
	for i := 0; i < len(buf); i += 4 {
		img.Pix[i] = buf[i+2]
		img.Pix[i+1] = buf[i+1]
		img.Pix[i+2] = buf[i]
		img.Pix[i+3] = 255
	}
	return img, nil
}

func (w *windowsDesktop) InjectMouse(ev proto.MouseEvent) error {
	procSetCursorPos.Call(uintptr(ev.X), uintptr(ev.Y))
	switch ev.Action {
	case "down":
		procMouseEvent.Call(mouseFlag(ev.Button, true), 0, 0, 0, 0)
	case "up":
		procMouseEvent.Call(mouseFlag(ev.Button, false), 0, 0, 0, 0)
	case "click":
		procMouseEvent.Call(mouseFlag(ev.Button, true), 0, 0, 0, 0)
		procMouseEvent.Call(mouseFlag(ev.Button, false), 0, 0, 0, 0)
	case "wheel":
		procMouseEvent.Call(mouseWheel, 0, 0, uintptr(int32(-ev.DeltaY)), 0)
	}
	return nil
}

func mouseFlag(button int, down bool) uintptr {
	switch button {
	case 2:
		if down {
			return mouseRightDown
		}
		return mouseRightUp
	case 1:
		if down {
			return mouseMidDown
		}
		return mouseMidUp
	default:
		if down {
			return mouseLeftDown
		}
		return mouseLeftUp
	}
}

func (w *windowsDesktop) InjectKey(ev proto.KeyEvent) error {
	if ev.Code <= 0 || ev.Code > 255 {
		return nil
	}
	vk := uintptr(ev.Code)
	switch ev.Action {
	case "down":
		procKeybdEvent.Call(vk, 0, 0, 0)
	case "up":
		procKeybdEvent.Call(vk, 0, keyeventfKeyUp, 0)
	case "tap":
		procKeybdEvent.Call(vk, 0, 0, 0)
		procKeybdEvent.Call(vk, 0, keyeventfKeyUp, 0)
	}
	return nil
}

func (w *windowsDesktop) Close() {
	w.mu.Lock()
	w.open = false
	w.mu.Unlock()
}
