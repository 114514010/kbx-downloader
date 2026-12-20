// 整合下载器 · Windows 端外壳
//
// 职责很窄，只做三件事：
//  1. 保证本机有一份 Gopeed 下载引擎（缺失则从官方 release 拉取，校验大小后落盘）
//  2. 在本机随机端口上把引擎拉起来，只绑定 127.0.0.1，并带一个一次性 API Token
//  3. 起一个本地 UI（内嵌页面 + 反向代理），提供"下载 → 安装"的闭环
//
// 这一端只管 Windows 的产物：exe / msi / zip。
// Android 的 apk 与 Linux 的 deb/rpm/AppImage 在这里会被明确拒绝——三端容器互不挂载。
package main

import (
	"archive/zip"
	"bytes"
	"crypto/rand"
	"embed"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httputil"
	"net/url"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"time"
)

const engineVersion = "2.0.0"

//go:embed web/index.html
var indexHTML []byte

var _ embed.FS

var (
	appDir      string
	engineDir   string
	dataDir     string
	downloadDir string
	engineURL   string
)

func main() {
	exe, err := os.Executable()
	if err != nil {
		fatal("定位自身失败: %v", err)
	}
	appDir = filepath.Dir(exe)
	engineDir = filepath.Join(appDir, "engine")
	dataDir = filepath.Join(appDir, "data")
	_ = os.MkdirAll(engineDir, 0o755)
	downloadDir = filepath.Join(dataDir, "downloads")
	_ = os.MkdirAll(dataDir, 0o755)
	_ = os.MkdirAll(downloadDir, 0o755)

	logf("整合下载器 启动 · %s/%s · 目录 %s", runtime.GOOS, runtime.GOARCH, appDir)

	engine := filepath.Join(engineDir, engineBinName())
	if !fileExists(engine) {
		logf("未发现下载引擎，开始获取 Gopeed %s…", engineVersion)
		if err := fetchEngine(); err != nil {
			fatal("获取引擎失败: %v\n可以手动把 gopeed 放到 %s", err, engine)
		}
	}
	_ = os.Chmod(engine, 0o755)

	// 先把上次留下的引擎处理掉：能收就收，收不掉就直接接管复用，
	// 无论如何都不允许出现两个引擎抢同一个 data 目录。
	port, token, reused := adoptOrReapEngine(engine)

	if !reused {
		port = freePort()
		token = randHex(16)
		// 引擎要求：启用 API Token 时必须同时给 web 认证账号（否则拒绝启动）
		webUser, webPass := "kbx", randHex(9)

		cmd := exec.Command(engine,
			"-A", "127.0.0.1",
			"-P", strconv.Itoa(port),
			"-T", token,
			"-u", webUser,
			"-p", webPass,
			"-d", dataDir,
		)
		cmd.Dir = engineDir
		logFile, _ := os.OpenFile(filepath.Join(appDir, "engine.log"), os.O_CREATE|os.O_WRONLY|os.O_APPEND, 0o644)
		if logFile != nil {
			cmd.Stdout, cmd.Stderr = logFile, logFile
			defer logFile.Close()
		}
		setProcAttr(cmd)
		if err := cmd.Start(); err != nil {
			fatal("引擎启动失败: %v", err)
		}
		defer stopEngine(cmd)
		defer clearEngineLock()
		saveEngineLock(cmd.Process.Pid, port, token)

		if err := waitReady(port, token, 45*time.Second); err != nil {
			fatal("引擎没有就绪: %v（详见 engine.log）", err)
		}
		logf("下载引擎就绪 · 127.0.0.1:%d", port)
	}

	uiPort := freePort()
	mux := http.NewServeMux()
	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/" {
			http.NotFound(w, r)
			return
		}
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		_, _ = w.Write(indexHTML)
	})
	mux.Handle("/api/", proxyTo(port, token, downloadDir))
	mux.HandleFunc("/kbx/env", func(w http.ResponseWriter, r *http.Request) {
		writeJSON(w, map[string]any{
			"os": runtime.GOOS, "arch": runtime.GOARCH,
			"dataDir": dataDir, "engine": engine, "version": engineVersion,
		})
	})
	mux.HandleFunc("/kbx/install", installHandler)
	mux.HandleFunc("/kbx/reveal", revealHandler)
	mux.HandleFunc("/kbx/updates", func(w http.ResponseWriter, r *http.Request) {
		force := r.URL.Query().Get("force") == "1"
		writeJSON(w, map[string]any{"os": runtime.GOOS, "items": checkUpdates(force)})
	})
	mux.HandleFunc("/kbx/update", handleUpdate)
	mux.HandleFunc("/kbx/open", func(w http.ResponseWriter, r *http.Request) {
		u := r.URL.Query().Get("u")
		if !strings.HasPrefix(u, "https://github.com/") {
			writeJSON(w, map[string]any{"ok": false, "message": "只允许打开 GitHub 链接"})
			return
		}
		openBrowser(u)
		writeJSON(w, map[string]any{"ok": true})
	})

	addr := fmt.Sprintf("127.0.0.1:%d", uiPort)
	wrapped := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		defer func() {
			if e := recover(); e != nil {
				logf("handler panic %s %s: %v", r.Method, r.URL.Path, e)
				http.Error(w, "internal error", http.StatusInternalServerError)
			}
		}()
		mux.ServeHTTP(w, r)
	})
	srv := &http.Server{Addr: addr, Handler: wrapped}
	go func() {
		if err := srv.ListenAndServe(); err != nil && err != http.ErrServerClosed {
			fatal("UI 启动失败: %v", err)
		}
	}()
	uiURL := "http://" + addr + "/"
	logf("界面地址 %s", uiURL)
	openBrowser(uiURL)

	sig := make(chan os.Signal, 1)
	signal.Notify(sig, append([]os.Signal{os.Interrupt}, terminateSignals()...)...)
	<-sig
	logf("退出")
}

