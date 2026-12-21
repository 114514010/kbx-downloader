package com.kbx.downloader

import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 版本探测层。不依赖 Context，可在 JVM 上直接测。
 *
 * 为什么不用 releases/latest 页面：实测所有公共加速站都不透传那里的 302
 * （gh-proxy 跳自己首页、ghps.cc 跳到广告域名），所以国内根本拿不到 tag。
 * 改用 REST API —— 加速站对 API 这种小请求是能代理的。
 *
 * 这里只做「小请求」，超时必须短：下载用的测速排序绝不能出现在这条路径上，
 * 否则一个源卡 15 秒、几个源串起来界面就一直转。
 */
object GithubProbe {

    private const val CACHE_MS = 30 * 60 * 1000L

    data class Release(val tag: String, val assets: List<Pair<String, String>>, val prerelease: Boolean = false)

    /** 单次探测的客户端：6 秒必返，避免任何一个源拖住整条链路 */
    private val quick = Net.client.newBuilder()
        .callTimeout(6, TimeUnit.SECONDS)
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .build()

    private val cache = ConcurrentHashMap<String, Pair<Long, Release?>>()

    /** 上次成功过的前缀，下次优先用它，省一次超时 */
    @Volatile private var goodPrefix: String? = null

    // 国内优先 gh-proxy：实测它代理 API 1 秒内返回，而直连 api.github.com 是 403
    private fun apiUrls(repo: String): List<String> {
        // 用列表而不是 /latest：/latest 会跳过 prerelease，列表还能如实反映「有没有发布过」
        val api = "https://api.github.com/repos/$repo/releases?per_page=5"
        val list = ArrayList<String>()
        goodPrefix?.let { if (it.isNotEmpty()) list += it + api }
        list += "https://gh-proxy.com/$api"
        list += api
        list += "https://ghproxy.net/$api"
        list += "https://gh-proxy.net/$api"
        return list.distinct()
    }

    fun release(repo: String, force: Boolean = false): Release? {
        val hit = cache[repo]
        if (!force && hit != null && System.currentTimeMillis() - hit.first < CACHE_MS) return hit.second
        val r = fetchApi(repo)
        cache[repo] = System.currentTimeMillis() to r
        return r
    }

    private fun fetchApi(repo: String): Release? {
        var lastErr: Throwable? = null
        val tried = ArrayList<String>()
        for (u in apiUrls(repo)) {
            try {
                val req = Request.Builder().url(u)
                    .header("User-Agent", Net.UA)
                    .header("Accept", "application/vnd.github+json")
                    .build()
                quick.newCall(req).execute().use { r ->
                    when {
                        r.code == 404 -> return null          // 这个仓库真没发过 release
                        r.isSuccessful -> {
                            val body = r.body?.string().orEmpty()
                            if (body.isBlank()) throw IllegalStateException("空响应")
                            val arr = org.json.JSONArray(body)
                            for (i in 0 until arr.length()) {
                                val o = arr.optJSONObject(i) ?: continue
                                if (o.optBoolean("draft")) continue      // 草稿对匿名不可见，跳过
                                val tag = o.optString("tag_name")
                                if (tag.isBlank()) continue
                                val list = ArrayList<Pair<String, String>>()
                                o.optJSONArray("assets")?.let { asr ->
                                    for (k in 0 until asr.length()) {
                                        val a = asr.optJSONObject(k) ?: continue
                                        val name = a.optString("name")
                                        val url = a.optString("browser_download_url")
                                        if (name.isNotEmpty() && url.isNotEmpty()) list += name to url
                                    }
                                }
                                goodPrefix = when {
                                    u.startsWith("https://gh-proxy.com/") -> "https://gh-proxy.com/"
                                    u.startsWith("https://ghproxy.net/") -> "https://ghproxy.net/"
                                    u.startsWith("https://gh-proxy.net/") -> "https://gh-proxy.net/"
                                    else -> ""
                                }
                                return Release(tag, list, o.optBoolean("prerelease"))
                            }
                            return null      // 列表为空 = 确实没有发布过任何版本
                        }
                        else -> lastErr = IllegalStateException("HTTP ${r.code}")
                    }
                }
            } catch (t: Throwable) {
                lastErr = t
                tried += u.substringBefore("/repos/")
            }
        }
        throw IllegalStateException(
            "所有通道都不通（${tried.distinct().joinToString("/")}）· ${lastErr?.message ?: lastErr?.javaClass?.simpleName ?: "无响应"}",
            lastErr
        )
    }

    private val hrefRe = Regex("""href="(/[^"]+/releases/download/[^"]+)"""")

    /** 仅用于兜底场景：从 release 页解析资产 */
    fun assets(repo: String, tag: String, prefix: String = ""): List<Pair<String, String>> {
        val req = Request.Builder()
            .url(Net.rewrite(prefix, "https://github.com/$repo/releases/expanded_assets/$tag"))
            .header("User-Agent", Net.UA).build()
        val page = quick.newCall(req).execute().use { r ->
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

    // ---------- 网络诊断 ----------

    data class Diag(val name: String, val ok: Boolean, val ms: Long, val note: String)

    /**
     * 逐个探「查版本」要用的通道，把每条的结果都给用户看。
     * 用户说「连不上」时，这张表能直接指出是哪一段断的。
     */
    fun diagnose(): List<Diag> {
        val probes = listOf(
            "直连 api.github.com" to "https://api.github.com/repos/114514010/course-timetable/releases/latest",
            "gh-proxy 代理" to "https://gh-proxy.com/https://api.github.com/repos/114514010/course-timetable/releases/latest",
            "ghproxy.net 代理" to "https://ghproxy.net/https://api.github.com/repos/114514010/course-timetable/releases/latest",
            "直连 github.com" to "https://github.com/114514010/course-timetable",
        )
        return probes.map { (name, url) ->
            val t0 = System.currentTimeMillis()
            try {
                val req = Request.Builder().url(url).header("User-Agent", Net.UA).build()
                quick.newCall(req).execute().use { r ->
                    val ms = System.currentTimeMillis() - t0
                    val ok = r.isSuccessful || r.code == 404
                    val note = when {
                        r.code == 404 -> "通了，仓库无 release"
                        ok -> "通了 HTTP ${r.code}"
                        else -> "HTTP ${r.code}"
                    }
                    Diag(name, ok, ms, note)
                }
            } catch (t: Throwable) {
                Diag(name, false, System.currentTimeMillis() - t0, t.javaClass.simpleName + "：" + (t.message ?: ""))
            }
        }
    }
}
