package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"path/filepath"
	"runtime"
	"sort"
	"strings"
	"unicode/utf8"

	proto "vpsdeck/shared-proto"
)

const maxEditorReadBytes = 10 * 1024 * 1024 // 10 MiB safety limit for in-app Sora Editor

func handleFileOpsStream(conn net.Conn) {
	defer conn.Close()

	for {
		frame, err := proto.ReadFrame(conn, proto.MaxFramePayload)
		if err != nil {
			return
		}
		switch frame.Type {
		case proto.MsgFileListReq:
			handleFileList(conn, frame)
		case proto.MsgFileStatReq:
			handleFileStat(conn, frame)
		case proto.MsgFileMkdirReq:
			handleFileMkdir(conn, frame)
		case proto.MsgFileRenameReq:
			handleFileRename(conn, frame)
		case proto.MsgFileCopyMoveReq:
			handleFileCopyMove(conn, frame)
		case proto.MsgFileChmodReq:
			handleFileChmod(conn, frame)
		case proto.MsgFileDeleteReq:
			handleFileDelete(conn, frame)
		case proto.MsgFileReadReq:
			handleFileRead(conn, frame)
		case proto.MsgFileWriteReq:
			handleFileWrite(conn, frame)
		case proto.MsgFileTransferStart:
			handleFileTransfer(conn, frame)
			return // One dedicated stream per chunked transfer prevents head-of-line blocking
		default:
			sendFileError(conn, "unsupported file operation")
		}
	}
}

func sendFileError(w io.Writer, msg string) {
	_ = proto.WriteJSONFrame(w, proto.ChannelFileOps, proto.MsgFileOpResult, proto.FlagError, proto.FileOpResult{
		OK:    false,
		Error: msg,
	})
}

func handleFileList(w io.Writer, frame proto.Frame) {
	var req proto.FileListReq
	if err := frame.DecodeJSON(&req); err != nil {
		sendFileError(w, "invalid list request")
		return
	}
	roots := listFilesystemRoots()
	dir := strings.TrimSpace(req.Path)
	if dir == "" {
		dir = roots[0]
	}
	dir = filepath.Clean(dir)

	dirEntries, err := os.ReadDir(dir)
	if err != nil {
		sendFileError(w, err.Error())
		return
	}

	queryLower := strings.ToLower(strings.TrimSpace(req.Query))
	entries := make([]proto.FileEntry, 0, len(dirEntries))
	for _, de := range dirEntries {
		name := de.Name()
		if !req.ShowHidden && isHiddenName(name) {
			continue
		}
		if queryLower != "" && !strings.Contains(strings.ToLower(name), queryLower) {
			continue
		}
		full := filepath.Join(dir, name)
		linfo, lerr := os.Lstat(full)
		if lerr != nil {
			continue
		}
		isSym := linfo.Mode()&os.ModeSymlink != 0
		isDir := linfo.IsDir()
		var linkTarget string
		if isSym {
			linkTarget, _ = os.Readlink(full)
			if targetInfo, terr := os.Stat(full); terr == nil {
				isDir = targetInfo.IsDir()
			}
		}
		owner, group := fileOwnerGroup(linfo)
		entries = append(entries, proto.FileEntry{
			Name:       name,
			Path:       full,
			IsDir:      isDir,
			IsSymlink:  isSym,
			LinkTarget: linkTarget,
			Size:       linfo.Size(),
			Mode:       linfo.Mode().String(),
			ModeOctal:  uint32(linfo.Mode().Perm()),
			ModTime:    linfo.ModTime().Unix(),
			Owner:      owner,
			Group:      group,
		})
	}

	sort.Slice(entries, func(i, j int) bool {
		if entries[i].IsDir != entries[j].IsDir {
			return entries[i].IsDir
		}
		return strings.ToLower(entries[i].Name) < strings.ToLower(entries[j].Name)
	})

	parent := filepath.Dir(dir)
	if parent == dir {
		parent = ""
	}
	_ = proto.WriteJSONFrame(w, proto.ChannelFileOps, proto.MsgFileListResp, proto.FlagNone, proto.FileListResp{
		Path:    dir,
		Parent:  parent,
		Roots:   roots,
		Entries: entries,
	})
}

