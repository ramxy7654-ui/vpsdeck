package main

import (
	"bytes"
	"encoding/binary"
	"encoding/json"
	"image"
	"image/jpeg"
	"net"
	"time"

	proto "vpsdeck/shared-proto"
)

type desktopBackend interface {
	Probe() proto.DesktopStatus
	Open(enableXvfb bool) (proto.DesktopStatus, error)
	Capture() (*image.RGBA, error)
	InjectMouse(ev proto.MouseEvent) error
	InjectKey(ev proto.KeyEvent) error
	Close()
}

// handleDesktopStream runs screen capture STRICTLY on-demand while the Android Desktop tab is open.
// The moment MsgDesktopStop arrives or the stream closes, capture shuts down (0% CPU).
func handleDesktopStream(conn net.Conn, allowXvfb bool) {
	defer conn.Close()

	backend := newDesktopBackend(allowXvfb)
	defer backend.Close()

	// Send initial capability status immediately (no capture started yet).
	_ = proto.WriteJSONFrame(conn, proto.ChannelDesktop, proto.MsgDesktopStatus, proto.FlagNone, backend.Probe())

	stopCh := make(chan struct{})
	active := false

	stopCapture := func() {
		if active {
			close(stopCh)
			stopCh = make(chan struct{})
			active = false
			backend.Close()
		}
	}
	defer stopCapture()

	for {
		frame, err := proto.ReadFrame(conn, 64*1024)
		if err != nil {
			return
		}
		switch frame.Type {
		case proto.MsgDesktopStart:
			var req proto.DesktopStartReq
			_ = frame.DecodeJSON(&req)
			if req.MaxWidth <= 0 {
				req.MaxWidth = 1280
			}
			if req.MaxHeight <= 0 {
				req.MaxHeight = 720
			}
			if req.TargetFPS <= 0 || req.TargetFPS > 30 {
				req.TargetFPS = 12
			}
			if req.Quality <= 0 || req.Quality > 95 {
				req.Quality = 62
			}

			stopCapture()
			status, openErr := backend.Open(req.EnableXvfb && allowXvfb)
			if openErr != nil {
				status.Available = false
				status.Message = openErr.Error()
				_ = proto.WriteJSONFrame(conn, proto.ChannelDesktop, proto.MsgDesktopStatus, proto.FlagError, status)
				continue
			}
			_ = proto.WriteJSONFrame(conn, proto.ChannelDesktop, proto.MsgDesktopStatus, proto.FlagNone, status)
			if !status.Available {
				continue
			}
			active = true
			go runDesktopCaptureLoop(conn, backend, req, stopCh)

		case proto.MsgDesktopStop:
			stopCapture()
			_ = proto.WriteJSONFrame(conn, proto.ChannelDesktop, proto.MsgDesktopStatus, proto.FlagNone, backend.Probe())

		case proto.MsgDesktopMouse:
			var ev proto.MouseEvent
			if frame.DecodeJSON(&ev) == nil && active {
				_ = backend.InjectMouse(ev)
			}

		case proto.MsgDesktopKey:
			var ev proto.KeyEvent
			if frame.DecodeJSON(&ev) == nil && active {
				_ = backend.InjectKey(ev)
			}
		}
	}
}

