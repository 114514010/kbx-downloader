package com.kbx.downloader

import android.content.Context
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 全平台清单 + GitHub 版本探测。
 *
 * 注意这里的分工：**能下载 ≠ 能安装**。
 * 这台设备是 Android，所以只有 Android 条目会走系统安装器；
 * Linux / Windows 的 x86_64 产物照样列出来、照样能下载（把它当下载器用），
 * 但只落到「下载/整合下载器」，绝不会调起安装。
 */
object Apps {

    enum class Platform(val label: String) {
        ANDROID("Android"),
        LINUX("Linux x86_64"),
        WINDOWS("Windows x86_64"),
    }

    data class Entry(
        val id: String,
        val name: String,
        val platform: Platform,
        val repo: String,
        val exts: List<String>,
    )

    private val LINUX_EXTS = listOf(".tar.gz", ".tgz", ".tar.xz", ".zip", ".appimage", ".deb", ".rpm")
    private val WIN_EXTS = listOf(".zip", ".exe", ".msi")

    val list = listOf(
        // ---- Android：装完能直接用 ----
        Entry("course-timetable", "课程表", Platform.ANDROID, "114514010/course-timetable", listOf(".apk")),
        Entry("linux-box", "LinuxBox 容器", Platform.ANDROID, "114514010/linux-box", listOf(".apk")),
        Entry("screen-translate-android", "识屏翻译", Platform.ANDROID, "114514010/screen-translate-android", listOf(".apk")),

        // ---- Linux x86_64：只能下载 ----
        Entry("screen-translate-linux", "识屏翻译", Platform.LINUX, "114514010/screen-translate-linux", LINUX_EXTS),
        Entry("neiwang-ssh-linux", "内网 SSH 发布", Platform.LINUX, "114514010/neiwang-ssh", LINUX_EXTS),
        Entry("remote-cmd-linux", "远程命令通道", Platform.LINUX, "114514010/remote-cmd", LINUX_EXTS),

        // ---- Windows x86_64：只能下载 ----
        Entry("screen-translate-windows", "识屏翻译", Platform.WINDOWS, "114514010/screen-translate-windows", WIN_EXTS),
        Entry("neiwang-ssh-windows", "内网 SSH 发布", Platform.WINDOWS, "114514010/neiwang-ssh", WIN_EXTS),
        Entry("remote-cmd-windows", "远程命令通道", Platform.WINDOWS, "114514010/remote-cmd", WIN_EXTS),
    )

    data class Update(
        val id: String,
        val name: String,
        val platform: Platform,
        val repo: String,
        val current: String,
        val latest: String,
        val state: String,      // update / uptodate / norelease / noasset / error
        val message: String,
        val assetName: String = "",
        val assetUrl: String = "",
    ) {
        val installable: Boolean get() = platform == Platform.ANDROID
    }

    private fun sp(ctx: Context) = ctx.getSharedPreferences("kbx", Context.MODE_PRIVATE)

    /** Android 端记「已安装」，其它平台记「已下载」 */
    fun installed(ctx: Context, id: String): String = sp(ctx).getString("installed_$id", "") ?: ""

    fun markInstalled(ctx: Context, id: String, v: String) {
        sp(ctx).edit().putString("installed_$id", v).apply()
    }

    private fun isForeign(name: String, p: Platform): Boolean {
        val l = name.lowercase()
        return when (p) {
            Platform.ANDROID -> !l.endsWith(".apk")
            Platform.LINUX -> l.endsWith(".apk") || l.endsWith(".exe") || l.endsWith(".msi") || l.endsWith(".dmg")
            Platform.WINDOWS -> l.endsWith(".apk") || l.endsWith(".deb") || l.endsWith(".rpm") ||
                l.endsWith(".appimage") || l.endsWith(".dmg")
        }
    }

