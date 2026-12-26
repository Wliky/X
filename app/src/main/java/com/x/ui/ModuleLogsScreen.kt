package com.x.ui

import android.content.ClipData
import android.content.ContentValues
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.x.core.ModuleLogEntry
import com.x.core.ModuleLogEnvironment
import com.x.core.ModuleLogGroup
import com.x.core.ModuleLogLevelFilter
import com.x.core.XLog
import com.x.core.XToast
import com.x.core.buildModuleLogZip
import com.x.core.filterModuleLogs
import com.x.core.formatModuleLogText
import com.x.core.formatModuleLogTime
import com.x.core.groupModuleLogs
import com.x.core.moduleLogEnvironmentText
import com.x.core.moduleLogLevelCounts
import com.x.core.moduleLogLevelLabel
import com.x.core.moduleLogTags
import com.x.core.moduleLogZipName
import com.x.core.normalizedPriority
import com.x.data.ModuleLogStore
import com.x.data.XDataStore
import com.x.host.HostVersion
import com.x.ui.components.XBackButton
import com.x.ui.components.XBottomBar
import com.x.ui.components.XDialogActions
import com.x.ui.components.XDialogForm
import com.x.ui.components.XDialogHint
import com.x.ui.components.XDialogSingleAction
import com.x.ui.components.XDropdownRow
import com.x.ui.components.XPage
import com.x.ui.components.XSearchInput
import com.x.ui.components.XSwitchRow
import com.x.ui.components.XTabs
import com.x.ui.components.XTextRow
import com.x.ui.components.XTopBar
import com.x.ui.components.group
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.window.WindowDialog

private const val LOG_SAVE_REQUEST = 0x584C4F46
private const val LOG_REFRESH_INTERVAL_MS = 1_500L

private enum class ModuleLogExport { SAVE, SHARE }

