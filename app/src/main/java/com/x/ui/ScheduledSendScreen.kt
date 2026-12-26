package com.x.ui

import android.app.Activity
import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.x.ai.AiCancellation
import com.x.ai.AiConversation
import com.x.ai.AiRuntime
import com.x.core.XLog
import com.x.core.XToast
import com.x.feature.wechat.ScheduledSendFeature
import com.x.feature.wechat.ScheduledSendFiles
import com.x.feature.wechat.ScheduledSendLogic
import com.x.feature.wechat.ScheduledSendRuntime
import com.x.ui.components.XArrowRow
import com.x.ui.components.XChip
import com.x.ui.components.XDateTimePicker
import com.x.ui.components.XDialogActions
import com.x.ui.components.XDialogForm
import com.x.ui.components.XDialogSummary
import com.x.ui.components.XDropdownRow
import com.x.ui.components.XHelpContent
import com.x.ui.components.XPage
import com.x.ui.components.XSwitchRow
import com.x.ui.components.XTextFieldRow
import com.x.ui.components.XTimePicker
import com.x.ui.components.XTextRow
import com.x.ui.components.group
import java.time.Instant
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.window.WindowDialog

private const val PICK_REQUEST = 0x58455301
private const val TAG = "X/ScheduledSend"

private enum class EditorStep { FORM, CONVERSATION, DATE, TIME, TEXT }

private enum class ContentKind(val label: String) {
    TEXT("文字"),
    MEDIA("媒体"),
    FILE("文件")
}

private data class PickedMedia(
        val name: String,
        val path: String
)

