package main

import (
	"os/exec"
	"syscall"
)

// hideWindow stops a black console window flashing up each time FFmpeg runs.
func hideWindow(c *exec.Cmd) {
	c.SysProcAttr = &syscall.SysProcAttr{HideWindow: true, CreationFlags: 0x08000000} // CREATE_NO_WINDOW
}

func handOff() bool { return false }

func openBrowser(url string) {
	_ = exec.Command("rundll32", "url.dll,FileProtocolHandler", url).Start()
}
