# Windows 端

双击 `kbx-dl.exe`。首次运行自动获取引擎（Gopeed 2.0.0 web 版，含镜像回退）。

- 界面：`http://127.0.0.1:<随机端口>/`（默认浏览器打开）
- 下载目录：`data\downloads\`
- 引擎日志：`engine.log`

会安装：`.exe`（直接启动安装器）、`.msi`（`msiexec /i`）、`.zip`（解到 `apps\`）
会拒绝：`.apk`（Android）、`.deb`/`.rpm`/`.AppImage`（Linux）、`.dmg`（macOS）

交叉编译（在 Linux/macOS 上）：

```bash
GOOS=windows GOARCH=amd64 go build -trimpath -ldflags="-s -w" -o kbx-dl.exe .
```

想要无控制台窗口的版本，加 `-H=windowsgui`；代价是看不到实时日志（日志仍在 `engine.log`）。

## 启动即查更新

每次启动先向 GitHub 问一遍清单里的应用有没有新版本，有就弹窗问一声，点了直接下载 + 安装。
探测不走 `api.github.com`（匿名额度 60 次/小时，基本一定 403），而是读
`releases/latest` 的 302 `Location` 拿 tag，再抓 `releases/expanded_assets/<tag>` 提资产，
不消耗 API 配额；结果缓存 30 分钟。

本端清单（只认 Windows 包）：

| 应用 | 仓库 | 只认 |
|---|---|---|
| 识屏翻译 | `114514010/screen-translate-windows` | `.zip` `.exe` `.msi` |
| neiwang-ssh | `114514010/neiwang-ssh` | `.zip` `.exe` |
| remote-cmd | `114514010/remote-cmd` | `.zip` `.exe` |

## 在 wine 下实测过（2026-12-20）

开发机是 Linux，装了 wine 10（Kron4ek 便携版）实际跑这个 exe，全链路通过：

```
[kbx-dl] 整合下载器 启动 · windows/amd64 · 目录 Z:\home\user\...\wine-test
[kbx-dl] 下载引擎就绪 · 127.0.0.1:42581
[kbx-dl] 界面地址 http://127.0.0.1:36763/
下载 README.md      → data\downloads\README.md（13906 字节）
下载 53.4MB zip     → data\downloads\gopeed-web-v2.0.0-windows-amd64.zip
安装该 zip          → apps\gopeed-web-v2.0.0-windows-amd64（113MB，gopeed.exe 就位）
安装 kcb-2.3.1.apk  → 拒绝："属于 android 端的产物，Windows 端不安装它"
```

两个坑（都已处理/记录）：

1. **wine 6 跑不了**。Go 1.24 的 runtime 在启动时要 `bcryptprimitives.dll`，wine 6.0 没有，
   直接 `fatal error: bcryptprimitives.dll not found`。换 wine 10 就正常。真实 Windows 10/11 无此问题。
2. **别用 PUT /api/v1/config 改下载目录**。gopeed 2.0.0 改完配置后任务调度会卡死（新任务永远 `wait`）。
   现在的做法是：反向代理在 `POST /api/v1/tasks` 的请求体里注入 `opts.path`，只影响这一个任务。

## 引擎残留自愈

上次的引擎还活着时，先尝试收掉；收不掉（wine 下 `taskkill` 无效）就直接接管复用，
不会出现两个引擎抢同一个 data 目录。锁文件是 `data\engine.lock`。
杀死进程用 `taskkill /F /PID`，不用 `os.FindProcess(pid).Kill()`——wine 里的 Windows PID
和宿主 Linux PID 不是一套编号，按 Linux pid 杀会打到无关进程。