private fun mediaPickerIntent(): Intent? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Intent(MediaStore.ACTION_PICK_IMAGES).apply {
                type = "*/*"
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else null

private fun documentPickerIntent(mimeTypes: Array<String>? = null): Intent =
        Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            if (mimeTypes != null) putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

/** 定时发送任务列表与编辑入口。 */
@Composable
internal fun ScheduledSendDetailScreen(
        feature: FeatureUi,
        scrollBehavior: ScrollBehavior,
        topInset: Dp,
        contentBottomPadding: Dp,
        onToggleFeature: (String, Boolean) -> Unit
) {
    val context = LocalContext.current
    val runtime = ScheduledSendFeature.current()
    val snapshotState = runtime?.snapshot?.collectAsState()
    val snapshot = snapshotState?.value ?: ScheduledSendRuntime.Snapshot(enabled = feature.enabled)
    var editing by remember { mutableStateOf<ScheduledSendLogic.Task?>(null) }
    val active = feature.enabled && feature.switchEnabled && runtime != null
    fun newTask(targets: List<ScheduledSendLogic.Target> = emptyList()) = ScheduledSendLogic.Task(
            id = ScheduledSendLogic.newId(),
            targets = targets,
            plan = ScheduledSendLogic.Plan(onceAt = defaultOnceAt())
    )

    XPage(scrollBehavior, topInset = topInset, contentBottomPadding = contentBottomPadding) {
        unavailableNotice(feature, "缺少定时发送所需接口。")
        group(title = "开关") {
            XSwitchRow(
                    title = feature.title,
                    summary = feature.summary,
                    icon = feature.listIcon(),
                    checked = feature.enabled,
                    enabled = feature.switchEnabled,
                    onCheckedChange = { onToggleFeature(feature.id, it) }
            )
        }
        if (runtime == null) {
            group(title = "状态") {
                XTextRow("定时发送尚未就绪", snapshot.status.ifBlank { "等待宿主运行时就绪" }, icon = XIcons.Warning)
            }
        } else {
            group {
                XArrowRow(
                        title = "新建任务",
                        summary = "选择会话后设置文字、媒体或文件",
                        icon = XIcons.AddCircle,
                        enabled = active,
                        onClick = { editing = newTask() }
                )
            }
            val tasks = snapshot.tasks
            if (tasks.isEmpty()) {
                group(title = "任务") {
                    XTextRow("暂无定时任务", "新建任务后按设定时间自动发送", icon = XIcons.Tasks)
                }
            }
            val multi = tasks.filter { it.multi }
            if (multi.isNotEmpty()) {
                group(title = "多会话", key = "scheduled_multi") {
                    multi.forEach { task ->
                        ScheduledTaskRows(task, runtime, editable = active) { editing = task }
                    }
                    XArrowRow(
                            title = "添加任务",
                            summary = "新建可多选的定时任务",
                            icon = XIcons.AddCircle,
                            enabled = active,
                            onClick = { editing = newTask() }
                    )
                }
            }
            tasks.filterNot { it.multi }.groupBy { it.targets.firstOrNull()?.talker.orEmpty() }.forEach { (talker, items) ->
                val name = items.firstNotNullOfOrNull { task ->
                    task.targets.firstOrNull()?.name?.takeIf { it.isNotBlank() }
                } ?: talker
                group(title = name, key = "scheduled_talker_$talker") {
                    items.forEach { task ->
                        ScheduledTaskRows(task, runtime, editable = active) { editing = task }
                    }
                    XArrowRow(
                            title = "添加任务",
                            summary = "为当前会话新建定时任务",
                            icon = XIcons.AddCircle,
                            enabled = active,
                            onClick = {
                                editing = newTask(listOf(ScheduledSendLogic.Target(talker, name)))
                            }
                    )
                }
            }
            if (snapshot.status.isNotBlank()) {
                group(title = "状态") {
                    XTextRow(snapshot.status, icon = XIcons.Info)
                }
            }
            group {
                XHelpContent(
                        "按设定时间自动发送文字、媒体或文件到指定好友或群聊，支持单次、每天、每周并精确到秒，任务可选择多个会话并逐个发送。到点后由定时闹钟唤醒微信发送，错过计划时间或发送失败后，在 5 分钟内自动补发并重试 1 次，每个计划时间最多实际发送 2 次，之后无论成功失败都不再自动重试。手动立即发送或重试不受窗口限制，只补发未成功的会话。"
                )
            }
        }
        featureFooter(feature)
    }

    val current = editing
    if (current != null && runtime != null) {
        ScheduledSendEditorDialog(
                initial = current,
                isNew = snapshot.tasks.none { it.id == current.id },
                runtime = runtime,
                onDismiss = { editing = null }
        )
    }
}

/** 定时发送编辑弹窗的标题、摘要与返回动作。 */
internal class ScheduledSendEditorChrome(hasTarget: Boolean, isNew: Boolean) {
    var title by mutableStateOf(if (hasTarget) (if (isNew) "新建定时任务" else "编辑定时任务") else "选择会话")
    var summary by mutableStateOf<String?>(null)
    var back: () -> Unit = {}
}

/** 新建与编辑定时任务的弹窗，会话、时间选择在当前弹窗内分步完成。 */
@Composable
internal fun ScheduledSendEditorDialog(
        initial: ScheduledSendLogic.Task,
        isNew: Boolean,
        runtime: ScheduledSendRuntime,
        onDismiss: () -> Unit
) {
    var show by remember(initial) { mutableStateOf(true) }
    val chrome = remember(initial) { ScheduledSendEditorChrome(initial.targets.isNotEmpty(), isNew) }
    WindowDialog(
            show = show,
            title = chrome.title,
            summary = chrome.summary,
            onDismissRequest = { chrome.back() },
            onDismissFinished = onDismiss
    ) {
        ScheduledSendEditorContent(initial, isNew, runtime, chrome, onDismiss = { show = false })
    }
}

/** 定时任务编辑器正文，供设置页弹窗与模块助手内嵌共用。 */
@Composable
internal fun ScheduledSendEditorContent(
        initial: ScheduledSendLogic.Task,
        isNew: Boolean,
        runtime: ScheduledSendRuntime,
        chrome: ScheduledSendEditorChrome,
        onDismiss: () -> Unit
) {
    val context = LocalContext.current
    var draft by remember(initial) { mutableStateOf(initial) }
    var step by remember(initial) {
        mutableStateOf(if (initial.targets.isEmpty()) EditorStep.CONVERSATION else EditorStep.FORM)
    }
    var contentKind by remember(initial) { mutableStateOf(ContentKind.TEXT) }
    var active by remember(initial) { mutableStateOf(true) }
    var message by remember(initial) { mutableStateOf("") }
    var textInput by remember(initial) { mutableStateOf("") }
    var dateValue by remember(initial) {
        mutableStateOf(LocalDateTime.ofInstant(
                Instant.ofEpochMilli(initial.plan.onceAt.takeIf { it > 0L } ?: defaultOnceAt()),
                ZoneId.systemDefault()
        ))
    }
    var timeValue by remember(initial) { mutableStateOf(LocalTime.now().withNano(0)) }
    var conversations by remember(initial) { mutableStateOf(emptyList<AiConversation>()) }
    var loadingConversations by remember(initial) { mutableStateOf(false) }
    var conversationError by remember(initial) { mutableStateOf("") }
    var conversationCall by remember(initial) { mutableStateOf<AiCancellation?>(null) }
    val operation = remember(initial) { AiUiOperation() }

    DisposableEffect(initial) {
        onDispose {
            operation.cancel()
            conversationCall?.cancel()
            HostResultBridge.cancel(PICK_REQUEST)
        }
    }

    fun dismiss() { active = false; onDismiss() }

    fun loadConversations() {
        conversationCall?.cancel()
        conversationError = ""
        val service = AiRuntime.current
        if (service == null) {
            loadingConversations = false
            conversationError = "通讯录服务暂不可用"
            return
        }
        loadingConversations = true
        conversationCall = service.conversations(callback = { result ->
            loadingConversations = false
            result.onSuccess { conversations = it }
                    .onFailure { conversationError = it.message ?: "通讯录读取失败" }
        })
    }

    LaunchedEffect(initial) {
        if (initial.targets.isEmpty()) loadConversations()
    }

    fun pick(kind: ScheduledSendLogic.SegmentKind) {
        val activity = context.findActivity()
        if (activity == null) {
            XLog.w(TAG, "无法选择${kind.label}：当前页面不可用")
            message = "当前页面不可用，无法选择文件"
            return
        }
        val media = kind == ScheduledSendLogic.SegmentKind.MEDIA
        val photo = if (media) mediaPickerIntent() else null
        val document = if (media) documentPickerIntent(arrayOf("image/*", "video/*")) else documentPickerIntent()
        fun failOpen(error: Throwable) {
            XLog.w(TAG, "无法打开${kind.label}选择器：${XLog.errorType(error)}")
            HostResultBridge.cancel(PICK_REQUEST)
            message = "无法打开文件选择器"
        }
        if (!HostResultBridge.prepare(activity, PICK_REQUEST) { picked ->
            val uri = picked?.data ?: return@prepare
            if (!active) return@prepare
            val resolver = context.contentResolver
            val taskId = draft.id
            val pickedName = displayName(resolver, uri)
                    ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file"
            val mime = runCatching { resolver.getType(uri) }.getOrNull()
            if (kind == ScheduledSendLogic.SegmentKind.FILE && ScheduledSendLogic.isMediaFile(pickedName, mime)) {
                XLog.w(TAG, "文件选择被拒收：所选为图片或视频 mime=${mime ?: "未知"}")
                message = "图片和视频请用媒体添加"
                return@prepare
            }
            operation.run("正在复制${kind.label}", block = {
                val app = context.applicationContext
                val input = resolver.openInputStream(uri) ?: error("无法读取所选文件")
                val path = ScheduledSendFiles.store(app, taskId, pickedName, input)
                        ?: error("附件保存失败")
                PickedMedia(pickedName, path)
            }) { result ->
                if (!active) return@run
                result.onSuccess { picked ->
                    val segment = ScheduledSendLogic.Segment(
                            kind = kind, path = picked.path, name = picked.name
                    )
                    draft = draft.copy(segments = draft.segments + segment)
                    message = ""
                    val ext = picked.name.substringAfterLast('.', "").lowercase().take(16)
                    XLog.i(TAG, "已添加${kind.label}：ext=$ext")
                }.onFailure {
                    XLog.w(TAG, "添加${kind.label}失败：${XLog.errorType(it)}")
                    message = it.message ?: "附件添加失败"
                }
            }
        }) {
            XLog.w(TAG, "无法选择${kind.label}：结果通道未就绪")
            message = "文件选择通道未就绪"
            return
        }
        try {
            @Suppress("DEPRECATION")
            activity.startActivityForResult(photo ?: document, PICK_REQUEST)
        } catch (t: Throwable) {
            if (photo != null) {
                XLog.w(TAG, "相册选择器不可用，改用文档选择器：${XLog.errorType(t)}")
                try {
                    @Suppress("DEPRECATION")
                    activity.startActivityForResult(document, PICK_REQUEST)
                    return
                } catch (fallback: Throwable) {
                    failOpen(fallback)
                    return
                }
            }
            failOpen(t)
        }
    }

    fun save() {
        val normalized = draft.copy(plan = ScheduledSendLogic.normalizePlan(draft.plan))
        ScheduledSendLogic.validate(normalized)?.let { message = it; return }
        val error = runtime.saveTask(normalized)
        if (error != null) {
            message = error
            return
        }
        XToast.show(context, if (isNew) "已创建定时任务" else "已保存定时任务")
        dismiss()
    }

    fun remove() {
        val error = runtime.deleteTask(draft.id)
        if (error != null) {
            message = error
            return
        }
        XToast.show(context, "已删除任务")
        dismiss()
    }

    fun sendNow() {
        val normalized = draft.copy(plan = ScheduledSendLogic.normalizePlan(draft.plan))
        ScheduledSendLogic.validate(normalized)?.let { message = it; return }
        val error = runtime.saveTask(normalized, reschedule = false)
        if (error != null) {
            message = error
            return
        }
        val outcome = runtime.retry(normalized.id)
        if (outcome.startsWith("已发送")) {
            XToast.show(context, outcome)
            dismiss()
        } else {
            message = outcome
        }
    }

    chrome.back = {
        if (step == EditorStep.FORM || step == EditorStep.CONVERSATION) dismiss() else step = EditorStep.FORM
    }
    val headerTitle = when (step) {
        EditorStep.FORM -> if (isNew) "新建定时任务" else "编辑定时任务"
        EditorStep.CONVERSATION -> "选择会话"
        EditorStep.DATE -> "发送时间"
        EditorStep.TIME -> "添加发送时间"
        EditorStep.TEXT -> "添加文字"
    }
    val headerSummary = if (step == EditorStep.FORM && draft.targets.isNotEmpty()) sessionSummary(draft.targets) else null
    SideEffect {
        if (chrome.title != headerTitle) chrome.title = headerTitle
        if (chrome.summary != headerSummary) chrome.summary = headerSummary
    }
    if (step == EditorStep.CONVERSATION) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                val choices = remember(conversations, draft.targets) {
                    val listed = conversations.map { it.choice() }
                    val missing = draft.targets.filter { target ->
                        conversations.none { it.id == target.talker }
                    }.map { target ->
                        XChoiceOverlay.Choice(
                                target.talker,
                                target.name.ifBlank { target.talker },
                                "当前会话",
                                if (target.talker.endsWith("@chatroom")) "群聊" else "好友"
                        )
                    }
                    listed + missing
                }
                when {
                    loadingConversations -> XDialogSummary("正在读取会话…", "正在读取会话")
                    conversationError.isNotBlank() -> XDialogSummary(conversationError)
                    choices.isEmpty() -> XDialogSummary("没有可选会话")
                    else -> XSelectionContent(
                            choices = choices,
                            selected = draft.targets.map { it.talker }.toSet(),
                            multiple = true,
                            limit = ScheduledSendLogic.MAX_TARGETS,
                            onSelect = { values ->
                                val kept = draft.targets.filter { it.talker in values }
                                val keptIds = kept.map { it.talker }.toSet()
                                val added = conversations.filter { it.id in values && it.id !in keptIds }
                                        .map { ScheduledSendLogic.Target(it.id, it.name) }
                                draft = draft.copy(targets = kept + added)
                                message = ""
                                step = EditorStep.FORM
                            },
                            onDismiss = { step = EditorStep.FORM },
                            onBack = { step = EditorStep.FORM },
                            onCancel = ::dismiss
                    )
                }
            }
            return
        }
        if (step == EditorStep.TEXT) {
            XDialogForm(
                    actions = {
                        XDialogActions(
                                primaryText = "确定",
                                onPrimary = {
                                    if (textInput.isBlank()) {
                                        message = "文字内容不能为空"
                                    } else {
                                        draft = draft.copy(segments = draft.segments +
                                                ScheduledSendLogic.Segment(
                                                        ScheduledSendLogic.SegmentKind.TEXT, text = textInput))
                                        textInput = ""
                                        message = ""
                                        step = EditorStep.FORM
                                    }
                                },
                                onClose = { step = EditorStep.FORM },
                                closeText = "取消"
                        )
                    }
            ) {
                XTextFieldRow(
                        title = "文字内容",
                        value = textInput,
                        placeholder = "输入要发送的文字",
                        icon = XIcons.Notes,
                        singleLine = false,
                        minLines = 4,
                        maxHeight = 120.dp,
                        onValueChange = { textInput = it }
                )
                if (message.isNotBlank()) XDialogSummary(message)
            }
            return
        }
        if (step == EditorStep.DATE) {
            XDialogForm(
                    actions = {
                        XDialogActions(
                                primaryText = "确定",
                                onPrimary = {
                                    draft = draft.copy(plan = draft.plan.copy(
                                            repeat = ScheduledSendLogic.Repeat.ONCE,
                                            onceAt = dateValue.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
                                    ))
                                    message = ""
                                    step = EditorStep.FORM
                                },
                                onClose = { step = EditorStep.FORM }
                        )
                    }
            ) {
                XDateTimePicker(dateValue) { dateValue = it }
            }
            return
        }
        if (step == EditorStep.TIME) {
            XDialogForm(
                    actions = {
                        XDialogActions(
                                primaryText = "确定",
                                onPrimary = {
                                    val second = timeValue.hour * 3600 + timeValue.minute * 60 + timeValue.second
                                    draft = draft.copy(plan = draft.plan.copy(
                                            times = (draft.plan.times + second).distinct().sorted()
                                    ))
                                    message = ""
                                    step = EditorStep.FORM
                                },
                                onClose = { step = EditorStep.FORM }
                        )
                    }
            ) {
                XTimePicker(timeValue) { timeValue = it }
            }
            return
        }
        val canAdd = draft.segments.size < ScheduledSendLogic.MAX_SEGMENTS && !operation.busy
        XDialogForm(
                contentSpacing = 12.dp,
                actions = {
                    if (isNew) {
                        XDialogActions(
                                primaryText = "保存",
                                onPrimary = ::save,
                                onClose = ::dismiss,
                                closeText = "取消",
                                enabled = !operation.busy
                        )
                    } else {
                        XDialogActions(
                                primaryText = "保存",
                                onPrimary = ::save,
                                onClose = ::remove,
                                closeText = "删除任务",
                                secondaryText = "立即发送",
                                onSecondary = ::sendNow,
                                enabled = !operation.busy
                        )
                    }
                }
        ) {
            if (draft.result.isNotBlank()) XDialogSummary("上次结果：${draft.result}")
            XArrowRow(
                    title = "会话",
                    summary = sessionSummary(draft.targets),
                    icon = XIcons.Members,
                    enabled = !operation.busy,
                    onClick = {
                        step = EditorStep.CONVERSATION
                        if (conversations.isEmpty()) loadConversations()
                    }
            )
            if (draft.segments.isEmpty()) {
                XDialogSummary("尚未添加发送内容", "未添加内容")
            }
            draft.segments.forEachIndexed { index, segment ->
                XArrowRow(
                        title = segmentTitle(segment),
                        summary = segmentSummary(segment),
                        value = "移除",
                        icon = segmentIcon(segment),
                        enabled = !operation.busy,
                        onClick = {
                            draft = draft.copy(segments = draft.segments.filterIndexed { position, _ -> position != index })
                            message = ""
                        }
                )
            }
            XDropdownRow(
                    title = "内容类型",
                    icon = XIcons.Tag,
                    items = ContentKind.entries.map { it.label },
                    selectedIndex = ContentKind.entries.indexOf(contentKind),
                    enabled = !operation.busy,
                    onSelectedIndexChange = { contentKind = ContentKind.entries[it] }
            )
            when (contentKind) {
                ContentKind.TEXT -> XArrowRow(
                        title = "添加文字",
                        summary = "输入要发送的文字",
                        icon = XIcons.Notes,
                        enabled = canAdd,
                        onClick = {
                            textInput = ""
                            message = ""
                            step = EditorStep.TEXT
                        }
                )
                ContentKind.MEDIA -> XArrowRow(
                        title = "选择媒体",
                        summary = "从相册或本机选择图片、视频",
                        icon = XIcons.Image,
                        enabled = canAdd,
                        onClick = { pick(ScheduledSendLogic.SegmentKind.MEDIA) }
                )
                ContentKind.FILE -> XArrowRow(
                        title = "选择文件",
                        summary = "从本机选择图片、视频以外的文件",
                        icon = XIcons.Document,
                        enabled = canAdd,
                        onClick = { pick(ScheduledSendLogic.SegmentKind.FILE) }
                )
            }
            if (operation.busy) XDialogSummary(operation.label, "正在处理")
            val repeats = ScheduledSendLogic.Repeat.entries
            XDropdownRow(
                    title = "重复方式",
                    icon = XIcons.Repeat,
                    items = repeats.map { it.label },
                    selectedIndex = repeats.indexOf(draft.plan.repeat).coerceAtLeast(0),
                    enabled = !operation.busy,
                    onSelectedIndexChange = { index ->
                        draft = draft.copy(plan = switchRepeat(draft.plan, repeats[index]))
                        message = ""
                    }
            )
            when (draft.plan.repeat) {
                ScheduledSendLogic.Repeat.ONCE -> XArrowRow(
                        title = "发送时间",
                        summary = if (draft.plan.onceAt > 0L) ScheduledSendLogic.formatTime(draft.plan.onceAt)
                        else "请选择日期与时间",
                        icon = XIcons.Clock,
                        enabled = !operation.busy,
                        onClick = {
                            val base = draft.plan.onceAt.takeIf { it > 0L } ?: defaultOnceAt()
                            dateValue = LocalDateTime.ofInstant(Instant.ofEpochMilli(base), ZoneId.systemDefault())
                            step = EditorStep.DATE
                        }
                )
                ScheduledSendLogic.Repeat.DAILY, ScheduledSendLogic.Repeat.WEEKLY -> {
                    if (draft.plan.repeat == ScheduledSendLogic.Repeat.WEEKLY) {
                        Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            (1..7).forEach { day ->
                                val selected = day in draft.plan.weekdays
                                XChip(
                                        onClick = {
                                            val weekdays = if (selected) draft.plan.weekdays - day
                                            else draft.plan.weekdays + day
                                            draft = draft.copy(plan = draft.plan.copy(weekdays = weekdays))
                                            message = ""
                                        },
                                        modifier = Modifier.weight(1f),
                                        selected = selected,
                                        minWidth = 0.dp,
                                        minHeight = 40.dp,
                                        insideMargin = PaddingValues(horizontal = 4.dp)
                                ) {
                                    Text(
                                            text = "周" + ScheduledSendLogic.weekdayLabel(day),
                                            style = MiuixTheme.textStyles.footnote1
                                    )
                                }
                            }
                        }
                    }
                    draft.plan.times.forEach { second ->
                        XArrowRow(
                                title = "发送时间",
                                summary = ScheduledSendLogic.formatSecondOfDay(second),
                                value = "移除",
                                icon = XIcons.Clock,
                                enabled = !operation.busy,
                                onClick = {
                                    draft = draft.copy(plan = draft.plan.copy(times = draft.plan.times - second))
                                    message = ""
                                }
                        )
                    }
                    XArrowRow(
                            title = "添加时间",
                            summary = "选择时分秒",
                            icon = XIcons.AddCircle,
                            enabled = draft.plan.times.size < 24 && !operation.busy,
                            onClick = {
                                timeValue = LocalTime.now().withNano(0)
                                step = EditorStep.TIME
                            }
                    )
                }
            }
            if (message.isNotBlank()) XDialogSummary(message)
        }
}

