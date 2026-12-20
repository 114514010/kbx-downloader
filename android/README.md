# Android 端

成品：`app/build/outputs/apk/debug/app-debug.apk`（arm64-v8a，minSdk 26）
内核：`libs/libgopeed-arm64-v8a.aar`（gomobile 自编，Gopeed 2.0.0，含 58MB `libgojni.so`）

## 用法

1. 安装 APK。
2. 点 **导入内核 AAR**，选中 `libgopeed-arm64-v8a.aar`。App 会把它解到私有目录，抽出 `lib/libgojni.so`。
3. 点 **启动内核**。状态显示「内核已启动」即可用。
4. 粘贴链接下载。下载完成若为 `.apk`，列表里出现「安装 APK」，走 `FileProvider` + 系统安装器。

下载目录：`Android/data/com.kbx.downloader/files/Downloads`

## 0. 为什么不把内核打进 APK

Gopeed 官方不发布 AAR，只能自己 `gomobile bind`。产物里 `.so` 58MB，直接塞进 APK 会让包体翻几倍，
而且你更新内核还得重新打包 App。所以这里做成运行时导入：壳在编译期**完全不引用** AAR，
所有调用走反射（`com.gopeed.libgopeed.Libgopeed`、`InvokeResultListener`、`TaskEventListener`），
导入哪个版本的 AAR 就加载哪个。

## 内核怎么编出来的

```bash
gomobile bind -tags nosqlite \
  -ldflags="-w -s -checklinkname=0 -extldflags=-Wl,-z,max-page-size=16384" \
  -o libgopeed-arm64-v8a.aar -target=android/arm64 -androidapi 26 \
  -javapkg=com.gopeed github.com/GopeedLab/gopeed/bind/mobile
```

三个坑：`x/mobile` 要显式 `go get -tool`（Go 1.24+ 的 tool 指令）、`javac` 必须在 `PATH` 里、
`-checklinkname=0` 不能省（否则 `github.com/wlynxg/anet` 链接不过）。

## 工程结构

```
app/src/main/java/com/kbx/downloader/
├─ Engine.kt        AAR 导入 / 解 .so / System.load / 启动内核
├─ Gopeed.kt        反射封装 invokeAsync + 任务事件 + 模型解析
├─ GithubProbe.kt   纯网络探测（不依赖 Context，可在 JVM 直接测）
├─ Apps.kt          Android 清单 + 版本判定 + 下载落盘
└─ MainActivity.kt  Compose UI：启动即查更新弹窗、我的应用、URL 输入、任务列表、安装 APK
```

## 启动即查更新

一进 App 就向 GitHub 问清单里的应用有没有新版本，有就弹窗「立即更新」/「稍后」，
点了直接下 apk 并拉起系统安装器（首次会给「安装未知应用」授权跳转）。

本端清单只认 `.apk`：课程表 `course-timetable`、LinuxBox `linux-box`、识屏翻译 `screen-translate-android`。
不含任何 exe/tar.gz，逻辑层 `Apps.pickApk()` 直接排除别端产物，不是靠界面藏。

实测（`gradle testDebugUnitTest`，真连 GitHub）：

```
APPS>> 课程表 tag=v2.3.1 assets=[kcb-2.3.1.apk] state=update msg=可安装 v2.3.1
APPS>> LinuxBox 容器 tag=null state=norelease msg=仓库还没有发布任何安装包
APPS>> 识屏翻译 tag=null state=norelease msg=仓库还没有发布任何安装包
```

4 个测试全过（真实探测 / 选中 apk / 版本比较 / 拒绝别端资产）。没跑模拟器：开发机没有 `/dev/kvm`。

## 编译

```bash
export JAVA_HOME=<jdk17> ANDROID_HOME=<sdk>
gradle assembleDebug
```
