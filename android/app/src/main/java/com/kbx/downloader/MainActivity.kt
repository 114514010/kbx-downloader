package com.kbx.downloader

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

class MainActivity : ComponentActivity() {

    private var status by mutableStateOf("")
    private var tasks by mutableStateOf<List<Gopeed.Task>>(emptyList())
    private var updates by mutableStateOf<List<Apps.Update>>(emptyList())
    private var checking by mutableStateOf(false)
    private var askUpdate by mutableStateOf(false)
    private var diag by mutableStateOf<List<GithubProbe.Diag>?>(null)
    private var diagRunning by mutableStateOf(false)

    /** 已导出到公共下载目录的任务，避免每次轮询重复复制 */
    private val exportedIds = HashSet<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        status = Engine.statusText(this)
        // Android 9 及以下导出到公共「下载」目录需要写外部存储权限
        if (Build.VERSION.SDK_INT in 23..28 &&
            checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE), 1001)
        }
        autoStartEngine()

        // 任务列表轮询 + 下完自动导出
        lifecycleScope.launch {
            while (true) {
                if (Gopeed.ready()) {
                    withContext(Dispatchers.IO) {
                        Gopeed.invoke("GET", "/api/v1/tasks") { ok, payload ->
                            if (ok) {
                                val parsed = Gopeed.parseTasks(payload)
                                runOnUiThread {
                                    tasks = parsed
                                    autoExport(parsed)
                                }
                            }
                        }
                    }
                }
                delay(800)
            }
        }

        checkUpdates(showDialog = true)

        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Home(
                        status = status,
                        tasks = tasks,
                        updates = updates,
                        checking = checking,
                        askUpdate = askUpdate,
                        diag = diag,
                        diagRunning = diagRunning,
                        onStartEngine = ::autoStartEngine,
                        onAdd = ::addTask,
                        onInstallApk = ::installApk,
                        onInstallUpdate = ::installUpdate,
                        onRecheck = { checkUpdates(showDialog = false) },
                        onDismissUpdate = { askUpdate = false },
                        onDiagnose = ::runDiagnose,
                        onDismissDiag = { diag = null },
                    )
                }
            }
        }
    }

    private fun autoStartEngine() {
        if (Engine.loaded) {
            status = Engine.statusText(this)
            return
        }
        status = "正在启动内核…"
        Thread {
            runCatching { Engine.start(this) }
                .onSuccess { p ->
                    Gopeed.subscribe { payload ->
                        runOnUiThread { tasks = mergeEvent(tasks, payload) }
                    }
                    runOnUiThread { status = "内核已就绪${if (p > 0) " · 端口 $p" else ""}" }
                }
                .onFailure { e -> runOnUiThread { status = "内核启动失败：${e.message}" } }
        }.start()
    }

    /** 查到一条就刷一条，不让界面一直停在「检查中…」 */
    private fun checkUpdates(showDialog: Boolean) {
        if (checking) return
        checking = true
        updates = emptyList()
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                runCatching {
                    Apps.checkAll(this@MainActivity) { u ->
                        runOnUiThread { updates = updates + u }
                    }
                }
            }
            checking = false
            if (showDialog && updates.any { it.state == "update" }) askUpdate = true
        }
    }

    private fun runDiagnose() {
        if (diagRunning) return
        diagRunning = true
        lifecycleScope.launch {
            diag = withContext(Dispatchers.IO) { runCatching { GithubProbe.diagnose() }.getOrDefault(emptyList()) }
            diagRunning = false
        }
    }

    /** 下完自动导出一份到系统「下载/整合下载器」，用户才在文件管理器里找得到 */
    private fun autoExport(list: List<Gopeed.Task>) {
        list.filter { it.status == "done" && it.name.isNotEmpty() && it.id !in exportedIds }
            .forEach { t ->
                exportedIds += t.id
                lifecycleScope.launch(Dispatchers.IO) {
                    val f = File(Engine.downloadDir(this@MainActivity), t.name)
                    if (!f.exists()) {
                        runOnUiThread { status = "「${t.name}」已完成，但文件不在下载目录里" }
                        return@launch
                    }
                    runCatching { Exports.export(this@MainActivity, f) }
                        .onSuccess { runOnUiThread { status = "已保存：${Exports.publicHint()}/${t.name}" } }
                        .onFailure { e -> runOnUiThread { status = "导出到下载目录失败：${e.message}" } }
                }
            }
    }

    private fun normalizeLink(raw: String): Pair<String?, String> = Net.normalizeLink(raw)

    private fun addTask(url: String) {
        val (link, err) = normalizeLink(url)
        if (link == null) {
            status = err
            return
        }
        if (!Gopeed.ready()) {
            status = "内核还没就绪，稍等一下再试"
            return
        }
        val dir = Engine.downloadDir(this).absolutePath
        val body = JSONObject().apply {
            put("req", JSONObject().put("url", link))
            put("opts", JSONObject().put("path", dir).put("skipAutoCategorize", true))
        }.toString()
        Gopeed.invoke("POST", "/api/v1/tasks", "", body) { ok, payload ->
            runOnUiThread {
                status = if (!ok) "创建任务失败：$payload"
                else "已加入下载队列 · 完成后自动存到 ${Exports.publicHint()}"
            }
        }
    }

    private fun installUpdate(u: Apps.Update) {
        askUpdate = false
        lifecycleScope.launch {
            status = "正在下载 ${u.name} ${u.latest}…"
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    Apps.download(this@MainActivity, u) { done, total ->
                        val pct = if (total > 0) "${done * 100 / total}%" else humanSize(done)
                        runOnUiThread { status = "正在下载 ${u.name} · $pct" }
                    }
                }
            }
            r.onSuccess { f ->
                runCatching { Exports.export(this@MainActivity, f) }
                status = if (u.installable) {
                    "已下载 ${f.name}（${humanSize(f.length())}）"
                } else {
                    "已下载 ${u.platform.label} 版 ${f.name}（${humanSize(f.length())}）· 存到 ${Exports.publicHint()}"
                }
                // 只有 Android 产物才调安装器；Linux/Windows 的包在这台设备上只做下载
                if (u.installable) openInstaller(f)
                checkUpdates(showDialog = false)
            }.onFailure { status = "下载失败：${it.message}" }
        }
    }

    private fun installApk(task: Gopeed.Task) {
        val f = File(Engine.downloadDir(this), task.name)
        if (!f.exists()) {
            status = "找不到文件：${f.absolutePath}"
            return
        }
        openInstaller(f)
    }

    private fun openInstaller(f: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            status = "需要先允许「安装未知应用」"
            runCatching {
                startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            }
            return
        }
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
        val i = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { startActivity(i) }.onFailure { status = "打开安装器失败：${it.message}" }
    }

    private fun mergeEvent(list: List<Gopeed.Task>, payload: String): List<Gopeed.Task> {
        return try {
            val task = JSONObject(payload).optJSONObject("task") ?: return list
            val parsed = Gopeed.parseTasks("{\"data\":[$task]}").firstOrNull() ?: return list
            val idx = list.indexOfFirst { it.id == parsed.id }
            if (idx >= 0) list.toMutableList().also { it[idx] = parsed } else list + parsed
        } catch (t: Throwable) {
            list
        }
    }
}