// ---------- 引擎获取 ----------

func engineBinName() string {
	if runtime.GOOS == "windows" {
		return "gopeed.exe"
	}
	return "gopeed"
}

func fetchEngine() error {
	arch := runtime.GOARCH
	osName := runtime.GOOS
	engineURL = fmt.Sprintf(
		"https://github.com/GopeedLab/gopeed/releases/download/v%s/gopeed-web-v%s-%s-%s.zip",
		engineVersion, engineVersion, osName, arch,
	)
	logf("下载 %s", engineURL)

	resp, err := getWithMirror(engineURL)
	if err != nil {
		return err
	}
	defer resp.Body.Close()

	tmp := filepath.Join(engineDir, "engine.zip")
	f, err := os.Create(tmp)
	if err != nil {
		return err
	}
	n, err := io.Copy(f, resp.Body)
	f.Close()
	if err != nil {
		return err
	}
	if n < 5<<20 {
		return fmt.Errorf("下载不完整（%d 字节）", n)
	}

	zr, err := zip.OpenReader(tmp)
	if err != nil {
		return err
	}
	defer zr.Close()

	want := engineBinName()
	for _, zf := range zr.File {
		if zf.FileInfo().IsDir() || filepath.Base(zf.Name) != want {
			continue
		}
		rc, err := zf.Open()
		if err != nil {
			return err
		}
		out, err := os.OpenFile(filepath.Join(engineDir, want), os.O_CREATE|os.O_TRUNC|os.O_WRONLY, 0o755)
		if err != nil {
			rc.Close()
			return err
		}
		_, err = io.Copy(out, rc)
		out.Close()
		rc.Close()
		if err != nil {
			return err
		}
		_ = os.Remove(tmp)
		logf("引擎已就绪: %s", filepath.Join(engineDir, want))
		return nil
	}
	return fmt.Errorf("压缩包里没有 %s", want)
}

