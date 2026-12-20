package com.kbx.downloader

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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

    private val pickAar = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        status = "正在导入…"
        Thread {
            runCatching { Engine.importAar(this, uri) }
                .onSuccess { runOnUiThread { status = "内核已导入（${humanSize(it)}）" } }
                .onFailure { runOnUiThread { status = "导入失败：${it.message}" } }
        }.start()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        status = Engine.statusText(this)

        // 任务列表轮询
        lifecycleScope.launch {
            while (true) {
                if (Gopeed.ready()) {
                    withContext(Dispatchers.IO) {
                        Gopeed.invoke("GET", "/api/v1/tasks") { ok, payload ->
                            if (ok) {
                                val parsed = Gopeed.parseTasks(payload)
                                runOnUiThread { tasks = parsed }
                            }
                        }
                    }
                }
                delay(800)
            }
        }

        // 启动先问一遍 GitHub：有没有应用新版本
        lifecycleScope.launch {
            checking = true
            updates = withContext(Dispatchers.IO) {
                runCatching { Apps.checkAll(this@MainActivity) }.getOrDefault(emptyList())
            }
            checking = false
            if (updates.any { it.state == "update" }) askUpdate = true
        }

        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Home(
                        status = status,
                        tasks = tasks,
                        updates = updates,
                        checking = checking,
                        askUpdate = askUpdate,
                        onPickKernel = { pickAar.launch(arrayOf("*/*")) },
                        onStartEngine = ::startEngine,
                        onAdd = ::addTask,
                        onInstallTask = ::installApk,
                        onInstallUpdate = ::installUpdate,
                        onRecheck = ::recheck,
                        onDismissUpdate = { askUpdate = false },
                    )
                }
            }
        }
    }

    private fun startEngine() {
        status = "正在启动内核…"
        Thread {
            runCatching { Engine.start(this) }
                .onSuccess { p ->
                    Gopeed.subscribe { payload ->
                        runOnUiThread { tasks = mergeEvent(tasks, payload) }
                    }
                    runOnUiThread { status = "内核已启动${if (p > 0) " · 端口 $p" else ""}" }
                }
                .onFailure { runOnUiThread { status = "启动失败：${it.message}" } }
        }.start()
    }

    private fun recheck() {
        if (checking) return
        lifecycleScope.launch {
            checking = true
            updates = withContext(Dispatchers.IO) {
                runCatching { Apps.checkAll(this@MainActivity) }.getOrDefault(emptyList())
            }
            checking = false
        }
    }

    private fun addTask(url: String) {
        if (!Gopeed.ready()) { status = "先导入并启动内核"; return }
        val dir = Engine.downloadDir(this).absolutePath
        val body = JSONObject().apply {
            put("req", JSONObject().put("url", url))
            put("opts", JSONObject().put("path", dir).put("skipAutoCategorize", true))
        }.toString()
        Gopeed.invoke("POST", "/api/v1/tasks", "", body) { ok, payload ->
            runOnUiThread { status = if (!ok) "创建任务失败：$payload" else "已加入下载队列" }
        }
    }

    /** 启动器自己的更新：下载完直接拉系统安装器 */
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
                status = "已下载 ${f.name}（${humanSize(f.length())}）"
                openInstaller(f)
                updates = withContext(Dispatchers.IO) {
                    runCatching { Apps.checkAll(this@MainActivity) }.getOrDefault(updates)
                }
            }.onFailure { status = "更新失败：${it.message}" }
        }
    }

    private fun installApk(task: Gopeed.Task) {
        val f = File(Engine.downloadDir(this), task.name)
        if (!f.exists()) { status = "找不到文件：${f.absolutePath}"; return }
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
    onPickKernel: () -> Unit,
    onStartEngine: () -> Unit,
    onAdd: (String) -> Unit,
    onInstallTask: (Gopeed.Task) -> Unit,
    onInstallUpdate: (Apps.Update) -> Unit,
    onRecheck: () -> Unit,
    onDismissUpdate: () -> Unit,
) {
    var url by remember { mutableStateOf("") }
    val pending = updates.filter { it.state == "update" }

    if (askUpdate && pending.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = onDismissUpdate,
            title = { Text("发现应用更新") },
            text = {
                Column {
                    pending.forEach { u ->
                        Text("${u.name}：${u.current.ifEmpty { "未安装" }} → ${u.latest}", fontSize = 13.sp)
                    }
                    Spacer(Modifier.height(8.dp))
                    Text("要不要现在下载并安装？", fontSize = 13.sp)
                }
            },
            confirmButton = {
                TextButton(onClick = { onInstallUpdate(pending.first()) }) { Text("下载并安装") }
            },
            dismissButton = { TextButton(onClick = onDismissUpdate) { Text("稍后") } },
        )
    }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Text("整合下载器", fontSize = 22.sp, fontWeight = FontWeight.Bold)
        Text("内核 Gopeed（GPLv3）· 启动前查 GitHub 应用更新", fontSize = 12.sp)
        Spacer(Modifier.height(10.dp))

        Card {
            Column(Modifier.padding(12.dp)) {
                Text(status, fontSize = 13.sp)
                Spacer(Modifier.height(8.dp))
                Row {
                    OutlinedButton(onClick = onPickKernel) { Text("导入内核 AAR") }
                    Spacer(Modifier.width(8.dp))
                    Button(onClick = onStartEngine) { Text("启动内核") }
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("我的应用", fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.width(8.dp))
            Text(
                if (checking) "检查中…" else if (pending.isEmpty()) "已检查" else "${pending.size} 个可更新",
                fontSize = 12.sp,
            )
            Spacer(Modifier.width(8.dp))
            TextButton(onClick = onRecheck) { Text("重新检查", fontSize = 12.sp) }
        }
        updates.forEach { u ->
            Card(Modifier.fillMaxWidth().padding(top = 6.dp)) {
                Row(Modifier.padding(11.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(u.name, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                        Text(u.message, fontSize = 11.5.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    if (u.state == "update") {
                        Button(onClick = { onInstallUpdate(u) }) { Text("更新", fontSize = 13.sp) }
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        OutlinedTextField(
            value = url,
            onValueChange = { url = it },
            label = { Text("下载链接（http/https/磁力）") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
        Button(
            onClick = { onAdd(url.trim()); url = "" },
            enabled = url.isNotBlank(),
            modifier = Modifier.fillMaxWidth(),
        ) { Text("开始下载") }

        Spacer(Modifier.height(12.dp))
        HorizontalDivider()
        Text("下载任务（${tasks.size}）", fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 8.dp))

        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(top = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(tasks, key = { it.id }) { t -> TaskRow(t, onInstallTask) }
        }
    }
}

@Composable
private fun TaskRow(t: Gopeed.Task, onInstall: (Gopeed.Task) -> Unit) {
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
            if (t.status == "done" && t.name.endsWith(".apk", ignoreCase = true)) {
                Spacer(Modifier.height(8.dp))
                Button(onClick = { onInstall(t) }) { Text("安装 APK") }
            }
        }
    }
}