func handleFileStat(w io.Writer, frame proto.Frame) {
	var req proto.FileListReq
	if err := frame.DecodeJSON(&req); err != nil {
		sendFileError(w, "invalid stat request")
		return
	}
	p := filepath.Clean(req.Path)
	info, err := os.Lstat(p)
	if err != nil {
		sendFileError(w, err.Error())
		return
	}
	owner, group := fileOwnerGroup(info)
	var linkTarget string
	isSym := info.Mode()&os.ModeSymlink != 0
	if isSym {
		linkTarget, _ = os.Readlink(p)
	}
	_ = proto.WriteJSONFrame(w, proto.ChannelFileOps, proto.MsgFileStatResp, proto.FlagNone, proto.FileEntry{
		Name:       info.Name(),
		Path:       p,
		IsDir:      info.IsDir(),
		IsSymlink:  isSym,
		LinkTarget: linkTarget,
		Size:       info.Size(),
		Mode:       info.Mode().String(),
		ModeOctal:  uint32(info.Mode().Perm()),
		ModTime:    info.ModTime().Unix(),
		Owner:      owner,
		Group:      group,
	})
}

func handleFileMkdir(w io.Writer, frame proto.Frame) {
	var req proto.FileMkdirReq
	if err := frame.DecodeJSON(&req); err != nil || strings.TrimSpace(req.Path) == "" {
		sendFileError(w, "invalid mkdir request")
		return
	}
	mode := os.FileMode(req.Mode)
	if mode == 0 {
		mode = 0755
	}
	p := filepath.Clean(req.Path)
	if err := os.MkdirAll(p, mode); err != nil {
		sendFileError(w, err.Error())
		return
	}
	_ = proto.WriteJSONFrame(w, proto.ChannelFileOps, proto.MsgFileOpResult, proto.FlagNone, proto.FileOpResult{
		OK:   true,
		Path: p,
	})
}

func handleFileRename(w io.Writer, frame proto.Frame) {
	var req proto.FileRenameReq
	if err := frame.DecodeJSON(&req); err != nil || req.OldPath == "" || req.NewPath == "" {
		sendFileError(w, "invalid rename request")
		return
	}
	oldP := filepath.Clean(req.OldPath)
	newP := filepath.Clean(req.NewPath)
	if err := os.Rename(oldP, newP); err != nil {
		sendFileError(w, err.Error())
		return
	}
	_ = proto.WriteJSONFrame(w, proto.ChannelFileOps, proto.MsgFileOpResult, proto.FlagNone, proto.FileOpResult{
		OK:   true,
		Path: newP,
	})
}

func handleFileCopyMove(w io.Writer, frame proto.Frame) {
	var req proto.FileCopyMoveReq
	if err := frame.DecodeJSON(&req); err != nil || len(req.SrcPaths) == 0 || req.DestDir == "" {
		sendFileError(w, "invalid copy/move request")
		return
	}
	destDir := filepath.Clean(req.DestDir)
	if err := os.MkdirAll(destDir, 0755); err != nil {
		sendFileError(w, err.Error())
		return
	}
	for _, rawSrc := range req.SrcPaths {
		src := filepath.Clean(rawSrc)
		dst := filepath.Join(destDir, filepath.Base(src))
		if !req.Overwrite {
			if _, err := os.Lstat(dst); err == nil {
				sendFileError(w, fmt.Sprintf("destination already exists: %s", dst))
				return
			}
		}
		if req.Move {
			if err := os.Rename(src, dst); err != nil {
				// Fallback to copy+delete across filesystems.
				if cerr := copyPathRecursive(src, dst); cerr != nil {
					sendFileError(w, cerr.Error())
					return
				}
				if rerr := os.RemoveAll(src); rerr != nil {
					sendFileError(w, rerr.Error())
					return
				}
			}
		} else {
			if err := copyPathRecursive(src, dst); err != nil {
				sendFileError(w, err.Error())
				return
			}
		}
	}
	_ = proto.WriteJSONFrame(w, proto.ChannelFileOps, proto.MsgFileOpResult, proto.FlagNone, proto.FileOpResult{
		OK:   true,
		Path: destDir,
	})
}

