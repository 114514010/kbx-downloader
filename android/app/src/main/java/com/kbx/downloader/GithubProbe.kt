package com.kbx.downloader

import okhttp3.Request
import org.json.JSONObject
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap

/**
 * 版本探测层。不依赖 Context，可在 JVM 上直接测。
 *
 * 为什么不用 releases/latest 页面：实测所有公共加速站都不透传那里的 302
 * （gh-proxy 跳自己首页、ghps.cc 跳到广告域名），所以国内根本拿不到 tag。
 * 改用 REST API —— gh-proxy 这类站对 API 的小请求是能代理的，实测 1 秒内返回。
 *
 * 顺序：直连 API → gh-proxy 代理 API → 其它代理 API → 最后才退回页面解析。
 * 全程带 30 分钟缓存，避免每次进 App 都重复打。
 */
object GithubProbe {

    private const val UA = "kbx-launcher/0.3"
    private const val CACHE_MS = 30 * 60 * 1000L

    data class Release(val tag: String, val assets: List<Pair<String, String>>)

    private val cache = ConcurrentHashMap<String, Pair<Long, Release?>>()

    private fun apiUrls(repo: String) = listOf(
        "https://api.github.com/repos/$repo/releases/latest",
        "https://gh-proxy.com/https://api.github.com/repos/$repo/releases/latest",
        "https://ghproxy.net/https://api.github.com/repos/$repo/releases/latest",
        "https://gh-proxy.net/https://api.github.com/repos/$repo/releases/latest",
        "https://ghproxy.cc/https://api.github.com/repos/$repo/releases/latest",
    )

    /** 拿 tag + 资产；null 表示仓库确实没发过 release */
    fun release(repo: String, force: Boolean = false): Release? {
        val hit = cache[repo]
        if (!force && hit != null && System.currentTimeMillis() - hit.first < CACHE_MS) return hit.second
        val r = fetchApi(repo) ?: fetchPage(repo)
        cache[repo] = System.currentTimeMillis() to r
        return r
    }

    private fun fetchApi(repo: String): Release? {
        var lastErr: Throwable? = null
        for (u in apiUrls(repo)) {
            try {
                val req = Request.Builder().url(u)
                    .header("User-Agent", UA)
                    .header("Accept", "application/vnd.github+json")
                    .build()
                Net.client.newCall(req).execute().use { r ->
                    when {
                        r.code == 404 -> return null          // 这个仓库真没发过 release
                        r.isSuccessful -> {
                            val body = r.body?.string().orEmpty()
                            if (body.isBlank()) throw IllegalStateException("空响应")
                            val o = JSONObject(body)
                            val tag = o.optString("tag_name")
                            if (tag.isBlank()) return null
                            val list = ArrayList<Pair<String, String>>()
                            val arr = o.optJSONArray("assets")
                            if (arr != null) {
                                for (i in 0 until arr.length()) {
                                    val a = arr.optJSONObject(i) ?: continue
                                    val name = a.optString("name")
                                    val url = a.optString("browser_download_url")
                                    if (name.isNotEmpty() && url.isNotEmpty()) list += name to url
                                }
                            }
                            return Release(tag, list)
                        }
                        else -> lastErr = IllegalStateException("HTTP ${r.code}")
                    }
                }
            } catch (t: Throwable) {
                lastErr = t
            }
        }
        throw IllegalStateException(
            "版本查询失败：${lastErr?.message ?: lastErr?.javaClass?.simpleName ?: "所有接口都不通"}", lastErr
        )
    }

    /** 兜底：解析 releases/latest 的 302 + expanded_assets 页面（部分环境直连可用） */
    private fun fetchPage(repo: String): Release? {
        var lastErr: Throwable? = null
        for (s in Net.rankedSources()) {
            try {
                val req = Request.Builder()
                    .url(Net.rewrite(s.prefix, "https://github.com/$repo/releases/latest"))
                    .header("User-Agent", UA).build()
                val loc = Net.client.newCall(req).execute().use { r ->
                    if (r.code >= 400) throw IllegalStateException("HTTP ${r.code}")
                    r.header("Location") ?: throw IllegalStateException("没有跳转头")
                }
                if (!loc.contains("/releases/tag/")) return null   // 跳去 /releases = 没发版
                val raw = loc.substringAfter("/releases/tag/").substringBefore("?").substringBefore("#")
                val tag = runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
                if (tag.isBlank()) return null
                return Release(tag, assets(repo, tag, s.prefix))
            } catch (t: Throwable) {
                lastErr = t
            }
        }
        throw IllegalStateException(
            "版本查询失败：${lastErr?.message ?: "所有源都不通"}", lastErr
        )
    }

    private val hrefRe = Regex("""href="(/[^"]+/releases/download/[^"]+)"""")

    fun assets(repo: String, tag: String, prefix: String = ""): List<Pair<String, String>> {
        val req = Request.Builder()
            .url(Net.rewrite(prefix, "https://github.com/$repo/releases/expanded_assets/$tag"))
            .header("User-Agent", UA).build()
        val page = Net.client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw IllegalStateException("HTTP ${r.code}")
            r.body?.string().orEmpty()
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
