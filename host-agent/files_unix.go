//go:build unix

package main

import (
	"os"
	"os/user"
	"strconv"
	"syscall"
)

func listFilesystemRoots() []string {
	return []string{"/"}
}

func fileOwnerGroup(info os.FileInfo) (owner, group string) {
	st, ok := info.Sys().(*syscall.Stat_t)
	if !ok {
		return "", ""
	}
	uid := strconv.FormatUint(uint64(st.Uid), 10)
	gid := strconv.FormatUint(uint64(st.Gid), 10)
	if u, err := user.LookupId(uid); err == nil {
		owner = u.Username
	} else {
		owner = uid
	}
	if g, err := user.LookupGroupId(gid); err == nil {
		group = g.Name
	} else {
		group = gid
	}
	return owner, group
}

func isHiddenName(name string) bool {
	return len(name) > 0 && name[0] == '.'
}
