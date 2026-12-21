package com.kbx.downloader

import android.content.Context
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 本端的应用清单与 GitHub 自动更新。清单只列 Android 能装的东西（.apk）。
 * 版本探测在 GithubProbe，下载在 Net，这里只管清单、版本比较和落盘。
 */
object Apps {

    data class Entry(val id: String, val name: String, val repo: String)

    // Android 端清单：只认 apk
    val list = listOf(
        Entry("course-timetable", "课程表", "114514010/course-timetable"),
        Entry("linux-box", "LinuxBox 容器", "114514010/linux-box"),
        Entry("screen-translate-android", "识屏翻译", "114514010/screen-translate-android"),
    )

    data class Update(
        val id: String,
        val name: String,
        val repo: String,
        val current: String,
        val latest: String,
        val state: String,      // update / uptodate / norelease / noasset / error
        val message: String,
        val assetName: String = "",
        val assetUrl: String = "",
    )

    private fun sp(ctx: Context) = ctx.getSharedPreferences("kbx", Context.MODE_PRIVATE)

    fun installed(ctx: Context, id: String): String = sp(ctx).getString("installed_$id", "") ?: ""

    fun markInstalled(ctx: Context, id: String, v: String) {
        sp(ctx).edit().putString("installed_$id", v).apply()
    }

    /** 只挑 apk，且明确排除别端产物 */
    fun pickApk(assets: List<Pair<String, String>>): Pair<String, String>? =
        assets.firstOrNull { (name, _) ->
            val low = name.lowercase()
            low.endsWith(".apk") &&
                !low.contains("windows") && !low.contains("linux") && !low.contains("darwin")
        }

    /** 纯逻辑：给定当前版本、最新 tag、资产表，算出该做什么 */
    fun decide(e: Entry, current: String, tag: String?, assets: List<Pair<String, String>>): Update {
        if (tag == null) return Update(e.id, e.name, e.repo, current, "", "norelease", "仓库还没有发布任何安装包")
        val apk = pickApk(assets)
            ?: return Update(e.id, e.name, e.repo, current, tag, "noasset", "已发布 $tag，但这个版本里没有 apk")
        if (current.isNotEmpty() && GithubProbe.norm(current) == GithubProbe.norm(tag)) {
            return Update(e.id, e.name, e.repo, current, tag, "uptodate", "已是最新（$tag）")
        }
        val msg = if (current.isEmpty()) "可安装 $tag" else "$current → $tag"
        return Update(e.id, e.name, e.repo, current, tag, "update", msg, apk.first, apk.second)
    }

    fun checkOne(ctx: Context, e: Entry): Update {
        val current = installed(ctx, e.id)
        return try {
            val rel = GithubProbe.release(e.repo)
            decide(e, current, rel?.tag, rel?.assets ?: emptyList())
        } catch (t: Throwable) {
            Update(e.id, e.name, e.repo, current, "", "error", "检查失败：${t.message}")
        }
    }

    /**
     * 并发查，但**查到一个就先给一条** —— 三个仓库串起来查，界面会长时间停在「检查中…」。
     * 每个任务 20 秒上限，超时补一条明确的失败，绝不静默留空白。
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
            val u = Update(e.id, e.name, e.repo, installed(ctx, e.id), "", "error", "检查超时（20 秒无响应）")
            out += u
            onEach(u)
        }
        return out
    }

    /** 下载到私有 Downloads 目录，交给 Net 做多源分段并发 */
    fun download(ctx: Context, u: Update, onProgress: (Long, Long) -> Unit = { _, _ -> }): File {
        val f = File(Engine.downloadDir(ctx), u.assetName)
        Net.download(u.assetUrl, f, onProgress)
        if (f.length() < 1024) throw IllegalStateException("下载内容异常（${f.length()} 字节）")
        markInstalled(ctx, u.id, u.latest)
        return f
    }
}
