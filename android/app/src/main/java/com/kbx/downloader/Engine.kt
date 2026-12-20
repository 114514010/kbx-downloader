package com.kbx.downloader

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipInputStream

/**
 * 内核管理器：把用户导入的 libgopeed-arm64-v8a.aar 解出 libgojni.so，
 * 加载后用反射调 com.gopeed.Libgopeed.start()。
 *
 * 为什么用反射：AAR 是运行时导入的，编译期不存在，工程因此可以独立构建。
 */
object Engine {

    private const val SO_NAME = "libgojni.so"
    private const val CLASS_NAME = "com.gopeed.libgopeed.Libgopeed"

    @Volatile var loaded = false; private set
    @Volatile var port = 0; private set
    @Volatile var lastError: String? = null; private set

    fun dir(ctx: Context): File = File(ctx.filesDir, "engine").apply { mkdirs() }

    fun soFile(ctx: Context): File = File(dir(ctx), "lib/$SO_NAME")

    fun downloadDir(ctx: Context): File =
        File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "Downloads").apply { mkdirs() }

    fun kernelPresent(ctx: Context): Boolean = soFile(ctx).exists()

    /** 导入 AAR：拷进私有目录并抽出 .so。返回解出的字节数。 */
    fun importAar(ctx: Context, uri: Uri): Long {
        val aar = File(dir(ctx), "libgopeed.aar")
        ctx.contentResolver.openInputStream(uri)?.use { input ->
            aar.outputStream().use { out -> input.copyTo(out) }
        } ?: throw IllegalStateException("读不到选中的文件")

        if (aar.length() < 1024) throw IllegalStateException("文件太小，不是 AAR")

        val target = soFile(ctx)
        target.parentFile?.mkdirs()
        var found = false
        ZipInputStream(aar.inputStream().buffered()).use { zis ->
            var e = zis.nextEntry
            while (e != null) {
                val n = e.name
                if (!e.isDirectory && (n == SO_NAME || n.endsWith("/$SO_NAME"))) {
                    target.outputStream().use { zis.copyTo(it) }
                    found = true
                    break
                }
                e = zis.nextEntry
            }
        }
        if (!found) throw IllegalStateException("这个 AAR 里没有 $SO_NAME（要 libgopeed-arm64-v8a.aar）")
        if (target.length() < 1024 * 1024) throw IllegalStateException("解出的 .so 只有 ${target.length()} 字节，不像内核")
        return target.length()
    }

    /** 加载 .so 并启动内核，返回 API 端口（本地模式可能是 0，不影响 invoke）。 */
    @Synchronized
    fun start(ctx: Context): Int {
        if (loaded) return port
        val so = soFile(ctx)
        if (!so.exists()) throw IllegalStateException("还没导入内核（设置 → 导入内核 AAR）")
        System.load(so.absolutePath)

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
        loaded -> "内核已就绪${if (port > 0) " (端口 $port)" else ""}"
        kernelPresent(ctx) -> "内核已导入，未启动"
        else -> "未导入内核"
    }
}
