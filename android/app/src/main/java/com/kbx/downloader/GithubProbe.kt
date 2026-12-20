package com.kbx.downloader

import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLDecoder
import java.util.concurrent.TimeUnit

/**
 * 纯网络探测层，不依赖 Context，方便在 JVM 上直接跑测试。
 *
 * 不用 api.github.com：匿名只有 60 次/小时，实测直接 403。
 * 改读 releases/latest 的 302 Location 拿 tag，再抓 expanded_assets 页面里的资产链接，
 * 两个请求都不消耗 API 配额。
 */
object GithubProbe {

    private const val UA = "kbx-launcher/0.1"

    /** 不跟随重定向，用来读 Location */
    private val plain = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    /** 真下载用，跟随重定向 */
    val follow = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    fun get(url: String): String? = try {
        val req = Request.Builder().url(url).header("User-Agent", UA).build()
        plain.newCall(req).execute().use { r -> if (!r.isSuccessful) null else r.body?.string() }
    } catch (t: Throwable) {
        null
    }

    /** 返回 tag；仓库没正式发布过 release 则返回 null */
    fun latestTag(repo: String): String? = try {
        val req = Request.Builder()
            .url("https://github.com/$repo/releases/latest")
            .header("User-Agent", UA)
            .build()
        plain.newCall(req).execute().use { r ->
            val loc = r.header("Location") ?: return null
            if (!loc.contains("/releases/tag/")) return null
            val raw = loc.substringAfter("/releases/tag/").substringBefore("?").substringBefore("#")
            runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw).ifBlank { null }
        }
    } catch (t: Throwable) {
        null
    }

    // 结尾那个引号不能省：匹配 href="…releases/download/…"
    private val hrefRe = Regex("""href="(/[^"]+/releases/download/[^"]+)"""")

    fun assets(repo: String, tag: String): List<Pair<String, String>> {
        val page = get("https://github.com/$repo/releases/expanded_assets/$tag") ?: return emptyList()
        val seen = HashSet<String>()
        val out = ArrayList<Pair<String, String>>()
        for (m in hrefRe.findAll(page)) {
            val path = m.groupValues[1]
            val name = path.substringAfterLast('/')
            if (!seen.add(name)) continue
            out += name to "https://github.com$path"
        }
        return out
    }

    fun norm(v: String) = v.trim().lowercase().removePrefix("v")
}