@Composable
private fun Home(
    status: String,
    tasks: List<Gopeed.Task>,
    updates: List<Apps.Update>,
    checking: Boolean,
    askUpdate: Boolean,
    diag: List<GithubProbe.Diag>?,
    diagRunning: Boolean,
    onStartEngine: () -> Unit,
    onAdd: (String) -> Unit,
    onInstallApk: (Gopeed.Task) -> Unit,
    onInstallUpdate: (Apps.Update) -> Unit,
    onRecheck: () -> Unit,
    onDismissUpdate: () -> Unit,
    onDiagnose: () -> Unit,
    onDismissDiag: () -> Unit,
) {
    val ctx = LocalContext.current
    var url by remember { mutableStateOf("") }
    var saveAsName by remember { mutableStateOf<String?>(null) }
    val pending = updates.filter { it.state == "update" }

    val saveAs = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        val name = saveAsName
        saveAsName = null
        if (uri == null || name == null) return@rememberLauncherForActivityResult
        runCatching {
            val src = File(Engine.downloadDir(ctx), name)
            ctx.contentResolver.openOutputStream(uri)?.use { o ->
                src.inputStream().use { it.copyTo(o, 64 * 1024) }
            }
        }.onSuccess {
            Toast.makeText(ctx, "已另存", Toast.LENGTH_SHORT).show()
        }.onFailure {
            Toast.makeText(ctx, "另存失败：${it.message}", Toast.LENGTH_LONG).show()
        }
    }

    if (askUpdate && pending.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = onDismissUpdate,
            title = { Text("发现可更新的应用") },
            text = {
                Column {
                    pending.forEach { u ->
                        Text(
                            "${u.name}〔${u.platform.label}〕：${u.current.ifEmpty { "未安装" }} → ${u.latest}",
                            fontSize = 13.sp
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Text("Android 的包会直接装；Linux / Windows 的包只下载，保存到「下载/整合下载器」。", fontSize = 12.sp)
                }
            },
            confirmButton = {
                TextButton(onClick = { onInstallUpdate(pending.first()) }) {
                    Text(if (pending.first().installable) "下载并安装" else "下载")
                }
            },
            dismissButton = { TextButton(onClick = onDismissUpdate) { Text("稍后") } },
        )
    }

    if (diag != null) {
        AlertDialog(
            onDismissRequest = onDismissDiag,
            title = { Text("网络诊断") },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    Text("检查「查版本」用的四条通道，谁通谁不通一目了然：", fontSize = 12.sp)
                    Spacer(Modifier.height(8.dp))
                    diag.forEach { d ->
                        Text(
                            "${if (d.ok) "✅" else "❌"} ${d.name} — ${d.ms} ms",
                            fontSize = 12.5.sp, fontWeight = FontWeight.Medium
                        )
                        Text(d.note, fontSize = 11.5.sp)
                        Spacer(Modifier.height(6.dp))
                    }
                }
            },
            confirmButton = { TextButton(onClick = onDismissDiag) { Text("知道了") } },
        )
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
        contentPadding = PaddingValues(top = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Column {
                Text("整合下载器", fontSize = 22.sp, fontWeight = FontWeight.Bold)
                Text("内核 Gopeed（GPLv3）已内置 · 启动前查 GitHub 应用更新", fontSize = 12.sp)
            }
        }

        item {
            Card {
                Column(Modifier.padding(12.dp)) {
                    Text(status, fontSize = 13.sp)
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = onStartEngine) { Text("重新启动内核") }
                        OutlinedButton(onClick = onDiagnose, enabled = !diagRunning) {
                            Text(if (diagRunning) "诊断中…" else "网络诊断")
                        }
                    }
                }
            }
        }

        item {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("我的应用", fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        if (checking) "检查中…" else if (pending.isEmpty()) "已检查" else "${pending.size} 个可更新",
                        fontSize = 12.sp,
                    )
                    Spacer(Modifier.width(4.dp))
                    TextButton(onClick = onRecheck, enabled = !checking) { Text("重新检查", fontSize = 12.sp) }
                }
                updates.forEach { u ->
                    Card(Modifier.fillMaxWidth().padding(top = 6.dp)) {
                        Row(Modifier.padding(11.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(u.name, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        u.platform.label, fontSize = 10.sp,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                                Text(
                                    u.message, fontSize = 11.5.sp, maxLines = 3, overflow = TextOverflow.Ellipsis,
                                    color = if (u.state == "error") MaterialTheme.colorScheme.error
                                    else MaterialTheme.colorScheme.onSurface
                                )
                            }
                            if (u.state == "update") {
                                Button(onClick = { onInstallUpdate(u) }) {
                                    Text(if (u.installable) "更新" else "下载", fontSize = 13.sp)
                                }
                            }
                        }
                    }
                }
            }
        }

        item {
            Column {
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text("下载链接（http/https/ftp/磁力）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                Button(
                    onClick = { onAdd(url); url = "" },
                    enabled = url.isNotBlank(),
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("开始下载") }
                Spacer(Modifier.height(8.dp))
                Text("下载完成后自动存到：${Exports.publicHint()}", fontSize = 11.5.sp)
            }
        }

        item {
            HorizontalDivider()
            Text(
                "下载任务（${tasks.size}）", fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(top = 8.dp)
            )
        }

        items(tasks, key = { it.id }) { t ->
            TaskRow(
                t = t,
                onInstallApk = onInstallApk,
                onOpen = {
                    val f = File(Engine.downloadDir(ctx), t.name)
                    if (!f.exists()) {
                        Toast.makeText(ctx, "文件不在下载目录里", Toast.LENGTH_SHORT).show()
                    } else {
                        runCatching {
                            Exports.openUri(ctx, Exports.shareUri(ctx, f), Exports.mimeOf(t.name))
                        }.onFailure {
                            Toast.makeText(ctx, "没有应用能打开 ${t.name}", Toast.LENGTH_LONG).show()
                        }
                    }
                },
                onSaveAs = {
                    saveAsName = t.name
                    saveAs.launch(t.name)
                },
            )
        }
    }
}