/** 模块日志页：跨进程日志筛选、复制、清空与导出。 */
@Composable
internal fun ModuleLogsDestination(
        appVersion: String,
        deviceModel: String?,
        hostVersion: HostVersion?,
        hostId: String,
        logLevel: XLog.Level,
        onLogLevelChange: (XLog.Level) -> Unit,
        onBack: () -> Unit
) {
    val context = LocalContext.current
    val activity = remember(context) { context.reportActivity() }
    val scope = rememberCoroutineScope()
    val scrollBehavior = MiuixScrollBehavior()
    val keyboard = LocalSoftwareKeyboardController.current

    var entries by remember { mutableStateOf<List<ModuleLogEntry>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    var level by remember { mutableStateOf(ModuleLogLevelFilter.ALL) }
    var tagFilter by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }
    var searching by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var contentSamples by remember { mutableStateOf(XLog.contentSamplesEnabled) }
    var showClear by remember { mutableStateOf(false) }
    var riskAction by remember { mutableStateOf<ModuleLogExport?>(null) }

    suspend fun reload() {
        val next = withContext(Dispatchers.IO) {
            runCatching { XDataStore.moduleLogs() }.getOrDefault(emptyList())
        }
        entries = next
        loaded = true
    }

    LaunchedEffect(Unit) {
        while (isActive) {
            reload()
            delay(LOG_REFRESH_INTERVAL_MS)
        }
    }

    val tags = remember(entries) { moduleLogTags(entries) }
    val activeTag = tagFilter?.takeIf { tags.contains(it) }
    val filtered = remember(entries, level, activeTag, query) {
        filterModuleLogs(entries, level, activeTag, query)
    }
    val groups = remember(filtered) { groupModuleLogs(filtered) }
    val counts = remember(entries) { moduleLogLevelCounts(entries) }

    fun environmentText(list: List<ModuleLogEntry>, exportedAt: Long): String {
        val filterText = buildList {
            add(level.label)
            activeTag?.let { add("标签 $it") }
            query.trim().takeIf { it.isNotEmpty() }?.let { add("关键词 $it") }
        }.joinToString(" / ")
        return moduleLogEnvironmentText(ModuleLogEnvironment(
                moduleVersion = appVersion,
                hostLabel = hostVersion?.displayName() ?: hostId,
                hostPackage = context.packageName,
                android = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
                device = deviceModel?.takeIf { it.isNotBlank() }
                        ?: "${Build.MANUFACTURER} ${Build.MODEL}",
                exportedAt = exportedAt,
                logCount = list.size,
                filter = filterText,
                processes = list.map { it.process }.distinct().sorted(),
                sampleEnabled = XLog.contentSamplesEnabled,
                containsSamples = list.any { it.sampled }
        ))
    }

    fun startSave(list: List<ModuleLogEntry>) {
        val act = activity ?: run {
            XToast.show(context, "保存页面不可用")
            return
        }
        val now = System.currentTimeMillis()
        val name = moduleLogZipName(now)
        val environment = environmentText(list, now)
        if (!HostResultBridge.prepare(act, LOG_SAVE_REQUEST) { picked ->
                    val uri = picked?.data ?: return@prepare
                    scope.launch {
                        val result = withContext(Dispatchers.IO) {
                            runCatching {
                                val bytes = buildModuleLogZip(list, environment)
                                requireNotNull(context.contentResolver.openOutputStream(uri)) {
                                    "无法写入所选位置"
                                }.use { it.write(bytes) }
                            }
                        }
                        result.onSuccess { XToast.show(context, "日志已保存") }
                                .onFailure { XToast.show(context, "日志保存失败，请重试") }
                    }
                }) {
            XToast.show(context, "宿主尚未准备好，请稍后再试")
            return
        }
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/zip"
            putExtra(Intent.EXTRA_TITLE, name)
            addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
        try {
            @Suppress("DEPRECATION")
            act.startActivityForResult(intent, LOG_SAVE_REQUEST)
        } catch (_: Throwable) {
            HostResultBridge.cancel(LOG_SAVE_REQUEST)
            XToast.show(context, "无法打开保存位置")
        }
    }

    fun startShare(list: List<ModuleLogEntry>) {
        val act = activity ?: run {
            XToast.show(context, "分享页面不可用")
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            XToast.show(context, "当前系统不支持直接分享压缩包，请先保存")
            return
        }
        val now = System.currentTimeMillis()
        val name = moduleLogZipName(now)
        val environment = environmentText(list, now)
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = buildModuleLogZip(list, environment)
                    val resolver = context.contentResolver
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                        put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
                        put(MediaStore.MediaColumns.RELATIVE_PATH,
                                Environment.DIRECTORY_DOWNLOADS + "/XLogs")
                        put(MediaStore.MediaColumns.IS_PENDING, 1)
                    }
                    val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                            ?: error("无法创建分享文件")
                    try {
                        requireNotNull(resolver.openOutputStream(uri)) { "无法写入分享文件" }
                                .use { it.write(bytes) }
                        resolver.update(uri, ContentValues().apply {
                            put(MediaStore.MediaColumns.IS_PENDING, 0)
                        }, null, null)
                    } catch (t: Throwable) {
                        runCatching { resolver.delete(uri, null, null) }
                        throw t
                    }
                    uri
                }
            }
            outcome.onSuccess { uri ->
                val share = Intent(Intent.ACTION_SEND).apply {
                    type = "application/zip"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    clipData = ClipData.newRawUri("模块日志", uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                val opened = runCatching {
                    act.startActivity(Intent.createChooser(share, "分享模块日志"))
                }.isSuccess
                if (!opened) XToast.show(context, "没有可用于分享的应用")
            }.onFailure { error ->
                XToast.show(context, error.message?.takeIf { it.isNotBlank() } ?: "生成分享文件失败")
            }
        }
    }

    fun performExport(action: ModuleLogExport) {
        val list = filterModuleLogs(entries, level, activeTag, query)
        if (list.isEmpty()) {
            XToast.show(context, "没有可导出的日志")
            return
        }
        when (action) {
            ModuleLogExport.SAVE -> startSave(list)
            ModuleLogExport.SHARE -> startShare(list)
        }
    }

    fun requestExport(action: ModuleLogExport) {
        if (filtered.isEmpty()) {
            XToast.show(context, "没有可导出的日志")
            return
        }
        if (XLog.contentSamplesEnabled || filtered.any { it.sampled }) {
            riskAction = action
        } else {
            performExport(action)
        }
    }

    DisposableEffect(Unit) { onDispose { HostResultBridge.cancel(LOG_SAVE_REQUEST) } }

    Scaffold(
            modifier = Modifier.fillMaxSize(),
            topBar = {
                XTopBar(
                        title = "模块日志",
                        scrollBehavior = scrollBehavior,
                        navigationIcon = { XBackButton(onClick = onBack) },
                        actions = {
                            IconButton(
                                    onClick = { showSettings = true },
                                    minWidth = 48.dp,
                                    minHeight = 48.dp
                            ) {
                                Icon(
                                        imageVector = XIcons.Settings,
                                        contentDescription = "日志设置",
                                        tint = MiuixTheme.colorScheme.onSurface,
                                        modifier = Modifier.size(24.dp)
                                )
                            }
                            IconButton(
                                    onClick = { requestExport(ModuleLogExport.SAVE) },
                                    minWidth = 48.dp,
                                    minHeight = 48.dp
                            ) {
                                Icon(
                                        imageVector = XIcons.Save,
                                        contentDescription = "保存日志",
                                        tint = MiuixTheme.colorScheme.onSurface,
                                        modifier = Modifier.size(24.dp)
                                )
                            }
                            IconButton(
                                    onClick = { requestExport(ModuleLogExport.SHARE) },
                                    minWidth = 48.dp,
                                    minHeight = 48.dp
                            ) {
                                Icon(
                                        imageVector = XIcons.Share,
                                        contentDescription = "分享日志",
                                        tint = MiuixTheme.colorScheme.onSurface,
                                        modifier = Modifier.size(24.dp)
                                )
                            }
                        }
                )
            }
    ) { pagePadding ->
        XPage(
                scrollBehavior,
                topInset = pagePadding.calculateTopPadding(),
                contentBottomPadding = pagePadding.calculateBottomPadding(),
                bottomBar = {
                    XBottomBar(
                            primaryText = if (filtered.isEmpty()) "复制当前日志"
                            else "复制 ${filtered.size} 条日志",
                            enabled = filtered.isNotEmpty(),
                            secondaryText = "清空日志",
                            secondaryEnabled = entries.isNotEmpty(),
                            onSecondary = { showClear = true },
                            onPrimary = {
                                copyText(context, "X 模块日志", formatModuleLogText(filtered),
                                        "已复制 ${filtered.size} 条日志")
                            }
                    )
                }
        ) {
            item(key = "logs_search") {
                XSearchInput(
                        query = query,
                        onQueryChange = { query = it },
                        label = "搜索日志",
                        expanded = searching,
                        onExpandedChange = { open ->
                            searching = open
                            if (!open) query = ""
                        },
                        onSearch = { keyboard?.hide() },
                        collapseOnFocusLost = false,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)
                )
            }
            item(key = "logs_level") {
                val levels = ModuleLogLevelFilter.entries
                XTabs(
                        tabs = levels.map { it.label },
                        selected = levels.indexOf(level).coerceAtLeast(0),
                        onSelected = { index -> level = levels[index] }
                )
            }
            if (entries.isNotEmpty()) {
                item(key = "logs_summary") {
                    Text(
                            text = "共 ${entries.size} 条 · 错误 ${counts[ModuleLogLevelFilter.ERROR] ?: 0}" +
                                    " · 警告 ${counts[ModuleLogLevelFilter.WARN] ?: 0}",
                            style = MiuixTheme.textStyles.footnote2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            modifier = Modifier.padding(horizontal = 16.dp)
                    )
                }
            }
            group(key = "logs_filter") {
                XDropdownRow(
                        title = "标签",
                        summary = "显示 ${filtered.size} / ${entries.size} 条",
                        icon = XIcons.Tag,
                        items = listOf("全部标签") + tags,
                        selectedIndex = if (activeTag == null) 0
                        else tags.indexOf(activeTag).coerceAtLeast(0) + 1,
                        onSelectedIndexChange = { index ->
                            tagFilter = if (index <= 0) null else tags.getOrNull(index - 1)
                        }
                )
            }
            when {
                !loaded && entries.isEmpty() -> group(key = "logs_loading") {
                    XTextRow("正在读取日志", "稍候自动刷新", icon = XIcons.Diagnostics)
                }

                entries.isEmpty() -> group(key = "logs_empty") {
                    XTextRow("暂无模块日志", "模块运行时会自动记录在这里", icon = XIcons.Diagnostics)
                }

                filtered.isEmpty() -> group(key = "logs_no_match") {
                    XTextRow("没有匹配的日志", "调整级别、标签或关键词", icon = XIcons.Search)
                }

                else -> items(groups, key = { "log_${it.entry.id}" }) { group ->
                    ModuleLogCard(group) {
                        val message = if (group.count > 1) "已复制 ${group.count} 条日志"
                        else "已复制该条日志"
                        copyText(context, "X 模块日志", formatModuleLogText(group.entries), message)
                    }
                }
            }
        }
    }

    WindowDialog(
            show = showSettings,
            title = "日志设置",
            onDismissRequest = { showSettings = false }
    ) {
        XDialogForm(actions = {
            XDialogSingleAction("完成") { showSettings = false }
        }) {
            val levels = XLog.Level.entries
            XDropdownRow(
                    title = "记录等级",
                    summary = "记录所选及以上级别",
                    icon = XIcons.ListView,
                    items = levels.map { it.label },
                    selectedIndex = levels.indexOf(logLevel).coerceAtLeast(0),
                    onSelectedIndexChange = { index ->
                        onLogLevelChange(levels[index])
                        XToast.show(context, "仅影响之后的日志，已有日志保留")
                    }
            )
            XSwitchRow(
                    title = "敏感内容采样",
                    summary = "含正文与姓名，慎分享日志",
                    icon = XIcons.Lock,
                    checked = contentSamples,
                    onCheckedChange = {
                        contentSamples = it
                        XLog.setContentSamples(it)
                    }
            )
        }
    }

    WindowDialog(
            show = showClear,
            title = "清空日志",
            onDismissRequest = { showClear = false }
    ) {
        XDialogForm(actions = {
            XDialogActions(
                    primaryText = "清空",
                    onPrimary = {
                        showClear = false
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                runCatching { ModuleLogStore.clearLogs() }
                            }
                            result.onSuccess { removed ->
                                XToast.show(context, if (removed > 0) "已清空 $removed 条日志" else "日志已清空")
                                reload()
                            }.onFailure { XToast.show(context, "清空日志失败，请重试") }
                        }
                    },
                    onClose = { showClear = false }
            )
        }) {
            XDialogHint("清除全部进程保存的模块日志，且不可恢复。")
        }
    }

    WindowDialog(
            show = riskAction != null,
            title = "导出日志",
            onDismissRequest = { riskAction = null }
    ) {
        XDialogForm(actions = {
            XDialogActions(
                    primaryText = if (riskAction == ModuleLogExport.SHARE) "继续分享" else "继续保存",
                    onPrimary = {
                        val action = riskAction
                        riskAction = null
                        if (action != null) performExport(action)
                    },
                    onClose = { riskAction = null }
            )
        }) {
            XDialogHint("当前包含敏感采样日志或已开启敏感内容采样，导出文件可能包含聊天正文或姓名，请确认后再继续。")
        }
    }
}