private fun Context.findActivity(): Activity? {
    var current: Context? = this
    repeat(24) {
        if (current is Activity) return current
        val next = (current as? ContextWrapper)?.baseContext ?: return null
        if (next === current) return null
        current = next
    }
    return null
}

private fun displayName(resolver: ContentResolver, uri: Uri): String? = runCatching {
    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
    }
}.getOrNull()

private fun defaultOnceAt(): Long {
    val minute = System.currentTimeMillis() / 60_000L
    return (minute + 1L) * 60_000L
}

private fun switchRepeat(plan: ScheduledSendLogic.Plan, repeat: ScheduledSendLogic.Repeat): ScheduledSendLogic.Plan {
    val now = System.currentTimeMillis()
    val zone = ZoneId.systemDefault()
    val local = Instant.ofEpochMilli(now).atZone(zone)
    val currentSecond = local.hour * 3600 + local.minute * 60 + local.second
    return when (repeat) {
        ScheduledSendLogic.Repeat.ONCE -> ScheduledSendLogic.Plan(
                repeat = repeat,
                onceAt = plan.onceAt.takeIf { it > now } ?: defaultOnceAt()
        )
        ScheduledSendLogic.Repeat.DAILY -> ScheduledSendLogic.Plan(
                repeat = repeat,
                times = plan.times.ifEmpty { listOf(currentSecond) }
        )
        ScheduledSendLogic.Repeat.WEEKLY -> ScheduledSendLogic.Plan(
                repeat = repeat,
                times = plan.times.ifEmpty { listOf(currentSecond) },
                weekdays = plan.weekdays.ifEmpty { setOf(local.dayOfWeek.value) }
        )
    }
}

