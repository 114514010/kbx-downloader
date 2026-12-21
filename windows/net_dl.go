package main

// 国内网络适配层。
//
// 实测（2026-12）：公共加速站能代理 API 这类小请求，但拉大文件基本全废
// —— gh-proxy 只有约 30KB/s，ghproxy.cc / ddlc / geekertao 返回 429，
// mirror.ghproxy 503，ghps.cc 会跳到广告域名。
// 所以策略不是硬编码一个"好域名"，而是：启动时实测排序 + Range 分段并发，
// 把多条慢连接叠起来。所有源都排不出来时就退回直连，再不行才报错。

import (
	"fmt"
	"io"
	"net/http"
	"os"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
)

// 候选源前缀，""=直连 GitHub
var mirrorPrefixes = []string{
	"",
	"https://gh-proxy.com/",
	"https://ghproxy.net/",
	"https://gh-proxy.net/",
	"https://ghproxy.cc/",
	"https://gh.ddlc.top/",
	"https://ghfile.geekertao.top/",
}

const probeAsset = "https://github.com/114514010/kbx-downloader/releases/download/v0.2.0/kbx-downloader-linux-amd64.tar.gz"

var (
	rankOnce sync.Once
	rankList []string
)

func prefixName(p string) string {
	if p == "" {
		return "直连"
	}
	return strings.TrimSuffix(strings.TrimPrefix(p, "https://"), "/")
}

// ranked 用一段 256KB 实测每个源，按耗时排序并缓存。
func ranked() []string {
	rankOnce.Do(func() {
		type scored struct {
			p  string
			ms int64
		}
		var out []scored
		var mu sync.Mutex
		var wg sync.WaitGroup
		cl := &http.Client{Timeout: 15 * time.Second}
		for _, p := range mirrorPrefixes {
			wg.Add(1)
			go func(p string) {
				defer wg.Done()
				t0 := time.Now()
				req, _ := http.NewRequest("GET", p+probeAsset, nil)
				req.Header.Set("User-Agent", "kbx-launcher/"+engineVersion)
				req.Header.Set("Range", "bytes=0-262143")
				resp, err := cl.Do(req)
				if err != nil {
					return
				}
				b, _ := io.ReadAll(resp.Body)
				resp.Body.Close()
				if (resp.StatusCode == 200 || resp.StatusCode == 206) && len(b) > 1000 {
					mu.Lock()
					out = append(out, scored{p, time.Since(t0).Milliseconds()})
					mu.Unlock()
				}
			}(p)
		}
		wg.Wait()
		sort.Slice(out, func(i, j int) bool { return out[i].ms < out[j].ms })
		for _, s := range out {
			rankList = append(rankList, s.p)
		}
		if len(rankList) == 0 {
			rankList = mirrorPrefixes
			logf("所有加速源都测不通，退回直连")
		}
		var names []string
		for _, p := range rankList {
			names = append(names, prefixName(p))
		}
		logf("下载源排序: %s", strings.Join(names, " → "))
	})
	return rankList
}

func probeSize(raw string, srcs []string) (int64, bool, string) {
	cl := &http.Client{Timeout: 20 * time.Second}
	for _, p := range srcs {
		req, _ := http.NewRequest("GET", p+raw, nil)
		req.Header.Set("User-Agent", "kbx-launcher/"+engineVersion)
		req.Header.Set("Range", "bytes=0-0")
		resp, err := cl.Do(req)
		if err != nil {
			continue
		}
		cr := resp.Header.Get("Content-Range")
		code := resp.StatusCode
		resp.Body.Close()
		if i := strings.LastIndex(cr, "/"); i >= 0 {
			if n, e := strconv.ParseInt(cr[i+1:], 10, 64); e == nil && n > 0 {
				return n, code == 206, p
			}
		}
	}
	return -1, false, ""
}