// getWithMirror 依次尝试官方地址与几个常用镜像，任一可用即返回。
func getWithMirror(raw string) (*http.Response, error) {
	candidates := []string{
		raw,
		"https://ghproxy.net/" + raw,
		"https://gh-proxy.com/" + raw,
		"https://ghfast.top/" + raw,
	}
	client := &http.Client{Timeout: 10 * time.Minute}
	var lastErr error
	for _, u := range candidates {
		logf("尝试 %s", u)
		req, _ := http.NewRequest("GET", u, nil)
		req.Header.Set("User-Agent", "kbx-dl/"+engineVersion)
		resp, err := client.Do(req)
		if err == nil && resp.StatusCode == http.StatusOK {
			return resp, nil
		}
		if resp != nil {
			resp.Body.Close()
			lastErr = fmt.Errorf("HTTP %d", resp.StatusCode)
		} else {
			lastErr = err
		}
	}
	return nil, lastErr
}

// ---------- 引擎就绪探测 ----------

func waitReady(port int, token string, timeout time.Duration) error {
	deadline := time.Now().Add(timeout)
	client := &http.Client{Timeout: 2 * time.Second}
	u := fmt.Sprintf("http://127.0.0.1:%d/api/v1/info", port)
	var last error
	for time.Now().Before(deadline) {
		req, _ := http.NewRequest("GET", u, nil)
		req.Header.Set("X-Api-Token", token)
		resp, err := client.Do(req)
		if err == nil {
			resp.Body.Close()
			if resp.StatusCode == http.StatusOK {
				return nil
			}
			last = fmt.Errorf("状态码 %d", resp.StatusCode)
		} else {
			last = err
		}
		time.Sleep(400 * time.Millisecond)
	}
	return last
}

// ---------- 残留引擎清理 ----------
//
// 主程序被强杀（任务管理器结束、wine 下 kill 掉外壳）时 defer 不会跑，
// 引擎会变成孤儿继续占着 data 目录，下次启动再拉一个就成了两个进程抢同一个库。
// 所以启动时留一份锁文件，下次启动先按它把上次的孤儿收掉。

type lockInfo struct {
	Pid   int    `json:"pid"`
	Port  int    `json:"port"`
	Token string `json:"token"`
}

func lockPath() string { return filepath.Join(dataDir, "engine.lock") }

func saveEngineLock(pid, port int, token string) {
	b, err := json.Marshal(lockInfo{Pid: pid, Port: port, Token: token})
	if err != nil {
		return
	}
	_ = os.WriteFile(lockPath(), b, 0o644)
}

func clearEngineLock() { _ = os.Remove(lockPath()) }

// engineStillAlive 用上次记录的端口和 token 探一下，确认是不是我们自己的引擎还在跑
func engineStillAlive(port int, token string) bool {
	if port <= 0 {
		return false
	}
	c := &http.Client{Timeout: 3 * time.Second}
	req, err := http.NewRequest(http.MethodGet, fmt.Sprintf("http://127.0.0.1:%d/api/v1/info", port), nil)
	if err != nil {
		return false
	}
	req.Header.Set("X-Api-Token", token)
	resp, err := c.Do(req)
	if err != nil {
		return false
	}
	defer resp.Body.Close()
	_, _ = io.Copy(io.Discard, resp.Body)
	return resp.StatusCode == http.StatusOK
}

// adoptOrReapEngine 处理上次留下的引擎：
//  1. 锁文件里的引擎还在（端口 + token 探得通）→ 先试着收掉
//  2. 收不掉（wine 这类 PID 语义不同的环境杀不动）→ 直接接管它，不再起新的
//
// 这样无论哪个平台，都不会出现两个引擎抢同一个 data 目录。
// 返回 port/token 和是否已复用。
func adoptOrReapEngine(enginePath string) (int, string, bool) {
	b, err := os.ReadFile(lockPath())
	if err != nil {
		return 0, "", false
	}
	var lk lockInfo
	if json.Unmarshal(b, &lk) != nil || lk.Pid <= 0 || lk.Port <= 0 {
		clearEngineLock()
		return 0, "", false
	}

	if !engineStillAlive(lk.Port, lk.Token) {
		// 端口不通，只剩可能的僵尸进程，确认是引擎再清一下
		if pidLooksLikeEngine(lk.Pid, enginePath) {
			_ = killPid(lk.Pid)
		}
		clearEngineLock()
		return 0, "", false
	}

	logf("上次的引擎还在跑（pid %d，端口 %d），先尝试收掉", lk.Pid, lk.Port)
	_ = killPid(lk.Pid)
	time.Sleep(1500 * time.Millisecond)

	if engineStillAlive(lk.Port, lk.Token) {
		logf("收不掉，直接接管复用它（端口 %d）", lk.Port)
		return lk.Port, lk.Token, true
	}
	logf("回收成功")
	clearEngineLock()
	return 0, "", false
}

