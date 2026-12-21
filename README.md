# 整合下载器 · 三端独立版

一个下载器，三个互不相通的容器：**Android / Linux / Windows 各一份**，每端只认自己平台的产物。
内核统一用 **Gopeed 2.0.0**（GPLv3）。只做下载与安装，**不做网盘解析**。

```
整合下载器/
├─ android/    Android 工程（Compose + 反射调 Gopeed 内核）
├─ linux/      kbx-downloader（Go 单文件壳）+ 内嵌网页 UI
└─ windows/    kbx-downloader.exe（同上，Windows 安装逻辑）
```

## 三条硬规则

| 端 | 会安装的 | 明确拒绝 |
|---|---|---|
| Android | `.apk` | deb/rpm/AppImage/exe/msi |
| Linux | `.deb` `.rpm` `.AppImage` `.tar.gz` `.tar.xz` `.zip` | `.apk`、`.exe`、`.msi`、`.dmg` |
| Windows | `.exe` `.msi` `.zip` | `.apk`、`.deb`、`.rpm`、`.AppImage`、`.dmg` |

拒绝是**写进安装接口**的，不是靠界面藏起来——把 `.apk` 丢给 Linux 端的 `/kbx/install`，它会直接回
`fake.apk 属于 android 端的产物，Linux 端不安装它`。

## 国内网络怎么处理（v0.3.0 重点）

直连 GitHub 在国内基本不通，公共加速站也大面积失效。实测结果（2026-12）：

| 站点 | 元数据（API） | 大文件下载 |
|---|---|---|
| 直连 github.com | 403 限流 | 2.96 MB/s（境外可达，境内通常不通） |
| gh-proxy.com | 可用，1 秒内返回 | 206 可通但只有约 **30 KB/s** |
| ghproxy.net / gh-proxy.net / ghproxy.cc / gh.ddlc.top / ghfile.geekertao.top | 部分可用 | 429 / 500 / 503 / 超时 |
| ghps.cc | 不可用 | 不可用，**会跳到广告域名，已拉黑** |

另一个关键结论：**没有任何加速站透传 `releases/latest` 的 302 跳转**，所以老方案（读跳转拿 tag）在国内必然失败。

v0.3.0 的对策：

1. **版本信息改走 REST API**：`直连 api.github.com → gh-proxy 代理 → 其它代理`，多级回退；
   加速站对 API 这种小请求是能代理的，实测 1 秒拿到 tag + 资产列表。全部失败才退回页面解析。
2. **下载改「多源 + HTTP Range 分段并发」**：8 段并行，每段从不同源取，谁快谁多干；
   单连接 30 KB/s 叠起来约 240 KB/s，55 MB 内核从半小时降到几分钟。
3. **启动时实测排序，不硬编码**：抓同一段 256 KB 测每个源，按耗时排序缓存 30 分钟；
   一个源都测不通就退回直连，宁可慢也不直接报错。
4. **进度查询全部并发**：三个仓库并行查，每个任务 45 秒上限，界面不会再卡在「检查中…」。

分段下载有两个必须守住的细节，代码里都写了注释：**只接受 206**（200 说明源忽略了 Range，会从 0 发整个文件，
按偏移写必然错位）、**短读判失败**（段没下完就断，必须换源重试）。

## Android

1. 装 `kbx-downloader-android.apk`（**仅 arm64-v8a**，Android 8.0+）。32 位设备装不上。
2. 打开即自动加载内核，无需手动导入 AAR。
3. 粘贴链接 → 开始下载 → 下完出「安装 APK」按钮，走系统安装器。

内核 `libgojni.so`（58 MB）以**未压缩**方式存进 APK，由系统直接从包内映射加载；
`libgopeed.jar` 提供 `Libgopeed` 等类，编译期就进 dex，反射调用不再 `ClassNotFoundException`。
这同时绕开了 Android 14+ 禁止从应用可写目录 `System.load()` 的限制。

## Linux

```bash
chmod +x kbx-downloader
./kbx-downloader
```

首次运行自动拉取 Gopeed 引擎（走上面的国内适配逻辑），随后起网页 UI 并打开浏览器。
引擎与 UI 都只绑 `127.0.0.1`，端口随机，API 走同进程反向代理注入 token。

## Windows

解压后双击 `kbx-downloader.exe`，逻辑同上。

## 自动更新

每次启动先向 GitHub 问一遍所管应用有没有新版本，有就列出来并支持一键下载安装。
清单固化在代码里，只列本平台的产物：

| 端 | 管理的仓库 |
|---|---|
| Android | `course-timetable`、`linux-box`、`screen-translate-android` |
| Linux | `screen-translate-linux`、`neiwang-ssh`、`remote-cmd` |
| Windows | `screen-translate-windows`、`neiwang-ssh`、`remote-cmd` |

查不到正式 release（只有 draft 或只有 commit）会如实显示「仓库还没发布安装包」，不再伪装成网络错误。

## 许可

外壳 MIT；内置/拉取的 Gopeed 引擎为 GPLv3，随其自身许可分发。
