package com.kbx.downloader

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 内核管理器。内核（libgojni.so + 它的 Java 桥）已经打进 APK，随装随用，不需要手动导入。
 *
 * 加载顺序不能反：
 *   1. System.loadLibrary("gojni") —— 必须走 loadLibrary，不能自己 System.load(绝对路径)。
 *      targetSdk 34 在 Android 14+ 上禁止从可写目录 dlopen，从私有目录加载会直接被系统拒绝。
 *   2. Class.forName("com.gopeed.libgopeed.Libgopeed") —— 这个类的 static 块会调 native 的
 *      _init()，必须排在上一步之后。
 */
object Engine {

    private const val CLASS_NAME = "com.gopeed.libgopeed.Libgopeed"

    @Volatile var loaded = false; private set
    @Volatile var port = 0; private set
    @Volatile var lastError: String? = null; private set

    fun downloadDir(ctx: Context): File =
        File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "Downloads").apply { mkdirs() }

    /** 加载并启动内核，返回 API 端口（本地模式可能是 0，不影响进程内调用）。 */
    @Synchronized
    fun start(ctx: Context): Int {
        if (loaded) return port
        try {
            System.loadLibrary("gojni")
        } catch (t: Throwable) {
            // 已经加载过会走到这里，忽略；其余情况是真失败
            if (!t.message.orEmpty().contains("already loaded")) {
                lastError = t.message
                throw IllegalStateException("内核加载失败：${t.message ?: t.javaClass.simpleName}", t)
            }
        }

        val cls = Class.forName(CLASS_NAME)
        val cfg = JSONObject().apply {
            put("storageDir", File(ctx.filesDir, "gopeed").absolutePath)
            put("tempDir", File(ctx.cacheDir, "gopeed").absolutePath)
            put("whiteDownloadDirs", JSONArray().put(downloadDir(ctx).absolutePath))
            put("network", "tcp")
            put("address", "127.0.0.1:0")
            put("refreshInterval", 500)
        }
        val p = (cls.getMethod("start", String::class.java).invoke(null, cfg.toString()) as Number).toInt()
        port = p
        loaded = true
        lastError = null
        Gopeed.attach()
        return p
    }

    fun statusText(ctx: Context): String = when {
        loaded -> "内核已就绪${if (port > 0) " · 端口 $port" else ""}"
        lastError != null -> "内核未启动：$lastError"
        else -> "内核待启动（已内置，无需导入）"
    }
}
