package me.rerere.rikkahub.ui.pages.setting

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.widget.Toast
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.ai.tools.selector.ToolRouterExport
import me.rerere.rikkahub.data.ai.tools.selector.ToolRouterLogger
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.plus
import org.koin.compose.koinInject
import java.io.File

/**
 * R38.2 3.6.5：工具路由事件观测与按版本导出。
 */
@Composable
fun SettingToolRouterPage() {
    val context = LocalContext.current
    val logger: ToolRouterLogger = koinInject()
    val settingsStore: SettingsStore = koinInject()
    val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
    val recordUserText = settings.toolRouterRecordUserText
    val scope = rememberCoroutineScope()
    var versions by remember { mutableStateOf<List<ToolRouterExport.EventVersionInfo>>(emptyList()) }
    var filter by remember { mutableStateOf<String?>(null) }
    var selectedExport by remember { mutableStateOf<Set<String>>(emptySet()) }
    var includeLegacy by remember { mutableStateOf(true) }
    var statsText by remember { mutableStateOf("正在读取…") }
    var busy by remember { mutableStateOf(false) }
    var lastResult by remember { mutableStateOf<String?>(null) }
    var initialized by remember { mutableStateOf(false) }

    suspend fun reload() {
        val scanned = withContext(Dispatchers.IO) { logger.listEventVersions() }
        versions = scanned
        if (!initialized) {
            selectedExport = scanned.filterNot { it.isLegacy }.map { it.appVersion }.toSet()
            includeLegacy = scanned.any { it.isLegacy }
            initialized = true
        }
    }

    LaunchedEffect(Unit) { reload() }
    LaunchedEffect(filter, versions) {
        statsText = withContext(Dispatchers.IO) { logger.readStats(filter).format() }
    }

    fun setRecordUserText(enabled: Boolean) {
        scope.launch { settingsStore.update { it.copy(toolRouterRecordUserText = enabled) } }
    }

    fun exportZip() {
        val chosen = selectedExport.filter { version -> versions.any { it.appVersion == version } }.toSet()
        val anyLegacy = versions.any { it.isLegacy }
        if (chosen.isEmpty() && !(includeLegacy && anyLegacy)) {
            Toast.makeText(context, "至少选择一个版本或 legacy", Toast.LENGTH_SHORT).show()
            return
        }
        busy = true
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    val dir = File(context.cacheDir, "tool_router_export/${System.currentTimeMillis()}").apply { mkdirs() }
                    val result = logger.exportEvents(
                        outputDir = dir,
                        selectedVersions = chosen,
                        includeLegacy = includeLegacy,
                    )
                    saveZipToDownloads(context, result.zipFile)
                }
            }.onSuccess { path ->
                lastResult = "已导出：$path"
                Toast.makeText(context, "已导出到 $path", Toast.LENGTH_LONG).show()
            }.onFailure { error ->
                lastResult = "导出失败：${error.message ?: error::class.simpleName}"
                Toast.makeText(context, lastResult, Toast.LENGTH_LONG).show()
            }
            busy = false
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("工具路由观测") },
                navigationIcon = { BackButton() },
                colors = CustomColors.topBarColors,
            )
        },
        containerColor = CustomColors.topBarColors.containerColor,
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = padding + PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text("版本过滤", style = MaterialTheme.typography.titleMedium)
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            FilterChip(
                                selected = filter == null,
                                onClick = { filter = null },
                                label = { Text("全部版本") },
                            )
                            versions.forEach { info ->
                                FilterChip(
                                    selected = filter == info.appVersion,
                                    onClick = { filter = info.appVersion },
                                    label = { Text("${info.label}（${info.lines}）") },
                                )
                            }
                        }
                        HorizontalDivider()
                        Text(
                            text = statsText,
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }

            item {
                CardGroup {
                    item(
                        onClick = { setRecordUserText(!recordUserText) },
                        headlineContent = { Text("记录聊天内容") },
                        supportingContent = {
                            Text("开启后，事件里会保存你每条消息的前 500 字，方便排查为什么选错工具。关闭时不保存，导出时也会去掉以前保存的内容。")
                        },
                        trailingContent = {
                            Switch(checked = recordUserText, onCheckedChange = ::setRecordUserText)
                        },
                    )
                }
            }

            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("导出事件", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "按版本切片导出 events.jsonl / events.jsonl.1，同时生成 events-export-manifest.json 并打包为 ZIP。",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Text(
                            text = if (recordUserText) {
                                "导出文件包含聊天内容：已保存的消息原文会一起导出，分享前请先确认。"
                            } else {
                                "导出文件不含消息原文，但仍包含会话和消息 ID、命中的关键词、工具名、技能名、" +
                                    "MCP 服务名、附件类型，以及模型用 request_tools 请求工具时填的参数。"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (recordUserText) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                        if (versions.isEmpty()) {
                            Text("暂无事件记录", style = MaterialTheme.typography.bodyMedium)
                        } else {
                            versions.filterNot { it.isLegacy }.forEach { info ->
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Checkbox(
                                        checked = info.appVersion in selectedExport,
                                        onCheckedChange = { checked ->
                                            selectedExport = if (checked) {
                                                selectedExport + info.appVersion
                                            } else {
                                                selectedExport - info.appVersion
                                            }
                                        },
                                    )
                                    Text("${info.label} · ${info.lines} 条")
                                }
                            }
                            if (versions.any { it.isLegacy }) {
                                val legacyLines = versions.first { it.isLegacy }.lines
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Checkbox(
                                        checked = includeLegacy,
                                        onCheckedChange = { includeLegacy = it },
                                    )
                                    Text("legacy（无 app_version）· $legacyLines 条")
                                }
                            }
                        }
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Button(onClick = { exportZip() }, enabled = !busy) {
                                Text(if (busy) "正在导出…" else "导出 ZIP 到下载目录")
                            }
                            OutlinedButton(
                                onClick = { scope.launch { reload() } },
                                enabled = !busy,
                            ) {
                                Text("刷新")
                            }
                        }
                        lastResult?.let { result ->
                            Text(result, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }
}

private suspend fun saveZipToDownloads(context: Context, zip: File): String = withContext(Dispatchers.IO) {
    val displayName = zip.name
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/RikkaHubToolRouter")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: error("无法在下载目录创建文件")
        try {
            resolver.openOutputStream(uri)?.use { out ->
                zip.inputStream().buffered().use { it.copyTo(out) }
            } ?: error("无法打开下载文件")
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
        } catch (t: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }
        "下载/RikkaHubToolRouter/$displayName"
    } else {
        val dir = File(
            context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir,
            "RikkaHubToolRouter",
        ).apply { mkdirs() }
        val dst = File(dir, displayName)
        zip.copyTo(dst, overwrite = true)
        dst.absolutePath
    }
}