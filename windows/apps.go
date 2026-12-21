package main

// 本端的应用清单与 GitHub 自动更新。
//
// 设计原则：
//   - 每个端只列自己平台的产物，绝不把别端的包挂进来
//   - 启动时问一次 GitHub；查不到正式 release 就回退到最新 commit，如实相告
//   - 匿名访问 GitHub API 有速率限制，所以结果缓存 30 分钟

import (
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"path"
	"path/filepath"
	"regexp"
	"strings"
	"sync"
	"time"
)

const platformName = "windows"

type appDef struct {
	ID   string
	Name string
	Repo string
	Exts []string
}

// Linux 端清单：只认 Linux 能装的东西。
var appList = []appDef{
	{ID: "screen-translate-windows", Name: "识屏翻译", Repo: "114514010/screen-translate-windows",
		Exts: []string{".zip", ".exe", ".msi"}},
	{ID: "neiwang-ssh", Name: "内网 SSH 发布", Repo: "114514010/neiwang-ssh",
		Exts: []string{".zip", ".exe"}},
	{ID: "remote-cmd", Name: "远程命令通道", Repo: "114514010/remote-cmd",
		Exts: []string{".zip", ".exe"}},
}

type updateInfo struct {
	ID         string `json:"id"`
	Name       string `json:"name"`
	Repo       string `json:"repo"`
	Current    string `json:"current"`
	Latest     string `json:"latest"`
	State      string `json:"state"` // update / uptodate / norelease / noasset / error
	Message    string `json:"message"`
	AssetName  string `json:"assetName"`
	AssetURL   string `json:"assetUrl"`
	ReleaseURL string `json:"releaseUrl"`
}

type ghAsset struct {
	Name string `json:"name"`
	URL  string `json:"browser_download_url"`
	Size int64  `json:"size"`
}

var ghClient = &http.Client{Timeout: 20 * time.Second}

var noRedirect = &http.Client{
	Timeout: 20 * time.Second,
	CheckRedirect: func(req *http.Request, via []*http.Request) error {
		return http.ErrUseLastResponse
	},
}

func ghFetch(url string) (string, error) {
	req, _ := http.NewRequest("GET", url, nil)
	req.Header.Set("User-Agent", "kbx-launcher/"+engineVersion)
	resp, err := ghClient.Do(req)
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return "", fmt.Errorf("HTTP %d", resp.StatusCode)
	}
	b, err := io.ReadAll(io.LimitReader(resp.Body, 4<<20))
	return string(b), err
}

var assetHref = regexp.MustCompile(`href="(/[^"]+/releases/download/[^"]+)"`)

// latestRelease 不打 api.github.com（匿名额度太容易耗尽），
// 走 releases/latest 的重定向拿 tag，再抓 expanded_assets 里的资产链接。
// releaseFromAPI 走 REST API 拿 tag 与资产。
// 为什么优先它：实测所有公共加速站都不透传 releases/latest 的 302（要么跳自己首页，
// 要么跳到广告域名），但同一批站对 api.github.com 的小请求是能代理的。
// done=false 表示这条链路都没通，调用方应退回页面解析。
func releaseFromAPI(repo string) (tag string, assets []ghAsset, done bool, err error) {
	api := "https://api.github.com/repos/" + repo + "/releases/latest"
	cands := []string{api}
	for _, p := range mirrorPrefixes {
		if p != "" {
			cands = append(cands, p+api)
		}
	}
	cl := &http.Client{Timeout: 20 * time.Second}
	var last error
	for _, u := range cands {
		req, _ := http.NewRequest("GET", u, nil)
		req.Header.Set("User-Agent", "kbx-launcher/"+engineVersion)
		req.Header.Set("Accept", "application/vnd.github+json")
		resp, e := cl.Do(req)
		if e != nil {
			last = e
			continue
		}
		if resp.StatusCode == 404 {
			resp.Body.Close()
			return "", nil, true, nil // 这个仓库确实没发过 release
		}
		if resp.StatusCode != 200 {
			resp.Body.Close()
			last = fmt.Errorf("HTTP %d", resp.StatusCode)
			continue
		}
		var out struct {
			TagName string `json:"tag_name"`
			Assets  []struct {
				Name string `json:"name"`
				URL  string `json:"browser_download_url"`
			} `json:"assets"`
		}
		derr := json.NewDecoder(resp.Body).Decode(&out)
		resp.Body.Close()
		if derr != nil {
			last = derr
			continue
		}
		if out.TagName == "" {
			return "", nil, true, nil
		}
		for _, a := range out.Assets {
			if a.Name != "" && a.URL != "" {
				assets = append(assets, ghAsset{Name: a.Name, URL: a.URL})
			}
		}
		return out.TagName, assets, true, nil
	}
	return "", nil, false, last
}

