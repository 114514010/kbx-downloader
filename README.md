# 整合下载器 · 三端独立版

一个下载器，三个互不相通的容器：**Android / Linux / Windows 各一份**，每端只认自己平台的产物。
内核统一用 **Gopeed 2.0.0**（GPLv3）。只做下载与安装，**不做网盘解析**。

```
整合下载器/
├─ android/    Android 工程 + 成品 app-debug.apk + 内核 libgopeed-arm64-v8a.aar
├─ linux/      kbx-dl（Go 单文件壳）+ 内嵌网页 UI
└─ windows/    kbx-dl.exe（同上，Windows 安装逻辑）
```

## 三条硬规则

| 端 | 会安装的 | 明确拒绝 |
|---|---|---|
| Android | `.apk` | deb/rpm/AppImage/exe/msi |
| Linux | `.deb` `.rpm` `.AppImage` `.tar.gz` `.tar.xz` `.zip` | `.apk`、`.exe`、`.msi`、`.dmg` |
| Windows | `.exe` `.msi` `.zip` | `.apk`、`.deb`、`.rpm`、`.AppImage`、`.dmg` |

拒绝是**写进安装接口**的，不是靠界面藏起来——把 `.apk` 丢给 Linux 端的 `/kbx/install`，它会直接回
`fake.apk 属于 android 端的产物，Linux 端不安装它`。

## Android

1. 装 `app-debug.apk`（arm64，Android 8.0+）。
2. 打开 App → **导入内核 AAR** → 选 `libgopeed-arm64-v8a.aar`。
3. 点 **启动内核** → 状态变成"内核已启动"。
4. 粘贴链接 → 开始下载。下完 `.apk` 会出「安装 APK」按钮，走系统安装器。

为什么内核要手动导入：Gopeed 官方不发 AAR，`.so` 有 58MB，塞进 APK 会让包体翻几倍。
所以壳在编译期不依赖 AAR，全靠反射调 `com.gopeed.libgopeed.Libgopeed`，你导入什么版本它就加载什么版本。

## Linux

```bash
chmod +x kbx-dl
./kbx-dl
```

首次运行会自动下载 `gopeed-web-2.0.0-linux-amd64.zip`（失败会依次尝试 ghproxy / gh-proxy / ghfast 镜像），
解到 `engine/gopeed`，之后直接复用。界面会在浏览器打开，地址形如 `http://127.0.0.1:4xxxx/`。
下载落在 `data/downloads/`，`engine/`、`data/`、`engine.log` 都在程序旁边，删目录即彻底卸载。

## Windows

