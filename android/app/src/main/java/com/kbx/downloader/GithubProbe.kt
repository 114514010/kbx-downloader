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

    /** 取页面正文；网络失败直接抛，别把「连不上」伪装成「没有」 */
    fun get(url: String): String {
        val req = Request.Builder().url(url).header("User-Agent", UA).build()
        val r = try {
            plain.newCall(req).execute()
        } catch (t: Throwable) {
            throw IllegalStateException("连不上 GitHub：${t.message ?: t.javaClass.simpleName}", t)
        }
        r.use {
            if (!it.isSuccessful) throw IllegalStateException("GitHub 返回 HTTP ${it.code}")
            return it.body?.string() ?: ""
        }
    }

    /**
     * 返回 tag；仓库真的没发布过 release 才返回 null。
     * 连不上、证书错、被限流都抛异常，让 UI 显示「检查失败」而不是「没发版」。
     */
    fun latestTag(repo: String): String? {
        val req = Request.Builder()
            .url("https://github.com/$repo/releases/latest")
            .header("User-Agent", UA)
            .build()
        val r = try {
            plain.newCall(req).execute()
        } catch (t: Throwable) {
            throw IllegalStateException("连不上 GitHub：${t.message ?: t.javaClass.simpleName}", t)
        }
        r.use {
            if (it.code >= 400) throw IllegalStateException("GitHub 返回 HTTP ${it.code}")
            val loc = it.header("Location")
                ?: throw IllegalStateException("GitHub 返回 ${it.code}，没有跳转到 release 页")
            if (!loc.contains("/releases/tag/")) return null   // 跳去 /releases = 确实没发版
            val raw = loc.substringAfter("/releases/tag/").substringBefore("?").substringBefore("#")
            return runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw).ifBlank { null }
        }
    }

    private val hrefRe = Regex("""href="(/[^"]+/releases/download/[^"]+)"""")

    fun assets(repo: String, tag: String): List<Pair<String, String>> {
        val page = try {
            get("https://github.com/$repo/releases/expanded_assets/$tag")
        } catch (t: Throwable) {
            throw IllegalStateException("读不到 $tag 的资产列表：${t.message}", t)
        }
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
