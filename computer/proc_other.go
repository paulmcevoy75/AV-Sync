//go:build !windows

package main

import (
	"os"
	"os/exec"
	"runtime"
	"strings"
	"syscall"
)

func hideWindow(*exec.Cmd) {}

// handOff lets the Mac app start a background copy of itself and finish. A Mac won't start an app
// that is still running, so without this a second double-click wouldn't bring the page back.
func handOff() bool {
	exe, err := os.Executable()
	if err != nil || runtime.GOOS != "darwin" || !strings.Contains(exe, ".app/Contents/MacOS/") || os.Getenv("AVSYNC_BACKGROUND") != "" {
		return false
	}
	c := exec.Command(exe, os.Args[1:]...)
	c.Env = append(os.Environ(), "AVSYNC_BACKGROUND=1")
	c.SysProcAttr = &syscall.SysProcAttr{Setsid: true}
	return c.Start() == nil
}

func openBrowser(url string) {
	name := "xdg-open"
	if runtime.GOOS == "darwin" {
		name = "open"
	}
	_ = exec.Command(name, url).Start()
}