func proxyTo(port int, token, downloadDir string) http.Handler {
	target := &url.URL{Scheme: "http", Host: fmt.Sprintf("127.0.0.1:%d", port)}
	p := httputil.NewSingleHostReverseProxy(target)
	orig := p.Director
	p.Director = func(r *http.Request) {
		// 引擎默认把文件下到系统 Downloads，而 /kbx/install 只在 data 里找。
		// 直接改全局配置会让 2.0.0 的任务调度卡死（任务永远 wait），
		// 所以只这一个请求的 opts.path 上钉死下载目录。
		if r.Method == http.MethodPost && r.URL.Path == "/api/v1/tasks" && r.Body != nil {
			body, err := io.ReadAll(r.Body)
			if err == nil {
				var m map[string]any
				if json.Unmarshal(body, &m) == nil {
					opts, _ := m["opts"].(map[string]any)
					if opts == nil {
						opts = map[string]any{}
					}
					if s, _ := opts["path"].(string); strings.TrimSpace(s) == "" {
						opts["path"] = downloadDir
						m["opts"] = opts
						if nb, err := json.Marshal(m); err == nil {
							body = nb
						}
					}
				}
				r.Body = io.NopCloser(bytes.NewReader(body))
				r.ContentLength = int64(len(body))
				r.Header.Set("Content-Length", strconv.Itoa(len(body)))
			}
		}
		orig(r)
		r.Header.Set("X-Api-Token", token)
		r.Host = target.Host
	}
	return p
}

// ---------- 安装 ----------

var foreignExt = map[string]string{
	".apk": "android", ".deb": "linux", ".rpm": "linux",
	".appimage": "linux", ".dmg": "macos",
}