func copyPathRecursive(src, dst string) error {
	info, err := os.Lstat(src)
	if err != nil {
		return err
	}
	if info.Mode()&os.ModeSymlink != 0 {
		target, err := os.Readlink(src)
		if err != nil {
			return err
		}
		_ = os.Remove(dst)
		return os.Symlink(target, dst)
	}
	if info.IsDir() {
		if err := os.MkdirAll(dst, info.Mode().Perm()); err != nil {
			return err
		}
		entries, err := os.ReadDir(src)
		if err != nil {
			return err
		}
		for _, e := range entries {
			if err := copyPathRecursive(filepath.Join(src, e.Name()), filepath.Join(dst, e.Name())); err != nil {
				return err
			}
		}
		return nil
	}

	in, err := os.Open(src)
	if err != nil {
		return err
	}
	defer in.Close()

	out, err := os.OpenFile(dst, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, info.Mode().Perm())
	if err != nil {
		return err
	}
	bufPtr := proto.AcquireBuffer32K()
	_, copyErr := io.CopyBuffer(out, in, *bufPtr)
	proto.ReleaseBuffer32K(bufPtr)
	closeErr := out.Close()
	if copyErr != nil {
		return copyErr
	}
	return closeErr
}

func handleFileChmod(w io.Writer, frame proto.Frame) {
	var req proto.FileChmodReq
	if err := frame.DecodeJSON(&req); err != nil || req.Path == "" {
		sendFileError(w, "invalid chmod request")
		return
	}
	target := filepath.Clean(req.Path)
	mode := os.FileMode(req.ModeOctal & 07777)
	if !req.Recursive {
		if err := os.Chmod(target, mode); err != nil {
			sendFileError(w, err.Error())
			return
		}
	} else {
		err := filepath.WalkDir(target, func(path string, _ os.DirEntry, err error) error {
			if err != nil {
				return err
			}
			return os.Chmod(path, mode)
		})
		if err != nil {
			sendFileError(w, err.Error())
			return
		}
	}
	_ = proto.WriteJSONFrame(w, proto.ChannelFileOps, proto.MsgFileOpResult, proto.FlagNone, proto.FileOpResult{
		OK:   true,
		Path: target,
	})
}

func handleFileDelete(w io.Writer, frame proto.Frame) {
	var req proto.FileDeleteReq
	if err := frame.DecodeJSON(&req); err != nil || len(req.Paths) == 0 {
		sendFileError(w, "invalid delete request")
		return
	}
	resp := proto.FileDeleteResp{
		Deleted: make([]string, 0, len(req.Paths)),
		Failed:  make(map[string]string),
	}
	for _, raw := range req.Paths {
		p := filepath.Clean(raw)
		if isCriticalRootPath(p) {
			resp.Failed[p] = "refusing to delete filesystem root"
			continue
		}
		var err error
		if req.Recursive {
			err = os.RemoveAll(p)
		} else {
			err = os.Remove(p)
		}
		if err != nil {
			resp.Failed[p] = err.Error()
		} else {
			resp.Deleted = append(resp.Deleted, p)
		}
	}
	if len(resp.Failed) == 0 {
		resp.Failed = nil
	}
	_ = proto.WriteJSONFrame(w, proto.ChannelFileOps, proto.MsgFileDeleteResp, proto.FlagNone, resp)
}