func latestRelease(repo string) (tag, releaseURL string, assets []ghAsset, err error) {
	// 先走 API；页面方式只作为兜底保留
	if t, a, done, apiErr := releaseFromAPI(repo); done {
		if t == "" {
			return "", "", nil, nil
		}
		logf("%s 版本来自 API: %s", repo, t)
		return t, "https://github.com/" + repo + "/releases/tag/" + url.PathEscape(t), a, nil
	} else {
		logf("%s API 不通（%v），退回页面解析", repo, apiErr)
	}
	req, _ := http.NewRequest("GET", "https://github.com/"+repo+"/releases/latest", nil)
	req.Header.Set("User-Agent", "kbx-launcher/"+engineVersion)
	resp, err := noRedirect.Do(req)
	if err != nil {
		return "", "", nil, err
	}
	defer resp.Body.Close()

	loc := resp.Header.Get("Location")
	idx := strings.Index(loc, "/releases/tag/")
	if idx < 0 {
		return "", "", nil, nil // 没有正式发布
	}
	tag = loc[idx+len("/releases/tag/"):]
	if i := strings.IndexAny(tag, "?#"); i >= 0 {
		tag = tag[:i]
	}
	if un, e := url.PathUnescape(tag); e == nil {
		tag = un
	}
	releaseURL = "https://github.com/" + repo + "/releases/tag/" + url.PathEscape(tag)

	page, err := ghFetch("https://github.com/" + repo + "/releases/expanded_assets/" + url.PathEscape(tag))
	if err != nil {
		return tag, releaseURL, nil, nil // 资产抓不到不算失败，只是没包
	}
	seen := map[string]bool{}
	for _, m := range assetHref.FindAllStringSubmatch(page, -1) {
		full := "https://github.com" + m[1]
		name := path.Base(m[1])
		if seen[name] {
			continue
		}
		seen[name] = true
		assets = append(assets, ghAsset{Name: name, URL: full})
	}
	return tag, releaseURL, assets, nil
}

var commitID = regexp.MustCompile(`Grit::Commit/([0-9a-f]{7,40})`)

func latestCommit(repo string) string {
	b, err := ghFetch("https://github.com/" + repo + "/commits.atom")
	if err != nil {
		return ""
	}
	if m := commitID.FindStringSubmatch(b); len(m) == 2 {
		return m[1]
	}
	return ""
}

// ---------- 已安装版本 ----------

func installedPath() string { return filepath.Join(dataDir, "installed.json") }

func loadInstalled() map[string]string {
	m := map[string]string{}
	b, err := os.ReadFile(installedPath())
	if err == nil {
		_ = json.Unmarshal(b, &m)
	}
	return m
}

func markInstalled(id, version string) {
	m := loadInstalled()
	m[id] = version
	b, _ := json.MarshalIndent(m, "", "  ")
	_ = os.WriteFile(installedPath(), b, 0o644)
}

// ---------- 检查 ----------

func normVer(v string) string {
	v = strings.TrimSpace(strings.ToLower(v))
	v = strings.TrimPrefix(v, "v")
	return v
}