@Composable
private fun TaskRow(
    t: Gopeed.Task,
    onInstallApk: (Gopeed.Task) -> Unit,
    onOpen: () -> Unit,
    onSaveAs: () -> Unit,
) {
    Card {
        Column(Modifier.padding(12.dp)) {
            Text(t.name, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(4.dp))
            val info = buildString {
                append(statusZh(t.status))
                if (t.total > 0) append(" · ${humanSize(t.downloaded)} / ${humanSize(t.total)}")
                else append(" · ${humanSize(t.downloaded)}")
                if (t.speed > 0) append(" · ${humanSize(t.speed)}/s")
            }
            Text(info, fontSize = 12.sp)
            if (t.status == "running" || t.status == "wait") {
                Spacer(Modifier.height(6.dp))
                if (t.total > 0) {
                    LinearProgressIndicator(progress = { t.percent / 100f }, modifier = Modifier.fillMaxWidth())
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
            t.error?.let {
                Spacer(Modifier.height(4.dp))
                Text(it, fontSize = 11.sp, color = MaterialTheme.colorScheme.error)
            }
            if (t.status == "done") {
                Spacer(Modifier.height(4.dp))
                Text("保存位置：${Exports.publicHint()}", fontSize = 11.5.sp)
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = onOpen, modifier = Modifier.weight(1f)) { Text("打开", fontSize = 13.sp) }
                    OutlinedButton(onClick = onSaveAs, modifier = Modifier.weight(1f)) {
                        Text("另存为", fontSize = 13.sp)
                    }
                    if (t.name.endsWith(".apk", ignoreCase = true)) {
                        OutlinedButton(onClick = { onInstallApk(t) }, modifier = Modifier.weight(1f)) {
                            Text("安装", fontSize = 13.sp)
                        }
                    }
                }
            }
        }
    }
}