@Composable
private fun ScheduledTaskRows(
        task: ScheduledSendLogic.Task,
        runtime: ScheduledSendRuntime,
        editable: Boolean,
        onEdit: () -> Unit
) {
    val pending = task.pendingSlot != 0L
    val busy = pending || task.retrySlot != 0L
    XArrowRow(
            title = ScheduledSendLogic.planSummary(task.plan),
            summary = "${task.targets.size} 会话 · ${segmentsSummary(task.segments)}",
            value = taskStatusText(task),
            icon = taskIcon(task),
            enabled = editable && !busy,
            onClick = onEdit
    )
    XSwitchRow(
            title = "任务开关",
            summary = if (task.enabled) "到达设定时间自动发送" else "已暂停，不触发发送",
            icon = XIcons.Tasks,
            checked = task.enabled,
            enabled = editable && !busy,
            onCheckedChange = { runtime.setTaskEnabled(task.id, it) }
    )
}

private fun sessionSummary(targets: List<ScheduledSendLogic.Target>): String = when {
    targets.isEmpty() -> "选择好友或群聊"
    targets.size == 1 -> targets.first().name.ifBlank { targets.first().talker }
    else -> "已选 ${targets.size} 个会话"
}

private fun taskStatusText(task: ScheduledSendLogic.Task): String = when {
    task.pendingSlot != 0L -> {
        val done = task.deliveries.count {
            it.status == ScheduledSendLogic.Status.SUCCESS || it.status == ScheduledSendLogic.Status.FAILED
        }
        if (task.targets.size > 1) "发送中 $done/${task.targets.size}"
        else ScheduledSendLogic.Status.PROCESSING.label
    }
    task.retrySlot != 0L -> "等待重试"
    task.status == ScheduledSendLogic.Status.PROCESSING -> ScheduledSendLogic.Status.IDLE.label
    task.status == ScheduledSendLogic.Status.IDLE && !task.enabled -> "已暂停"
    else -> task.status.label
}

