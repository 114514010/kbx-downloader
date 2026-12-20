package com.kbx.downloader

import org.json.JSONObject
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Gopeed 内核的类型化封装。全部走 gomobile 的进程内 RPC（InvokeAsync）,
 * 不起 HTTP 端口，也不需要 apiToken。
 */
object Gopeed {

    private const val CLASS_NAME = "com.gopeed.libgopeed.Libgopeed"
    private const val LISTENER = "com.gopeed.libgopeed.InvokeResultListener"
    private const val EVENT_LISTENER = "com.gopeed.libgopeed.TaskEventListener"

    private var cls: Class<*>? = null
    private var listenerCls: Class<*>? = null
    private var eventCls: Class<*>? = null

    private val seq = AtomicLong(0)
    private val pending = ConcurrentHashMap<Long, (Boolean, String) -> Unit>()

    /** 事件回调：payload 是 TaskEvent 的 JSON */
    @Volatile var onEvent: ((String) -> Unit)? = null

    private var subscribed = false

    fun attach() {
        if (cls != null) return
        cls = Class.forName(CLASS_NAME)
        listenerCls = Class.forName(LISTENER)
        eventCls = Class.forName(EVENT_LISTENER)
    }

    fun ready(): Boolean = Engine.loaded && cls != null

    /** 通用调用：method 通常是 "GET"/"POST"/"DELETE" */
    fun invoke(method: String, path: String, query: String = "", body: String = "", cb: (Boolean, String) -> Unit) {
        val c = cls
        val lc = listenerCls
        if (c == null || lc == null) { cb(false, "内核未加载"); return }

        val id = seq.incrementAndGet()
        pending[id] = cb

        val proxy = Proxy.newProxyInstance(lc.classLoader, arrayOf(lc)) { _, m, args ->
            if (m.name == "onResult" && args != null && args.size >= 3) {
                val rid = (args[0] as Number).toLong()
                val ok = args[1] as Boolean
                val payload = args[2] as? String ?: ""
                pending.remove(rid)?.invoke(ok, payload)
            }
            null
        }

        try {
            c.getMethod(
                "invokeAsync",
                String::class.java, String::class.java, String::class.java, String::class.java,
                Long::class.javaPrimitiveType, lc
            ).invoke(null, method, path, query, body, id, proxy)
        } catch (t: Throwable) {
            pending.remove(id)
            cb(false, "调用内核失败: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    /** 订阅任务事件（开始/进度/完成/错误/暂停/删除） */
    fun subscribe(onPayload: (String) -> Unit) {
        onEvent = onPayload
        if (subscribed) return
        val c = cls ?: return
        val ec = eventCls ?: return
        val mask = try {
            c.getMethod("liveActivityTaskEventMask").invoke(null) as Long
        } catch (t: Throwable) {
            // 拿不到就用进度位兜底：-1 在 Go 侧表示全量
            -1L
        }
        val proxy = Proxy.newProxyInstance(ec.classLoader, arrayOf(ec)) { _, m, args ->
            if (m.name == "onTaskEvent" && args != null && args.isNotEmpty()) {
                (args[0] as? String)?.let { onEvent?.invoke(it) }
            }
            null
        }
        try {
            c.getMethod("subscribeTaskEvents", Long::class.javaPrimitiveType, ec)
                .invoke(null, mask, proxy)
            subscribed = true
        } catch (t: Throwable) {
            // 订阅失败不致命，UI 仍可轮询任务列表
        }
    }

    // ---------- 任务模型 ----------

    data class Task(
        val id: String,
        val name: String,
        val status: String,
        val downloaded: Long,
        val total: Long,
        val speed: Long,
        val error: String?,
        val url: String,
    ) {
        val percent: Int
            get() = if (total > 0) ((downloaded * 100) / total).toInt().coerceIn(0, 100) else 0
    }

    fun parseTasks(json: String): List<Task> {
        val arr = try {
            JSONObject(json).optJSONArray("data") ?: return emptyList()
        } catch (t: Throwable) {
            return emptyList()
        }
        val out = ArrayList<Task>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out += parseTask(o, 0)
        }
        return out
    }

    private fun parseTask(o: JSONObject, depth: Int): Task {
        val meta = o.optJSONObject("meta")
        val res = meta?.optJSONObject("res")
        val req = meta?.optJSONObject("req")
        val prog = o.optJSONObject("progress")
        val url = req?.optString("url").orEmpty()
        val name = res?.optString("name").orEmpty().ifBlank {
            url.substringAfterLast('/').substringBefore('?').ifBlank { o.optString("id") }
        }
        return Task(
            id = o.optString("id"),
            name = name,
            status = o.optString("status", "unknown"),
            downloaded = prog?.optLong("downloaded", 0) ?: 0,
            total = res?.optLong("size", 0) ?: 0,
            speed = prog?.optLong("speed", 0) ?: 0,
            error = o.optJSONObject("error")?.optString("message"),
            url = url,
        )
    }
}

fun humanSize(b: Long): String = when {
    b <= 0 -> "—"
    b < 1024 -> "$b B"
    b < 1024 * 1024 -> "%.1f KB".format(b / 1024.0)
    b < 1024L * 1024 * 1024 -> "%.1f MB".format(b / 1024.0 / 1024.0)
    else -> "%.2f GB".format(b / 1024.0 / 1024.0 / 1024.0)
}

fun statusZh(s: String): String = when (s) {
    "running" -> "下载中"
    "wait" -> "排队中"
    "pause" -> "已暂停"
    "done" -> "已完成"
    "error" -> "失败"
    else -> s
}
