package com.kbx.downloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 真跑一遍网络 + 纯逻辑判定，验证 Android 端这条更新链在 JVM 上真的通 */
class GithubProbeTest {

    @Test
    fun probesRealRepos() {
        for (e in Apps.list) {
            val tag = GithubProbe.latestTag(e.repo)
            val assets = if (tag == null) emptyList() else GithubProbe.assets(e.repo, tag)
            val u = Apps.decide(e, "", tag, assets)
            println("APPS>> ${e.name} repo=${e.repo} tag=$tag assets=${assets.map { it.first }} state=${u.state} msg=${u.message}")
            assertTrue("状态不该是 error", u.state != "error")
        }
    }

    @Test
    fun courseTimetableHasApk() {
        val e = Apps.list.first { it.id == "course-timetable" }
        val tag = GithubProbe.latestTag(e.repo)
        assertNotNull("课程表应该有正式 release", tag)
        val assets = GithubProbe.assets(e.repo, tag!!)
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
}
