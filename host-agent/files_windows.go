//go:build windows

package main

import (
	"os"
	"strings"
)

func listFilesystemRoots() []string {
	var roots []string
	for c := 'A'; c <= 'Z'; c++ {
		drive := string(c) + `:\`
		if _, err := os.Stat(drive); err == nil {
			roots = append(roots, drive)
		}
	}
	if len(roots) == 0 {
		return []string{`C:\`}
	}
	return roots
}

func fileOwnerGroup(_ os.FileInfo) (string, string) {
	return "", ""
}

func isHiddenName(name string) bool {
	return strings.HasPrefix(name, ".")
}
