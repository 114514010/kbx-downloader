package com.kbx.downloader

import android.content.Context
import okhttp3.Request
import java.io.File

/**
 * 本端的应用清单与 GitHub 自动更新。清单只列 Android 能装的东西（.apk）。
 * 网络探测在 GithubProbe 里，这里只管清单、版本比较和落盘。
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
            val tag = GithubProbe.latestTag(e.repo)
            decide(e, current, tag, if (tag == null) emptyList() else GithubProbe.assets(e.repo, tag))
        } catch (t: Throwable) {
            Update(e.id, e.name, e.repo, current, "", "error", "检查失败：${t.message}")
        }
    }

    fun checkAll(ctx: Context): List<Update> = list.map { checkOne(ctx, it) }

    /** 下载到私有 Downloads 目录，返回文件 */
    fun download(ctx: Context, u: Update, onProgress: (Long, Long) -> Unit = { _, _ -> }): File {
        val dir = Engine.downloadDir(ctx)
        val f = File(dir, u.assetName)
        val req = Request.Builder().url(u.assetUrl).header("User-Agent", "kbx-launcher/0.1").build()
        GithubProbe.follow.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw IllegalStateException("HTTP ${r.code}")
            val total = r.body?.contentLength() ?: -1L
            r.body!!.byteStream().use { input ->
                f.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    var last = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (done - last > 512 * 1024) { last = done; onProgress(done, total) }
                    }
                }
            }
        }
        if (f.length() < 1024) throw IllegalStateException("下载内容异常（${f.length()} 字节）")
        markInstalled(ctx, u.id, u.latest)
        return f
    }
}