func isCriticalRootPath(p string) bool {
	if p == "/" || p == "." {
		return true
	}
	if runtime.GOOS == "windows" && len(p) <= 3 && strings.HasSuffix(p, `:\`) {
		return true
	}
	return false
}

func handleFileRead(w io.Writer, frame proto.Frame) {
	var req proto.FileReadReq
	if err := frame.DecodeJSON(&req); err != nil || req.Path == "" {
		sendFileError(w, "invalid read request")
		return
	}
	p := filepath.Clean(req.Path)
	info, err := os.Stat(p)
	if err != nil {
		sendFileError(w, err.Error())
		return
	}
	if info.IsDir() {
		sendFileError(w, "path is a directory")
		return
	}
	limit := req.MaxBytes
	if limit <= 0 || limit > maxEditorReadBytes {
		limit = maxEditorReadBytes
	}
	if info.Size() > limit {
		sendFileError(w, fmt.Sprintf("file too large for editor (%d bytes > limit %d bytes)", info.Size(), limit))
		return
	}
	data, err := os.ReadFile(p)
	if err != nil {
		sendFileError(w, err.Error())
		return
	}
	sum := sha256.Sum256(data)
	sample := data
	if len(sample) > 8192 {
		sample = sample[:8192]
	}
	isBin := bytes.IndexByte(sample, 0) >= 0 || !utf8.Valid(sample)

	_ = proto.WriteJSONFrame(w, proto.ChannelFileOps, proto.MsgFileReadResp, proto.FlagNone, proto.FileReadResp{
		Path:     p,
		Content:  data,
		Size:     info.Size(),
		Mode:     uint32(info.Mode().Perm()),
		ModTime:  info.ModTime().Unix(),
		IsBinary: isBin,
		SHA256:   hex.EncodeToString(sum[:]),
	})
}

func handleFileWrite(w io.Writer, frame proto.Frame) {
	var req proto.FileWriteReq
	if err := frame.DecodeJSON(&req); err != nil || req.Path == "" {
		sendFileError(w, "invalid write request")
		return
	}
	p := filepath.Clean(req.Path)
	mode := os.FileMode(0644)
	if existing, err := os.Stat(p); err == nil {
		if req.ExpectedMT > 0 && existing.ModTime().Unix() != req.ExpectedMT {
			sendFileError(w, "file modified externally since opened; reload before saving")
			return
		}
		mode = existing.Mode().Perm()
	}
	if req.Mode != 0 {
		mode = os.FileMode(req.Mode & 07777)
	}
	if err := os.MkdirAll(filepath.Dir(p), 0755); err != nil {
		sendFileError(w, err.Error())
		return
	}

	if req.Atomic {
		if err := writeFileAtomic(p, req.Content, mode); err != nil {
			sendFileError(w, err.Error())
			return
		}
	} else {
		if err := os.WriteFile(p, req.Content, mode); err != nil {
			sendFileError(w, err.Error())
			return
		}
	}
	info, _ := os.Stat(p)
	var mtime, sz int64
	if info != nil {
		mtime = info.ModTime().Unix()
		sz = info.Size()
	}
	_ = proto.WriteJSONFrame(w, proto.ChannelFileOps, proto.MsgFileWriteResp, proto.FlagNone, proto.FileOpResult{
		OK:      true,
		Path:    p,
		ModTime: mtime,
		Size:    sz,
	})
}

func writeFileAtomic(path string, content []byte, mode os.FileMode) error {
	dir := filepath.Dir(path)
	tmp, err := os.CreateTemp(dir, ".vpsdeck-tmp-*")
	if err != nil {
		return err
	}
	tmpPath := tmp.Name()
	cleanup := func() {
		_ = tmp.Close()
		_ = os.Remove(tmpPath)
	}
	if _, err := tmp.Write(content); err != nil {
		cleanup()
		return err
	}
	if err := tmp.Chmod(mode); err != nil {
		cleanup()
		return err
	}
	if err := tmp.Sync(); err != nil {
		cleanup()
		return err
	}
	if err := tmp.Close(); err != nil {
		_ = os.Remove(tmpPath)
		return err
	}
	if err := os.Rename(tmpPath, path); err != nil {
		_ = os.Remove(tmpPath)
		return err
	}
	return nil
}

func resolveConflictPath(path, conflict string) (resolved string, skip bool, err error) {
	if _, statErr := os.Lstat(path); errors.Is(statErr, os.ErrNotExist) {
		return path, false, nil
	}
	switch strings.ToLower(conflict) {
	case "skip":
		return path, true, nil
	case "rename":
		ext := filepath.Ext(path)
		base := strings.TrimSuffix(path, ext)
		for i := 1; i < 10_000; i++ {
			candidate := fmt.Sprintf("%s (%d)%s", base, i, ext)
			if _, serr := os.Lstat(candidate); errors.Is(serr, os.ErrNotExist) {
				return candidate, false, nil
			}
		}
		return "", false, errors.New("could not find unique rename path")
	default: // "overwrite"
		return path, false, nil
	}
}

func handleFileTransfer(conn net.Conn, frame proto.Frame) {
	var start proto.FileTransferStart
	if err := frame.DecodeJSON(&start); err != nil || start.RemotePath == "" {
		_ = proto.WriteJSONFrame(conn, proto.ChannelFileOps, proto.MsgFileTransferAck, proto.FlagError, proto.FileTransferAck{
			TransferID: start.TransferID,
			OK:         false,
			Error:      "invalid transfer start payload",
		})
		return
	}

	target := filepath.Clean(start.RemotePath)
	switch strings.ToLower(start.Direction) {
	case "upload":
		handleUploadStream(conn, start, target)
	case "download":
		handleDownloadStream(conn, start, target)
	default:
		_ = proto.WriteJSONFrame(conn, proto.ChannelFileOps, proto.MsgFileTransferAck, proto.FlagError, proto.FileTransferAck{
			TransferID: start.TransferID,
			OK:         false,
			Error:      "unknown transfer direction",
		})
	}
}

func handleUploadStream(conn net.Conn, start proto.FileTransferStart, target string) {
	if err := os.MkdirAll(filepath.Dir(target), 0755); err != nil {
		_ = proto.WriteJSONFrame(conn, proto.ChannelFileOps, proto.MsgFileTransferAck, proto.FlagError, proto.FileTransferAck{
			TransferID: start.TransferID,
			OK:         false,
			Error:      err.Error(),
		})
		return
	}

	resolved := target
	var skip bool
	var err error
	if start.Offset == 0 {
		resolved, skip, err = resolveConflictPath(target, start.Conflict)
		if err != nil {
			_ = proto.WriteJSONFrame(conn, proto.ChannelFileOps, proto.MsgFileTransferAck, proto.FlagError, proto.FileTransferAck{
				TransferID: start.TransferID,
				OK:         false,
				Error:      err.Error(),
			})
			return
		}
		if skip {
			_ = proto.WriteJSONFrame(conn, proto.ChannelFileOps, proto.MsgFileTransferAck, proto.FlagNone, proto.FileTransferAck{
				TransferID:   start.TransferID,
				OK:           true,
				ResolvedPath: resolved,
				Offset:       start.Size,
				ChunkSize:    proto.DefaultChunkSize,
			})
			return
		}
	}

	mode := os.FileMode(0644)
	if start.Mode != 0 {
		mode = os.FileMode(start.Mode & 07777)
	}
	flags := os.O_CREATE | os.O_WRONLY
	if start.Offset == 0 {
		flags |= os.O_TRUNC
	}
	f, err := os.OpenFile(resolved, flags, mode)
	if err != nil {
		_ = proto.WriteJSONFrame(conn, proto.ChannelFileOps, proto.MsgFileTransferAck, proto.FlagError, proto.FileTransferAck{
			TransferID: start.TransferID,
			OK:         false,
			Error:      err.Error(),
		})
		return
	}
	defer f.Close()

	if start.Offset > 0 {
		if _, err := f.Seek(start.Offset, io.SeekStart); err != nil {
			_ = proto.WriteJSONFrame(conn, proto.ChannelFileOps, proto.MsgFileTransferAck, proto.FlagError, proto.FileTransferAck{
				TransferID: start.TransferID,
				OK:         false,
				Error:      err.Error(),
			})
			return
		}
	}

	if err := proto.WriteJSONFrame(conn, proto.ChannelFileOps, proto.MsgFileTransferAck, proto.FlagNone, proto.FileTransferAck{
		TransferID:   start.TransferID,
		OK:           true,
		ResolvedPath: resolved,
		Offset:       start.Offset,
		Size:         start.Size,
		ChunkSize:    proto.DefaultChunkSize,
	}); err != nil {
		return
	}

	var received int64 = start.Offset
	for {
		cf, rerr := proto.ReadFrame(conn, proto.MaxChunkSize+256)
		if rerr != nil {
			return
		}
		if cf.Type == proto.MsgFileTransferAbort {
			return
		}
		if cf.Type == proto.MsgFileTransferDone {
			_ = f.Sync()
			_ = proto.WriteJSONFrame(conn, proto.ChannelFileOps, proto.MsgFileOpResult, proto.FlagNone, proto.FileOpResult{
				OK:   true,
				Path: resolved,
				Size: received,
			})
			return
		}
		if cf.Type != proto.MsgFileTransferChunk {
			continue
		}
		if len(cf.Payload) > 0 {
			n, werr := f.Write(cf.Payload)
			if werr != nil {
				sendFileError(conn, werr.Error())
				return
			}
			received += int64(n)
		}
		if cf.Flags&proto.FlagLastChunk != 0 {
			_ = f.Sync()
			_ = proto.WriteJSONFrame(conn, proto.ChannelFileOps, proto.MsgFileOpResult, proto.FlagNone, proto.FileOpResult{
				OK:   true,
				Path: resolved,
				Size: received,
			})
			return
		}
	}
}

func handleDownloadStream(conn net.Conn, start proto.FileTransferStart, target string) {
	info, err := os.Stat(target)
	if err != nil {
		_ = proto.WriteJSONFrame(conn, proto.ChannelFileOps, proto.MsgFileTransferAck, proto.FlagError, proto.FileTransferAck{
			TransferID: start.TransferID,
			OK:         false,
			Error:      err.Error(),
		})
		return
	}
	if info.IsDir() {
		_ = proto.WriteJSONFrame(conn, proto.ChannelFileOps, proto.MsgFileTransferAck, proto.FlagError, proto.FileTransferAck{
			TransferID: start.TransferID,
			OK:         false,
			Error:      "cannot stream directory directly",
		})
		return
	}
	f, err := os.Open(target)
	if err != nil {
		_ = proto.WriteJSONFrame(conn, proto.ChannelFileOps, proto.MsgFileTransferAck, proto.FlagError, proto.FileTransferAck{
			TransferID: start.TransferID,
			OK:         false,
			Error:      err.Error(),
		})
		return
	}
	defer f.Close()

	offset := start.Offset
	if offset < 0 || offset > info.Size() {
		offset = 0
	}
	if offset > 0 {
		if _, err := f.Seek(offset, io.SeekStart); err != nil {
			_ = proto.WriteJSONFrame(conn, proto.ChannelFileOps, proto.MsgFileTransferAck, proto.FlagError, proto.FileTransferAck{
				TransferID: start.TransferID,
				OK:         false,
				Error:      err.Error(),
			})
			return
		}
	}

	if err := proto.WriteJSONFrame(conn, proto.ChannelFileOps, proto.MsgFileTransferAck, proto.FlagNone, proto.FileTransferAck{
		TransferID:   start.TransferID,
		OK:           true,
		ResolvedPath: target,
		Offset:       offset,
		Size:         info.Size(),
		ChunkSize:    proto.DefaultChunkSize,
	}); err != nil {
		return
	}

	bufPtr := proto.AcquireBuffer32K()
	defer proto.ReleaseBuffer32K(bufPtr)
	buf := *bufPtr

	remaining := info.Size() - offset
	for remaining > 0 {
		toRead := len(buf)
		if int64(toRead) > remaining {
			toRead = int(remaining)
		}
		n, rerr := f.Read(buf[:toRead])
		if n > 0 {
			remaining -= int64(n)
			flags := proto.FlagNone
			if remaining == 0 {
				flags = proto.FlagLastChunk
			}
			if werr := proto.WriteFrame(conn, proto.Frame{
				Channel: proto.ChannelFileOps,
				Type:    proto.MsgFileTransferChunk,
				Flags:   flags,
				Payload: buf[:n],
			}); werr != nil {
				return
			}
		}
		if rerr != nil {
			break
		}
	}

	if info.Size()-offset == 0 {
		_ = proto.WriteFrame(conn, proto.Frame{
			Channel: proto.ChannelFileOps,
			Type:    proto.MsgFileTransferChunk,
			Flags:   proto.FlagLastChunk,
		})
	}
}
