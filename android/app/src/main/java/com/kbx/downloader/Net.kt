package com.kbx.downloader

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 国内网络适配层。
 *
 * 实测结论（2026-12）：
 *  - 公共加速站「元数据」还能用，但大文件基本全废：gh-proxy 拉 53MB 只有 30KB/s，
 *    ghproxy.cc / ddlc / geekertao 返回 429，mirror.ghproxy 503，ghps.cc 会跳到广告域名。
 *  - 所以策略是：版本信息走 API 代理（小请求快），文件下载走「多源 + HTTP Range 分段并发」，
 *    单条连接慢没关系，多条并行叠起来速度才够。
 *  - 所有源都先实测再排序，不在代码里假设谁快。
 */
object Net {

    const val UA = "kbx-launcher/0.3"

    data class Source(val name: String, val prefix: String)

    /** 候选前缀源，""=直连 GitHub */
    val BUILTIN_SOURCES = listOf(
        Source("直连", ""),
        Source("gh-proxy", "https://gh-proxy.com/"),
        Source("ghproxy.net", "https://ghproxy.net/"),
        Source("gh-proxy.net", "https://gh-proxy.net/"),
        Source("ghproxy.cc", "https://ghproxy.cc/"),
        Source("ddlc", "https://gh.ddlc.top/"),
        Source("geekertao", "https://ghfile.geekertao.top/"),
    )

    val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    /**
     * 链接校验。之前任何字符串都直接丢给引擎，所以输入「百度」它真去抓了 baidu.com。
     * 现在只放行真正的下载链接；裸域名补 https；其余一律拒绝并说明原因。
     */
    fun normalizeLink(raw: String): Pair<String?, String> {
        val s = raw.trim()
        if (s.isEmpty()) return null to "请输入下载链接"
        if (s.startsWith("magnet:?", ignoreCase = true)) {
            return if (s.length > 12) s to "" else null to "磁力链接不完整"
        }
        val lower = s.lowercase()
        if (lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("ftp://")) {
            return if (s.length < 12) null to "链接不完整" else s to ""
        }
        if (lower.startsWith("www.")) return "https://$s" to ""
        val domain = Regex("""^[a-zA-Z0-9-]+(\.[a-zA-Z0-9-]+)+(:\d+)?(/[^\s]*)?$""")
        if (domain.matches(s)) return "https://$s" to ""
        return null to "「$s」不是下载链接。要下网页请直接在浏览器打开；这里只收 http/https/ftp 或磁力链接"
    }

    fun rewrite(prefix: String, url: String) = if (prefix.isEmpty()) url else prefix + url

    // ---------- 源测速 ----------

    @Volatile private var rankedCache: List<Source>? = null
    @Volatile private var rankedAt = 0L

    /**
     * 对每个源抓同一段 256KB 测速，按「能否连 + 快慢」排序。
     * 测速用我们自己的 release 资产，稳定且一定存在。
     */
    fun rankedSources(force: Boolean = false): List<Source> {
        val cached = rankedCache
        if (!force && cached != null && System.currentTimeMillis() - rankedAt < 30 * 60 * 1000L) return cached

        val probeUrl = "https://github.com/114514010/kbx-downloader/releases/download/v0.2.0/kbx-downloader-linux-amd64.tar.gz"
        val pool = Executors.newFixedThreadPool(BUILTIN_SOURCES.size)
        val scored = BUILTIN_SOURCES.map { s ->
            pool.submit<Pair<Source, Long>> {
                val t0 = System.currentTimeMillis()
                val ok = try {
                    val req = Request.Builder().url(rewrite(s.prefix, probeUrl))
                        .header("User-Agent", UA).header("Range", "bytes=0-262143").build()
                    client.newCall(req).execute().use { r ->
                        (r.isSuccessful || r.code == 206) && (r.body?.bytes()?.size ?: 0) > 1000
                    }
                } catch (t: Throwable) {
                    false
                }
                s to if (ok) System.currentTimeMillis() - t0 else Long.MAX_VALUE
            }
        }
        val result = scored.map { it.get() }
            .filter { it.second != Long.MAX_VALUE }
            .sortedBy { it.second }
            .map { it.first }
        pool.shutdownNow()

        // 一个都测不通就退回「直连 + 全部候选」，宁可慢也别直接报错
        val finalList = if (result.isEmpty()) BUILTIN_SOURCES else result
        rankedCache = finalList
        rankedAt = System.currentTimeMillis()
        return finalList
    }

    fun sourceNames(): String = rankedSources().joinToString(" → ") { it.name }

    // ---------- 分段并发下载 ----------