双击 `kbx-dl.exe`。首次运行同样自动拉 `gopeed-web-2.0.0-windows-amd64.zip`。
下载落在 `data\downloads\`；`.msi` 走 `msiexec /i`，`.exe` 直接启动安装器，`.zip` 解到 `apps\`。

## 安全设计

- 引擎只绑 `127.0.0.1`，端口每次随机。
- 每次启动生成一次性 API Token（`-T`，32 位 hex）+ 随机 web 密码，两者都不落盘、不复用。
- 外壳自己的 UI 也只听 `127.0.0.1`，API 走同进程反向代理注入 token，浏览器里看不到 token。
- 三端数据目录彼此独立，没有任何跨端路径引用。

## 启动前自动查更新（启动器模式）

每次启动，先向 GitHub 问一遍：清单里的应用有没有新版本。有就弹窗问你要不要装，
点「下载并安装」→ 直接拉包 → 交给系统安装器。

**探测方式**：不走 `api.github.com`。匿名访问只有 60 次/小时，实测直接 403。改成：

1. `GET github.com/<repo>/releases/latest`，读 302 的 `Location` 拿 tag
2. `GET github.com/<repo>/releases/expanded_assets/<tag>`，正则抓资产链接

两个请求都不消耗 API 配额，实测稳定。结果缓存 30 分钟，避免反复打 GitHub。

**各端清单**（只列自己平台的，别端的包一律不出现）：

| 端 | 清单 | 只认 |
|---|---|---|
| Android | 课程表 `course-timetable`、LinuxBox `linux-box`、识屏翻译 `screen-translate-android` | `.apk` |
| Linux | 识屏翻译 `screen-translate-linux`、`neiwang-ssh`、`remote-cmd` | `.tar.gz` `.zip` `.deb` `.rpm` `.AppImage` |
| Windows | 识屏翻译 `screen-translate-windows`、`neiwang-ssh`、`remote-cmd` | `.exe` `.msi` `.zip` |

**实测到的真实状态**（2026-12-20）：

- **课程表 v2.3.1 已发布**，资产 `kcb-2.3.1.apk` → Android 端能真的下下来并拉起安装器
- **LinuxBox 的 release 全是 draft**（草稿），公开接口拿不到 → 显示"仓库还没有发布任何安装包"
- **screen-translate 三端、neiwang-ssh、remote-cmd 都还没发 release** → 显示"未发布"，
  但会回退去读最新 commit 号告诉你"有提交但没包"

也就是说：链路是通的，能不能弹更新取决于仓库有没有正式发过 Release。

## 下载的文件去哪

统一落在 `data/downloads/`，安装接口只在 `data/` 里找，所以「下完点安装」不会找不到文件。

实现上不碰引擎的全局配置——gopeed 2.0.0 一旦被 `PUT /api/v1/config` 改过下载目录，
后续提交的任务会永远卡在 `wait`（实测）。改为反向代理在 `POST /api/v1/tasks` 的请求体里
注入 `opts.path`，只对单个任务生效。

## 引擎残留怎么办（启动前自愈）

外壳被强杀（任务管理器结束、`kill -9`、wine 下杀掉外壳）时 `defer` 不会跑，
引擎会变成孤儿继续占着 `data/`，下次启动再拉一个就成了两个进程抢同一个库。

现在启动时按 `data/engine.lock`（记 pid / 端口 / token）处理上次那个：

1. 用记下的端口 + token 探 `/api/v1/info` → 还活着就先尝试收掉
2. 收掉了 → 正常起新的
3. 收不掉（wine 这类 PID 语义不同的环境）→ **直接接管复用它**，不再起第二个

关键点：**任何情况下都不允许出现两个引擎抢同一个 data 目录**。

实测两条路径：

```
# Linux：能杀，走回收
[kbx-dl] 上次的引擎还在跑（pid 24035，端口 37571），先尝试收掉
[kbx-dl] 回收成功
[kbx-dl] 下载引擎就绪 · 127.0.0.1:33613     ← 引擎进程数 1

# wine：杀不动，走接管
[kbx-dl] 上次的引擎还在跑（pid 120，端口 43073），先尝试收掉
[kbx-dl] 收不掉，直接接管复用它（端口 43073）
[kbx-dl] 界面地址 http://127.0.0.1:45971/   ← 引擎进程数仍是 1，任务照常 done
```

Windows 上杀进程用 `taskkill /F /PID`，不用 `os.FindProcess(pid).Kill()`——
wine 里的 Windows PID 和宿主 Linux PID 不是一套编号，按 Linux pid 杀会打到无关进程。

## 三端怎么跑

| 端 | 怎么跑 | 本机验证状态 |
|---|---|---|
| Linux | `./kbx-dl` | ✅ 完整跑过：拉引擎 → 起 UI → 探测更新 → 下载 53MB 资产 → 走安装 |
| Windows | 双击 `kbx-dl.exe` | ✅ 在 wine 10 下实测：引擎自举 → 下载 53.4MB → 解压安装 → 跨端拒绝都通过 |
| Android | 装 APK → 导入 AAR → 启动内核 | ⚠️ 编译通过 + JVM 单测真连 GitHub 验证更新链路（4 个用例全过），本机无 KVM 跑不了模拟器 |

## 许可

外壳代码跟随内核的 GPLv3 开源。内核二进制来自 GopeedLab/gopeed v2.0.0 官方 release，未修改。