func pickAsset(assets []ghAsset, exts []string) *ghAsset {
	best := -1
	var pick *ghAsset
	for i := range assets {
		low := strings.ToLower(assets[i].Name)
		okExt := false
		for _, e := range exts {
			if strings.HasSuffix(low, e) {
				okExt = true
				break
			}
		}
		if !okExt {
			continue
		}
		// 别端的产物一律不碰：Windows 端只认 windows，不认 linux/android/macos
		if strings.Contains(low, "linux") || strings.Contains(low, "android") ||
			strings.HasSuffix(low, ".apk") || strings.Contains(low, "darwin") ||
			strings.HasSuffix(low, ".dmg") || strings.HasSuffix(low, ".deb") ||
			strings.HasSuffix(low, ".rpm") || strings.HasSuffix(low, ".appimage") {
			continue
		}
		score := 0
		if strings.Contains(low, "windows") || strings.Contains(low, "win64") {
			score += 3
		}
		if strings.Contains(low, "amd64") || strings.Contains(low, "x86_64") || strings.Contains(low, "x64") {
			score += 2
		}
		if strings.Contains(low, "arm64") || strings.Contains(low, "aarch64") ||
			strings.Contains(low, "386") || strings.Contains(low, "armv7") {
			score -= 3
		}
		if score > best {
			best = score
			pick = &assets[i]
		}
	}
	return pick
}

func checkOne(app appDef, installed map[string]string) updateInfo {
	info := updateInfo{ID: app.ID, Name: app.Name, Repo: app.Repo, Current: installed[app.ID]}

	tag, relURL, assets, err := latestRelease(app.Repo)
	if err != nil {
		info.State = "error"
		info.Message = err.Error()
		return info
	}
	if tag == "" {
		info.State = "norelease"
		if sha := latestCommit(app.Repo); sha != "" {
			if len(sha) > 7 {
				sha = sha[:7]
			}
			info.Latest = sha
			info.Message = "仓库有新提交（" + sha + "），但还没有发布安装包"
		} else {
			info.Message = "仓库还没有发布任何安装包"
		}
		return info
	}

	info.Latest = tag
	info.ReleaseURL = relURL
	asset := pickAsset(assets, app.Exts)
	if asset == nil {
		info.State = "noasset"
		info.Message = "已发布 " + tag + "，但这个版本里没有 " + platformName + " 端的安装包"
		return info
	}
	info.AssetName = asset.Name
	info.AssetURL = asset.URL

	if info.Current != "" && normVer(info.Current) == normVer(tag) {
		info.State = "uptodate"
		info.Message = "已是最新（" + tag + "）"
		return info
	}
	info.State = "update"
	if info.Current == "" {
		info.Message = "可安装 " + tag
	} else {
		info.Message = info.Current + " → " + tag
	}
	return info
}

var (
	updMu     sync.Mutex
	updCache  []updateInfo
	updCached time.Time
)

// checkUpdates 并发查清单里的每个应用；结果缓存 30 分钟。
func checkUpdates(force bool) []updateInfo {
	updMu.Lock()
	defer updMu.Unlock()
	if !force && time.Since(updCached) < 30*time.Minute && updCache != nil {
		return updCache
	}

	installed := loadInstalled()
	out := make([]updateInfo, len(appList))
	var wg sync.WaitGroup
	for i, app := range appList {
		wg.Add(1)
		go func(i int, app appDef) {
			defer wg.Done()
			out[i] = checkOne(app, installed)
		}(i, app)
	}
	wg.Wait()

	updCache = out
	updCached = time.Now()
	return out
}

// downloadAsset 把资产下到 dataDir，返回本地文件名与字节数。
func downloadAsset(url, name string) (string, int64, error) {
	req, _ := http.NewRequest("GET", url, nil)
	req.Header.Set("User-Agent", "kbx-launcher/"+engineVersion)
	client := &http.Client{Timeout: 30 * time.Minute}
	resp, err := client.Do(req)
	if err != nil {
		return "", 0, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return "", 0, fmt.Errorf("HTTP %d", resp.StatusCode)
	}
	safe := filepath.Base(name)
	dst := filepath.Join(dataDir, safe)
	f, err := os.Create(dst)
	if err != nil {
		return "", 0, err
	}
	n, err := io.Copy(f, resp.Body)
	f.Close()
	if err != nil {
		return "", 0, err
	}
	return safe, n, nil
}