@Composable
private fun ModuleLogCard(group: ModuleLogGroup, onCopy: () -> Unit) {
    val entry = group.entry
    val levelColor = when (normalizedPriority(entry.priority)) {
        android.util.Log.ERROR -> MiuixTheme.colorScheme.error
        android.util.Log.WARN -> MiuixTheme.colorScheme.primary
        else -> MiuixTheme.colorScheme.onSurfaceVariantSummary
    }
    Card(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            onClick = onCopy,
            showIndication = false,
            insideMargin = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                        moduleLogLevelLabel(entry.priority),
                        style = MiuixTheme.textStyles.footnote2,
                        fontWeight = FontWeight.Medium,
                        color = levelColor,
                        maxLines = 1
                )
                if (entry.sampled) {
                    Text(
                            "敏感采样",
                            style = MiuixTheme.textStyles.footnote2,
                            fontWeight = FontWeight.Medium,
                            color = MiuixTheme.colorScheme.error,
                            maxLines = 1
                    )
                }
                Spacer(Modifier.weight(1f))
                if (group.count > 1) {
                    Text(
                            "×${group.count}",
                            style = MiuixTheme.textStyles.footnote2,
                            fontWeight = FontWeight.Medium,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            maxLines = 1
                    )
                }
                Text(
                        formatModuleLogTime(entry.time),
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 1
                )
            }
            Text(
                    text = if (entry.process.isBlank()) entry.tag else "${entry.tag} · ${entry.process}",
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
            )
            Text(
                    text = entry.message,
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurface
            )
        }
    }
}
