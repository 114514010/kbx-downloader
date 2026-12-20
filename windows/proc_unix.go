//go:build !windows

package main

import (
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"syscall"
)

func terminateSignals() []os.Signal { return []os.Signal{syscall.SIGTERM} }

func setProcAttr(cmd *exec.Cmd) {
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
}

// stopEngine 结束整个进程组，避免引擎变成孤儿。
func stopEngine(cmd *exec.Cmd) {
	if cmd != nil && cmd.Process != nil {
		_ = syscall.Kill(-cmd.Process.Pid, syscall.SIGTERM)
	}
}

// killPid 按平台杀掉指定进程。Unix 上顺带把进程组也带走（引擎是 Setpgid 起的）。
func killPid(pid int) error {
	if pid <= 1 {
		return nil
	}
	if err := syscall.Kill(-pid, syscall.SIGKILL); err == nil {
		return nil
	}
	return syscall.Kill(pid, syscall.SIGKILL)
}

// pidLooksLikeEngine 读 /proc/<pid>/cmdline，确认这个 pid 真的是我们那份引擎。
func pidLooksLikeEngine(pid int, enginePath string) bool {
	if pid <= 1 {
		return false
	}
	b, err := os.ReadFile(fmt.Sprintf("/proc/%d/cmdline", pid))
	if err != nil {
		return false
	}
	cmdline := strings.ReplaceAll(string(b), "\x00", " ")
	if !strings.Contains(cmdline, "gopeed") {
		return false
	}
	// 有路径能比就更稳妥一点，比对不上也别硬来
	if enginePath != "" && !strings.Contains(cmdline, filepath.Base(enginePath)) && !strings.Contains(cmdline, enginePath) {
		return false
	}
	return true
}