// downloadTo 多源分段并发下载到 dest。
func downloadTo(raw, dest string) error {
	srcs := ranked()
	size, rangeOK, _ := probeSize(raw, srcs)
	if size <= 0 || !rangeOK || size < 2<<20 {
		return downloadSingle(raw, dest, srcs)
	}

	segs := 8
	part := (size + int64(segs) - 1) / int64(segs)
	f, err := os.Create(dest)
	if err != nil {
		return err
	}
	if err := f.Truncate(size); err != nil {
		f.Close()
		return err
	}
	f.Close()

	var wg sync.WaitGroup
	errCh := make(chan error, segs)
	for i := 0; i < segs; i++ {
		start := int64(i) * part
		end := start + part - 1
		if end > size-1 {
			end = size - 1
		}
		if start > end {
			continue
		}
		wg.Add(1)
		go func(start, end int64, idx int) {
			defer wg.Done()
			if e := downloadRange(raw, dest, start, end, srcs, idx); e != nil {
				errCh <- e
			}
		}(start, end, i)
	}
	wg.Wait()
	close(errCh)
	var firstErr error
	for e := range errCh {
		if firstErr == nil {
			firstErr = e
		}
	}
	if firstErr != nil {
		return firstErr
	}
	st, e := os.Stat(dest)
	if e != nil {
		return e
	}
	if st.Size() != size {
		return fmt.Errorf("下载不完整（%d/%d 字节）", st.Size(), size)
	}
	logf("下载完成 %d 字节（8 段并发，来源 %s）", size, prefixName(srcs[0]))
	return nil
}

func downloadRange(raw, dest string, start, end int64, srcs []string, idx int) error {
	cl := &http.Client{Timeout: 30 * time.Minute}
	cur := start
	tries := 0
	for cur <= end {
		p := srcs[idx%len(srcs)]
		err := func() error {
			req, _ := http.NewRequest("GET", p+raw, nil)
			req.Header.Set("User-Agent", "kbx-launcher/"+engineVersion)
			req.Header.Set("Range", fmt.Sprintf("bytes=%d-%d", cur, end))
			resp, err := cl.Do(req)
			if err != nil {
				return err
			}
			defer resp.Body.Close()
			if resp.StatusCode != 206 {
				// 200 = 这个源忽略了 Range，会把整个文件从 0 开始发，按偏移写进去必然错位
				return fmt.Errorf("源不支持分段（HTTP %d）", resp.StatusCode)
			}
			f, err := os.OpenFile(dest, os.O_WRONLY, 0o644)
			if err != nil {
				return err
			}
			defer f.Close()
			if _, err := f.Seek(cur, io.SeekStart); err != nil {
				return err
			}
			buf := make([]byte, 64*1024)
			for cur <= end {
				want := end - cur + 1
				if want > int64(len(buf)) {
					want = int64(len(buf))
				}
				m, rerr := resp.Body.Read(buf[:want])
				if m > 0 {
					if _, werr := f.Write(buf[:m]); werr != nil {
						return werr
					}
					cur += int64(m)
				}
				if rerr != nil {
					if rerr == io.EOF {
						break
					}
					return rerr
				}
			}
			if cur <= end {
				return fmt.Errorf("分段未下完（停在 %d/%d）", cur, end)
			}
			return nil
		}()
		if err == nil {
			break
		}
		tries++
		idx++
		if tries > len(srcs)*2 {
			return err
		}
	}
	return nil
}

func downloadSingle(raw, dest string, srcs []string) error {
	cl := &http.Client{Timeout: 30 * time.Minute}
	var last error
	for _, p := range srcs {
		err := func() error {
			req, _ := http.NewRequest("GET", p+raw, nil)
			req.Header.Set("User-Agent", "kbx-launcher/"+engineVersion)
			resp, err := cl.Do(req)
			if err != nil {
				return err
			}
			defer resp.Body.Close()
			if resp.StatusCode != 200 && resp.StatusCode != 206 {
				return fmt.Errorf("HTTP %d", resp.StatusCode)
			}
			f, err := os.Create(dest)
			if err != nil {
				return err
			}
			defer f.Close()
			if _, err := io.Copy(f, resp.Body); err != nil {
				return err
			}
			return nil
		}()
		if err == nil {
			if st, e := os.Stat(dest); e == nil && st.Size() > 1024 {
				return nil
			}
		}
		last = err
	}
	if last == nil {
		last = fmt.Errorf("所有源都不通")
	}
	return last
}
