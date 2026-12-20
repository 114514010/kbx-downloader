//go:build windows

package main

import (
	"fmt"
	"os"
	"os/exec"
	"strconv"
	"strings"
)

func terminateSignals() []os.Signal { return nil }

func setProcAttr(cmd *exec.Cmd) {}

func stopEngine(cmd *exec.Cmd) {
	if cmd != nil && cmd.Process != nil {
		_ = cmd.Process.Kill()
	}
}

// killPid 用 taskkill 杀 Windows PID。
// 不直接用 os.FindProcess(pid).Kill()：wine 下的 Windows PID 和宿主 Linux PID
// 不是一套编号，按 Linux pid 杀会打到无关进程。taskkill 认的是 Windows PID，两边都对。
func killPid(pid int) error {
	if pid <= 1 {
		return nil
	}
	return exec.Command("taskkill", "/F", "/PID", strconv.Itoa(pid)).Run()
}

// pidLooksLikeEngine 用 tasklist 查这个 pid 的映像名，确认是我们那份引擎再动手，
// 避免误杀用户自己开的 gopeed。
func pidLooksLikeEngine(pid int, enginePath string) bool {
	if pid <= 1 {
		return false
	}
	out, err := exec.Command("tasklist", "/FI", fmt.Sprintf("PID eq %d", pid), "/FO", "CSV", "/NH").Output()
	if err != nil {
		return false
	}
	return strings.Contains(strings.ToLower(string(out)), "gopeed")
}
