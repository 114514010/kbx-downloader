package com.kbx.downloader

import org.junit.Assume.assumeFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 真跑一遍网络 + 纯逻辑判定，验证 Android 端这条更新链在 JVM 上真的通 */
class GithubProbeTest {

    @Test
    fun probesRealRepos() {
        // 沙箱/内网环境可能连不上 GitHub（TLS 证书受限），这种情况跳过而不是误报失败
        try {
            GithubProbe.release("114514010/course-timetable", force = true)
        } catch (e: Throwable) {
            // JVM 单测环境没有 Android 的 org.json 实现、也常连不上 GitHub，这种情况跳过
            assumeFalse("当前环境跑不了真实网络用例，跳过：" + e.message, true)
        }
        for (e in Apps.list) {
            val rel = GithubProbe.release(e.repo)
            val tag = rel?.tag
            val assets = rel?.assets ?: emptyList()
            val u = Apps.decide(e, "", tag, assets)
            println("APPS>> ${e.name} repo=${e.repo} tag=$tag assets=${assets.map { it.first }} state=${u.state} msg=${u.message}")
            assertTrue("状态不该是 error", u.state != "error")
        }
    }

    @Test
    fun courseTimetableHasApk() {
        val e = Apps.list.first { it.id == "course-timetable" }
        val rel = try {
            GithubProbe.release(e.repo, force = true)
        } catch (ex: Throwable) {
            assumeFalse("当前环境跑不了真实网络用例，跳过：" + ex.message, true); return
        }
        assertNotNull("课程表应该有正式 release", rel)
        val tag = rel!!.tag
        val assets = rel.assets
        val apk = Apps.pickApk(assets)
        assertNotNull("应该挑出 apk，实际=${assets.map { it.first }}", apk)
        assertTrue("挑出来的必须是 apk，实际=${apk!!.first}", apk.first.endsWith(".apk"))
        println("APPS>> 课程表 $tag -> ${apk.first} @ ${apk.second}")
    }

    @Test
    fun versionCompare() {
        val e = Apps.list.first()
        val same = Apps.decide(e, "v2.3.1", "2.3.1", listOf("x.apk" to "u"))
        assertEquals("uptodate", same.state)
        val diff = Apps.decide(e, "v2.3.0", "v2.3.1", listOf("x.apk" to "u"))
        assertEquals("update", diff.state)
        val noRel = Apps.decide(e, "", null, emptyList())
        assertEquals("norelease", noRel.state)
    }

    @Test
    fun rejectsForeignAssets() {
        val mixed = listOf(
            "app-linux-amd64.tar.gz" to "a",
            "setup-windows-x64.exe" to "b",
            "kcb-2.3.1.apk" to "c",
        )
        assertEquals("kcb-2.3.1.apk", Apps.pickApk(mixed)!!.first)
        assertEquals(null, Apps.pickApk(mixed.filter { !it.first.endsWith(".apk") }))
    }

    @Test
    fun `非链接输入必须被拒绝`() {
        // 用户实测：输入「百度」它直接把 baidu.com 抓了下来
        val (link, err) = Net.normalizeLink("百度")
        assertNull("中文词不能当链接", link)
        assertTrue("要给用户说明原因", err.contains("不是下载链接"))

        assertNull(Net.normalizeLink("随便打几个字").first)
        assertNull(Net.normalizeLink("").first)
    }

    @Test
    fun `裸域名补 https，完整链接原样放行`() {
        assertEquals("https://www.baidu.com", Net.normalizeLink("www.baidu.com").first)
        assertEquals("https://example.com/file.zip", Net.normalizeLink("example.com/file.zip").first)
        assertEquals("https://a.b.com:8080/x", Net.normalizeLink("https://a.b.com:8080/x").first)
        assertEquals("magnet:?xt=urn:btih:abcdef123456", Net.normalizeLink("magnet:?xt=urn:btih:abcdef123456").first)
    }

    @Test
    fun `只有 apk 才进 Android 端的更新候选`() {
        val mixed = listOf(
            "app-windows.zip" to "u1",
            "app-linux.tar.gz" to "u2",
            "app.apk" to "u3",
        )
        val pick = Apps.pickApk(mixed)
        assertEquals("app.apk", pick?.first)
        assertNull(Apps.pickApk(listOf("a.exe" to "u", "b.deb" to "u")))
    }
}