    private fun probeSize(url: String, prefix: String): Pair<Long, Boolean> {
        val req = Request.Builder().url(rewrite(prefix, url))
            .header("User-Agent", UA).header("Range", "bytes=0-0").build()
        return try {
            client.newCall(req).execute().use { r ->
                val cr = r.header("Content-Range")   // bytes 0-0/55987818
                val total = cr?.substringAfter('/')?.toLongOrNull() ?: -1L
                val rangeOk = r.code == 206
                if (total <= 0) {
                    val len = r.body?.contentLength() ?: -1L
                    len to false
                } else {
                    total to rangeOk
                }
            }
        } catch (t: Throwable) {
            -1L to false
        }
    }

    /**
     * 多源分段并发下载。
     * 服务器支持 Range 就切 8 段并行（每段从不同源取，谁快谁多干）；
     * 不支持就退回单流顺序下。
     */
    fun download(url: String, dest: File, onProgress: (Long, Long) -> Unit = { _, _ -> }): Long {
        val sources = rankedSources()
        var size = -1L
        var rangeOk = false
        var picked: Source? = null
        for (s in sources) {
            val (sz, ok) = probeSize(url, s.prefix)
            if (sz > 0) { size = sz; rangeOk = ok; picked = s; break }
        }
        dest.parentFile?.mkdirs()
        if (size <= 0 || !rangeOk || picked == null || size < 2L * 1024 * 1024) {
            return downloadSingle(url, dest, sources, onProgress)
        }

        val segments = 8
        val partSize = (size + segments - 1) / segments
        val done = AtomicLong(0)
        val lock = Any()
        RandomAccessFile(dest, "rw").use { raf -> raf.setLength(size) }

        val pool = Executors.newFixedThreadPool(segments)
        val tasks = (0 until segments).map { i ->
            val start = i * partSize
            val end = minOf(start + partSize - 1, size - 1)
            pool.submit {
                if (start > end) return@submit
                var cursor = start
                var srcIdx = 0
                while (cursor <= end) {
                    val src = sources[srcIdx % sources.size]
                    try {
                        val req = Request.Builder().url(rewrite(src.prefix, url))
                            .header("User-Agent", UA)
                            .header("Range", "bytes=$cursor-$end").build()
                        client.newCall(req).execute().use { r ->
                            // 只认 206：200 表示这个源忽略了 Range，会从 0 发整个文件，按偏移写进去必然错位
                            if (r.code != 206) throw IllegalStateException("源不支持分段 HTTP ${r.code}")
                            r.body?.byteStream()?.use { input ->
                                RandomAccessFile(dest, "rw").use { out ->
                                    out.seek(cursor)
                                    val buf = ByteArray(64 * 1024)
                                    while (cursor <= end) {
                                        val n = input.read(buf, 0, minOf(buf.size.toLong(), end - cursor + 1).toInt())
                                        if (n <= 0) break
                                        out.write(buf, 0, n)
                                        cursor += n
                                        val now = done.addAndGet(n.toLong())
                                        if (now % (256 * 1024) < 64 * 1024) onProgress(now, size)
                                    }
                                    // 段没下完就结束，说明被掐断，必须换源重试
                                    if (cursor <= end) throw IllegalStateException("分段未下完")
                                }
                            }
                        }
                    } catch (t: Throwable) {
                        srcIdx++
                        if (srcIdx > sources.size * 2) throw t
                    }
                }
            }
        }
        tasks.forEach { runCatching { it.get() } }
        pool.shutdownNow()
        onProgress(dest.length(), size)
        if (dest.length() != size) throw IllegalStateException("下载不完整（${dest.length()}/$size）")
        return size
    }

    private fun downloadSingle(
        url: String, dest: File, sources: List<Source>, onProgress: (Long, Long) -> Unit
    ): Long {
        var last: Throwable? = null
        for (s in sources) {
            try {
                val req = Request.Builder().url(rewrite(s.prefix, url)).header("User-Agent", UA).build()
                client.newCall(req).execute().use { r ->
                    if (!r.isSuccessful) throw IllegalStateException("HTTP ${r.code}")
                    val total = r.body?.contentLength() ?: -1L
                    r.body!!.byteStream().use { input ->
                        dest.outputStream().use { out ->
                            val buf = ByteArray(128 * 1024)
                            var done = 0L; var mark = 0L
                            while (true) {
                                val n = input.read(buf); if (n <= 0) break
                                out.write(buf, 0, n); done += n
                                if (done - mark > 256 * 1024) { mark = done; onProgress(done, total) }
                            }
                        }
                    }
                }
                if (dest.length() > 1024) return dest.length()
                last = IllegalStateException("内容异常")
            } catch (t: Throwable) {
                last = t; dest.delete()
            }
        }
        throw IllegalStateException("下载失败：${last?.message ?: "所有源都不通"}", last)
    }
}