private fun taskIcon(task: ScheduledSendLogic.Task) = when (task.status) {
    ScheduledSendLogic.Status.FAILED, ScheduledSendLogic.Status.PARTIAL -> XIcons.Warning
    ScheduledSendLogic.Status.SUCCESS -> XIcons.Ok
    ScheduledSendLogic.Status.PROCESSING -> XIcons.Refresh
    ScheduledSendLogic.Status.IDLE -> XIcons.Clock
}

private fun segmentsSummary(segments: List<ScheduledSendLogic.Segment>): String {
    if (segments.isEmpty()) return "未添加内容"
    val order = ScheduledSendLogic.SegmentKind.entries
    return segments.groupingBy { it.kind }.eachCount()
            .entries.sortedBy { order.indexOf(it.key) }
            .joinToString("、") { "${it.key.label}×${it.value}" }
}

private fun segmentTitle(segment: ScheduledSendLogic.Segment): String = when (segment.kind) {
    ScheduledSendLogic.SegmentKind.TEXT -> "文字"
    else -> segment.kind.label + (if (segment.name.isNotBlank()) "：" + segment.name else "")
}

private fun segmentSummary(segment: ScheduledSendLogic.Segment): String =
        if (segment.isText) segment.text.replace('\n', ' ').take(48) else segment.path.takeLast(48)

private fun segmentIcon(segment: ScheduledSendLogic.Segment) = when (segment.kind) {
    ScheduledSendLogic.SegmentKind.TEXT -> XIcons.Notes
    ScheduledSendLogic.SegmentKind.MEDIA -> XIcons.Image
    ScheduledSendLogic.SegmentKind.FILE -> XIcons.Document
}
