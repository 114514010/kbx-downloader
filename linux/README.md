# Linux 端

```bash
chmod +x kbx-dl
./kbx-dl
```

首次运行自动获取引擎（Gopeed 2.0.0 web 版），之后复用 `engine/gopeed`。

- 界面：`http://127.0.0.1:<随机端口>/`（浏览器会自动打开）
- 下载目录：`data/downloads/`
- 引擎日志：`engine.log`

会安装：`.deb` `.rpm` `.AppImage` `.tar.gz` `.tar.xz` `.zip`
会拒绝：`.apk`（Android）、`.exe`/`.msi`（Windows）、`.dmg`（macOS）

重新编译：

```bash
go build -trimpath -ldflags="-s -w" -o kbx-dl .
```

源码 4 个文件：`main.go`（壳、路由、安装逻辑）、`apps.go`（清单 + GitHub 更新探测）、`proc_unix.go` / `proc_windows.go`（进程组处理）。

## 启动即查更新

每次启动先向 GitHub 问一遍清单里的应用有没有新版本，有就弹窗问一声，点了直接下载 + 安装。
探测不走 `api.github.com`（匿名额度 60 次/小时，基本一定 403），而是读
`releases/latest` 的 302 `Location` 拿 tag，再抓 `releases/expanded_assets/<tag>` 提资产，
不消耗 API 配额；结果缓存 30 分钟。

本端清单（只认 Linux 包）：

| 应用 | 仓库 | 只认 |
|---|---|---|
| 识屏翻译 | `114514010/screen-translate-linux` | `.tar.gz` `.tgz` `.zip` `.AppImage` `.deb` `.rpm` |
| neiwang-ssh | `114514010/neiwang-ssh` | `.tar.gz` `.tgz` `.deb` `.rpm` |
| remote-cmd | `114514010/remote-cmd` | `.tar.gz` `.tgz` `.zip` |

实测（2026-12-20）：三个仓库都还没发 release，界面显示"未发布"并回退显示最新 commit。
链路本身已用真实有 release 的仓库跑通过（下载 53MB 资产 → 安装 → 写 `installed.json`）。

## 下载目录

文件统一落在 `data/downloads/`（代理层给每个任务注入 `opts.path`，不动引擎全局配置）。
实测：下载 `README.md` → `data/downloads/README.md` → 安装 `course-timetable-main.zip` → `apps/course-timetable-main`。

## 引擎残留自愈

`data/engine.lock` 记着上次引擎的 pid/端口/token。启动时先探一下：还活着就尝试收掉，
收得掉就起新的；收不掉（wine 下杀不动）就直接接管复用，不会出现两个引擎抢同一个 data 目录。