func installHandler(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, "POST only", http.StatusMethodNotAllowed)
		return
	}
	var body struct {
		Name string `json:"name"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil || strings.TrimSpace(body.Name) == "" {
		writeJSON(w, map[string]any{"ok": false, "message": "缺少文件名"})
		return
	}
	name := filepath.Base(strings.TrimSpace(body.Name))
	lower := strings.ToLower(name)

	for ext, osName := range foreignExt {
		if strings.HasSuffix(lower, ext) {
			writeJSON(w, map[string]any{
				"ok":      false,
				"message": name + " 属于 " + osName + " 端的产物，Windows 端不安装它",
			})
			return
		}
	}

	path, err := findFile(dataDir, name)
	if err != nil {
		writeJSON(w, map[string]any{"ok": false, "message": err.Error()})
		return
	}

	var cmd *exec.Cmd
	switch {
	case strings.HasSuffix(lower, ".msi"):
		// 走系统安装器（会弹 UAC，由用户确认）
		cmd = exec.Command("msiexec", "/i", path)
	case strings.HasSuffix(lower, ".exe"):
		cmd = exec.Command(path)
	case strings.HasSuffix(lower, ".zip"):
		dest := filepath.Join(appDir, "apps", strings.TrimSuffix(name, filepath.Ext(name)))
		if err := unzipTo(path, dest); err != nil {
			writeJSON(w, map[string]any{"ok": false, "message": "解压失败: " + err.Error(), "path": path})
			return
		}
		_ = exec.Command("explorer", dest).Start()
		writeJSON(w, map[string]any{"ok": true, "message": "已解压到 " + dest, "path": dest})
		return
	default:
		_ = exec.Command("explorer", "/select,", path).Start()
		writeJSON(w, map[string]any{"ok": true, "message": "已在资源管理器里定位", "path": path})
		return
	}

	if err := cmd.Start(); err != nil {
		writeJSON(w, map[string]any{"ok": false, "message": "已定位文件，但启动失败: " + err.Error(), "path": path})
		return
	}
	writeJSON(w, map[string]any{"ok": true, "message": "已启动安装程序", "path": path})
}

func unzipTo(src, dest string) error {
	zr, err := zip.OpenReader(src)
	if err != nil {
		return err
	}
	defer zr.Close()
	_ = os.MkdirAll(dest, 0o755)
	for _, f := range zr.File {
		target := filepath.Join(dest, filepath.Base(f.Name))
		if f.FileInfo().IsDir() {
			_ = os.MkdirAll(target, 0o755)
			continue
		}
		rc, err := f.Open()
		if err != nil {
			return err
		}
		out, err := os.Create(target)
		if err != nil {
			rc.Close()
			return err
		}
		_, err = io.Copy(out, rc)
		out.Close()
		rc.Close()
		if err != nil {
			return err
		}
	}
	return nil
}

func revealHandler(w http.ResponseWriter, r *http.Request) {
	_ = exec.Command("explorer", dataDir).Start()
	writeJSON(w, map[string]any{"ok": true, "path": dataDir})
}

// ---------- 自动更新 ----------

func handleUpdate(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, "POST only", http.StatusMethodNotAllowed)
		return
	}
	var body struct {
		ID   string `json:"id"`
		Name string `json:"name"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
		writeJSON(w, map[string]any{"ok": false, "message": "参数错误"})
		return
	}
	var target *updateInfo
	for _, it := range checkUpdates(false) {
		if it.ID == body.ID {
			cp := it
			target = &cp
			break
		}
	}
	if target == nil || target.AssetURL == "" {
		writeJSON(w, map[string]any{"ok": false, "message": "没有可下载的安装包"})
		return
	}
	logf("更新 %s: 下载 %s", target.Name, target.AssetName)
	saved, n, err := downloadAsset(target.AssetURL, target.AssetName)
	if err != nil {
		writeJSON(w, map[string]any{"ok": false, "message": "下载失败: " + err.Error()})
		return
	}
	if n < 1024 {
		writeJSON(w, map[string]any{"ok": false, "message": "下载内容异常（" + fmt.Sprint(n) + " 字节）"})
		return
	}
	markInstalled(target.ID, target.Latest)
	writeJSON(w, map[string]any{
		"ok": true, "saved": saved, "bytes": n,
		"message": "已下载 " + saved + "（" + fmt.Sprintf("%.1f MB", float64(n)/1048576) + "），点安装继续",
	})
}

// ---------- 工具 ----------

func findFile(root, name string) (string, error) {
	var found string
	_ = filepath.Walk(root, func(p string, info os.FileInfo, err error) error {
		if err != nil || info == nil || info.IsDir() {
			return nil
		}
		if info.Name() == name && found == "" {
			found = p
		}
		return nil
	})
	if found == "" {
		return "", fmt.Errorf("在下载目录里没找到 %s", name)
	}
	return found, nil
}

func freePort() int {
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return 19999
	}
	defer l.Close()
	return l.Addr().(*net.TCPAddr).Port
}

func randHex(n int) string {
	b := make([]byte, n)
	if _, err := rand.Read(b); err != nil {
		return "kbx-token"
	}
	return hex.EncodeToString(b)
}

func writeJSON(w http.ResponseWriter, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	_ = json.NewEncoder(w).Encode(v)
}

func fileExists(p string) bool {
	st, err := os.Stat(p)
	return err == nil && !st.IsDir()
}

func openBrowser(u string) {
	var cmd *exec.Cmd
	switch runtime.GOOS {
	case "darwin":
		cmd = exec.Command("open", u)
	case "windows":
		cmd = exec.Command("rundll32", "url.dll,FileProtocolHandler", u)
	default:
		cmd = exec.Command("xdg-open", u)
	}
	_ = cmd.Start()
}

func logf(format string, args ...any) {
	fmt.Printf("[kbx-dl] "+format+"\n", args...)
}

func fatal(format string, args ...any) {
	fmt.Printf("[kbx-dl] 错误: "+format+"\n", args...)
	os.Exit(1)
}
