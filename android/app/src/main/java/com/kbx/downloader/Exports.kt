package com.kbx.downloader

import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.content.ContentValues
import androidx.core.content.FileProvider
import java.io.File

/**
 * 下载落盘与「让用户找得到」。
 *
 * 引擎只能写应用私有目录（/Android/data/…），而 Android 11 起这个目录
 * 对文件管理器是关闭的 —— 用户在系统里根本翻不到，这就是「下哪去了」的根源。
 * 所以下完统一导出一份到 系统「下载 / 整合下载器」，并且提供另存为。
 */
object Exports {

    const val FOLDER = "整合下载器"

    fun mimeOf(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "apk" -> "application/vnd.android.package-archive"
        "zip" -> "application/zip"
        "gz", "tgz" -> "application/gzip"
        "tar", "xz" -> "application/x-tar"
        "mp4", "mkv" -> "video/*"
        "mp3", "flac" -> "audio/*"
        "jpg", "jpeg", "png", "webp" -> "image/*"
        "pdf" -> "application/pdf"
        "txt", "md" -> "text/plain"
        else -> "application/octet-stream"
    }

    /** 导出到系统下载目录，返回新位置的 Uri */
    fun export(ctx: Context, src: File): Uri {
        if (!src.exists()) throw IllegalStateException("源文件不存在：${src.name}")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = ctx.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, src.name)
                put(MediaStore.Downloads.MIME_TYPE, mimeOf(src.name))
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + FOLDER)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("系统下载目录不可写")
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    src.inputStream().use { it.copyTo(out, 64 * 1024) }
                } ?: throw IllegalStateException("无法写入下载目录")
            } catch (t: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                throw t
            }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return uri
        }
        @Suppress("DEPRECATION")
        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), FOLDER
        )
        if (!dir.exists() && !dir.mkdirs()) throw IllegalStateException("创建下载目录失败")
        val dst = File(dir, src.name)
        src.inputStream().use { i -> dst.outputStream().use { o -> i.copyTo(o, 64 * 1024) } }
        MediaScannerConnection.scanFile(ctx, arrayOf(dst.absolutePath), null, null)
        return Uri.fromFile(dst)
    }

    fun openUri(ctx: Context, uri: Uri, mime: String) {
        val i = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        ctx.startActivity(i)
    }

    /** 私有目录里的文件要交给别的 App 读，必须过 FileProvider */
    fun shareUri(ctx: Context, f: File): Uri =
        FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", f)

    /** 导出的目标显示名，用于界面提示 */
    fun publicHint() = "下载/$FOLDER"
}