    /**
     * 从资产表里挑本平台、本架构的包。
     * 打分：带 x86_64/amd64/x64 加分；明确 ARM 的扣分；带本平台词加分。
     */
    fun pickAsset(e: Entry, assets: List<Pair<String, String>>): Pair<String, String>? {
        val cands = assets.filter { (name, _) ->
            val l = name.lowercase()
            !isForeign(name, e.platform) && e.exts.any { l.endsWith(it) }
        }
        if (cands.isEmpty()) return null
        val osWord = when (e.platform) {
            Platform.ANDROID -> listOf("android", "arm64", "aarch64")
            Platform.LINUX -> listOf("linux")
            Platform.WINDOWS -> listOf("win", "windows")
        }
        val archWord = listOf("x86_64", "amd64", "x64")
        fun score(name: String): Int {
            val l = name.lowercase()
            var s = 0
            if (archWord.any { l.contains(it) }) s += 4
            if (l.contains("arm") || l.contains("aarch64")) s -= 6
            if (osWord.any { l.contains(it) }) s += 2
            if (l.contains("i386") || l.contains("386")) s -= 2
            return s
        }
        return cands.maxByOrNull { score(it.first) }
    }

    /** 兼容旧调用：Android 端只认 apk */
    fun pickApk(assets: List<Pair<String, String>>): Pair<String, String>? =
        pickAsset(list.first { it.platform == Platform.ANDROID }, assets)

    fun decide(
        e: Entry, current: String, tag: String?, assets: List<Pair<String, String>>, prerelease: Boolean = false
    ): Update {
        if (tag == null) return Update(
            e.id, e.name, e.platform, e.repo, current, "", "norelease",
            "仓库里没有已发布的安装包（草稿 release 不算，GitHub 不给别人看）"
        )
        val a = pickAsset(e, assets) ?: return Update(
            e.id, e.name, e.platform, e.repo, current, tag, "noasset",
            "已发布 $tag，但里面没有 ${e.platform.label} 的包"
        )
        val same = current.isNotEmpty() && GithubProbe.norm(current) == GithubProbe.norm(tag)
        if (same) {
            val word = if (e.platform == Platform.ANDROID) "已是最新" else "已下载"
            return Update(e.id, e.name, e.platform, e.repo, current, tag, "uptodate", "$word（$tag）")
        }
        val tagLabel = if (prerelease) "$tag（预发布）" else tag
        val verb = if (e.platform == Platform.ANDROID) "可安装" else "可下载"
        val msg = if (current.isEmpty()) "$verb $tagLabel" else "$current → $tagLabel"
        return Update(e.id, e.name, e.platform, e.repo, current, tag, "update", msg, a.first, a.second)
    }

    fun checkOne(ctx: Context, e: Entry): Update {
        val current = installed(ctx, e.id)
        return try {
            val rel = GithubProbe.release(e.repo)
            decide(e, current, rel?.tag, rel?.assets ?: emptyList(), rel?.prerelease ?: false)
        } catch (t: Throwable) {
            Update(e.id, e.name, e.platform, e.repo, current, "", "error", "检查失败：${t.message}")
        }
    }

    /**
     * 并发查，查到一个就先给一条。每条 20 秒上限，超时补明确失败，绝不静默留空白。
     */
    fun checkAll(ctx: Context, onEach: (Update) -> Unit = {}): List<Update> {
        val pool = Executors.newFixedThreadPool(list.size.coerceAtLeast(1))
        val ecs = ExecutorCompletionService<Update>(pool)
        val out = ArrayList<Update>()
        try {
            list.forEach { e -> ecs.submit(Callable { checkOne(ctx, e) }) }
            repeat(list.size) {
                val f = ecs.poll(20, TimeUnit.SECONDS)
                if (f != null) {
                    val u = runCatching { f.get() }.getOrNull()
                    if (u != null) {
                        out += u
                        onEach(u)
                    }
                }
            }
        } finally {
            pool.shutdownNow()
        }
        list.filter { e -> out.none { it.id == e.id } }.forEach { e ->
            val u = Update(e.id, e.name, e.platform, e.repo, installed(ctx, e.id), "", "error", "检查超时（20 秒无响应）")
            out += u
            onEach(u)
        }
        return out
    }

    /** 下载到私有 Downloads 目录，由 Net 做多源分段并发 */
    fun download(ctx: Context, u: Update, onProgress: (Long, Long) -> Unit = { _, _ -> }): File {
        val f = File(Engine.downloadDir(ctx), u.assetName)
        Net.download(u.assetUrl, f, onProgress)
        if (f.length() < 1024) throw IllegalStateException("下载内容异常（${f.length()} 字节）")
        markInstalled(ctx, u.id, u.latest)
        return f
    }
}