func runDesktopCaptureLoop(conn net.Conn, backend desktopBackend, req proto.DesktopStartReq, stopCh <-chan struct{}) {
	interval := time.Second / time.Duration(req.TargetFPS)
	ticker := time.NewTicker(interval)
	defer ticker.Stop()

	var prev *image.RGBA
	var seq uint64
	var jpegBuf bytes.Buffer

	for {
		select {
		case <-stopCh:
			return
		case <-ticker.C:
			raw, err := backend.Capture()
			if err != nil || raw == nil {
				continue
			}
			scaled := scaleDownRGBA(raw, req.MaxWidth, req.MaxHeight)
			bounds := scaled.Bounds()

			var dirty image.Rectangle
			isFull := false
			if prev == nil || prev.Bounds() != bounds || seq%60 == 0 {
				dirty = bounds
				isFull = true
			} else {
				dirty = computeDirtyRect(prev, scaled)
				if dirty.Empty() {
					// Zero screen change -> send 0 bytes (adaptive bandwidth saving).
					continue
				}
			}

			sub := scaled.SubImage(dirty)
			jpegBuf.Reset()
			if err := jpeg.Encode(&jpegBuf, sub, &jpeg.Options{Quality: req.Quality}); err != nil {
				continue
			}

			seq++
			hdr := proto.DesktopFrameHeader{
				Seq:        seq,
				IsFull:     isFull,
				X:          dirty.Min.X,
				Y:          dirty.Min.Y,
				W:          dirty.Dx(),
				H:          dirty.Dy(),
				ScreenW:    bounds.Dx(),
				ScreenH:    bounds.Dy(),
				Codec:      "jpeg",
				PayloadLen: jpegBuf.Len(),
			}
			hdrBytes, err := json.Marshal(hdr)
			if err != nil {
				continue
			}
			// Binary payload layout: [hdrLen:2B BE][hdrJSON][jpegBytes]
			packet := make([]byte, 2+len(hdrBytes)+jpegBuf.Len())
			binary.BigEndian.PutUint16(packet[0:2], uint16(len(hdrBytes)))
			copy(packet[2:2+len(hdrBytes)], hdrBytes)
			copy(packet[2+len(hdrBytes):], jpegBuf.Bytes())

			if err := proto.WriteFrame(conn, proto.Frame{
				Channel: proto.ChannelDesktop,
				Type:    proto.MsgDesktopFrame,
				Payload: packet,
			}); err != nil {
				return
			}
			prev = scaled
		}
	}
}

// scaleDownRGBA performs lightweight nearest-neighbor downscaling to fit within maxW x maxH.
func scaleDownRGBA(src *image.RGBA, maxW, maxH int) *image.RGBA {
	sb := src.Bounds()
	sw, sh := sb.Dx(), sb.Dy()
	if sw <= maxW && sh <= maxH {
		return src
	}
	scaleW := float64(maxW) / float64(sw)
	scaleH := float64(maxH) / float64(sh)
	scale := scaleW
	if scaleH < scale {
		scale = scaleH
	}
	dw := int(float64(sw) * scale)
	dh := int(float64(sh) * scale)
	if dw < 1 {
		dw = 1
	}
	if dh < 1 {
		dh = 1
	}

	dst := image.NewRGBA(image.Rect(0, 0, dw, dh))
	for y := 0; y < dh; y++ {
		sy := y * sh / dh
		dstRow := dst.Pix[y*dst.Stride:]
		srcRow := src.Pix[sy*src.Stride:]
		for x := 0; x < dw; x++ {
			sx := x * sw / dw
			si := sx * 4
			di := x * 4
			dstRow[di] = srcRow[si]
			dstRow[di+1] = srcRow[si+1]
			dstRow[di+2] = srcRow[si+2]
			dstRow[di+3] = 255
		}
	}
	return dst
}

// computeDirtyRect finds the tight bounding box of pixels changed by more than a small noise threshold.
func computeDirtyRect(prev, cur *image.RGBA) image.Rectangle {
	b := cur.Bounds()
	w, h := b.Dx(), b.Dy()
	minX, minY := w, h
	maxX, maxY := -1, -1

	const threshold = 10
	// Stride by 2 pixels for fast CPU usage on low-end VPS/PCs.
	for y := 0; y < h; y += 2 {
		pRow := prev.Pix[y*prev.Stride:]
		cRow := cur.Pix[y*cur.Stride:]
		for x := 0; x < w; x += 2 {
			i := x * 4
			dr := absDiff(pRow[i], cRow[i])
			dg := absDiff(pRow[i+1], cRow[i+1])
			db := absDiff(pRow[i+2], cRow[i+2])
			if dr > threshold || dg > threshold || db > threshold {
				if x < minX {
					minX = x
				}
				if y < minY {
					minY = y
				}
				if x > maxX {
					maxX = x
				}
				if y > maxY {
					maxY = y
				}
			}
		}
	}
	if maxX < 0 {
		return image.Rectangle{}
	}
	// Pad slightly for subsampled edge cleanliness.
	minX = max(0, minX-4)
	minY = max(0, minY-4)
	maxX = min(w, maxX+6)
	maxY = min(h, maxY+6)
	return image.Rect(minX, minY, maxX, maxY)
}

func absDiff(a, b uint8) int {
	if a > b {
		return int(a - b)
	}
	return int(b - a)
}
