package com.x.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.x.ai.*
import com.x.api.ApiProfile
import com.x.core.XLog
import com.x.core.XToast
import com.x.feature.wechat.ApiMediaRuntime
import com.x.feature.wechat.ScheduledSendFeature
import com.x.feature.wechat.ScheduledSendLogic
import com.x.feature.wechat.UiSupport
import com.x.feature.wechat.WeChatFeatures
import com.x.ui.components.*
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.window.WindowDialog

private enum class AiDialogStep { ACTIONS, API, RANGE, DATE, SCHEDULE, GENERATING, FAILED, RESULT, RENDERING, SAVING, SENDING, SENT, UNKNOWN }
private enum class AiResultStyle(val title: String) { TEXT("文字"), IMAGE("图片") }

/** 「设置」页默认只固定模块设置与自定义开关，不预选功能开关。 */
internal val DEFAULT_CUSTOM_SWITCHES: Set<String> = emptySet()

/** 弹窗「设置」页里的功能主开关。 */
internal data class AiShortcutSwitch(
        val id: String,
        val title: String,
        val summary: String,
        val checked: Boolean,
        val enabled: Boolean = true,
        val icon: ImageVector = XIcons.Settings
)

/** 聊天快捷、范围选择与同一份总结的文字和图片结果。 */
@Composable
internal fun AiConversationDialog(
        show: Boolean, initialTask: AiTask?, conversation: String,
        summaryEnabled: Boolean, replyEnabled: Boolean, replySelected: Boolean, group: Boolean,
        observe: ((AiReplyStatus?) -> Unit) -> AiCancellation,
        generate: (AiTask, AiTimeRange?, String?, (String) -> Unit, (String) -> Unit, (Result<AiSummaryResult>) -> Unit) -> AiCancellation,
        send: (String, (Result<Boolean>) -> Unit) -> AiCancellation,
        toggleReply: (Boolean, (Result<Boolean>) -> Unit) -> AiCancellation,
        onDismiss: () -> Unit, onDismissFinished: () -> Unit,
        conversationReady: Boolean = true,
        talker: String = "",
        apiEnabled: Boolean = false,
        scheduledEnabled: Boolean = false,
        shortcutSwitches: List<AiShortcutSwitch> = emptyList(),
        customSwitches: Set<String> = DEFAULT_CUSTOM_SWITCHES,
        onCustomSwitchesChange: ((Set<String>) -> Unit)? = null,
        customChoices: List<XChoiceOverlay.Choice> = emptyList(),
        onToggleShortcut: ((String, Boolean) -> Unit)? = null,
        onOpenSettings: (() -> Unit)? = null,
        sendImage: (File, (Result<Boolean>) -> Unit) -> AiCancellation = { _, callback ->
            callback(Result.failure(IllegalStateException("图片发送通道未就绪"))); AiCancellation {}
        }, clearReplyContext: (((Result<Unit>) -> Unit) -> AiCancellation)? = null,
        summaryStats: ((AiTimeRange, (String) -> Unit, (Result<AiSummaryStats>) -> Unit) -> AiCancellation)? = null
) {
    val context = LocalContext.current
    val operation = remember { AiUiOperation() }
    val dialogs = remember { XUiDialogs() }
    var dialogCustomSwitches by remember { mutableStateOf(customSwitches) }
    val customSwitchIds = shortcutSwitches.map { it.id }.filter { it in dialogCustomSwitches }
    var step by remember { mutableStateOf(if (initialTask == null) AiDialogStep.ACTIONS else AiDialogStep.RANGE) }
    var task by remember { mutableStateOf(initialTask ?: AiTask.SUMMARY) }
    var statsOnly by remember { mutableStateOf(false) }
    var customPrompt by remember { mutableStateOf("") }
    var customActive by remember { mutableStateOf(false) }
    var actionsTab by remember { mutableIntStateOf(0) }
    var selected by remember { mutableStateOf(replySelected) }
    var replyState by remember { mutableStateOf<AiReplyStatus?>(null) }
    var preset by remember { mutableIntStateOf(0) }
    var output by remember { mutableStateOf(AiResultStyle.IMAGE) }
    var range by remember { mutableStateOf(AiTimeRange.recent(1)) }
    var generatedRange by remember { mutableStateOf<AiTimeRange?>(null) }
    var result by remember { mutableStateOf("") }
    var document by remember { mutableStateOf<AiSummaryDocument?>(null) }
    var image by remember { mutableStateOf<AiReportImageFile?>(null) }
    var message by remember { mutableStateOf("") }
    var progress by remember { mutableStateOf("") }
    var streamText by remember { mutableStateOf("") }
    var editStart by remember { mutableStateOf(true) }
    var date by remember { mutableStateOf(LocalDateTime.now()) }
    var scheduleTask by remember { mutableStateOf<ScheduledSendLogic.Task?>(null) }
    val scheduleChrome = remember { ScheduledSendEditorChrome(true, true) }
    val scheduleRuntime = remember { ScheduledSendFeature.current() }
    val apiChannel = remember { ApiMediaRuntime.current }
    var apiSnapshot by remember { mutableStateOf<Pair<List<ApiProfile>, String>?>(null) }
    var apiCall by remember { mutableStateOf<AiCancellation?>(null) }
    var replyCall by remember { mutableStateOf<AiCancellation?>(null) }
    val presets = listOf("今天", "昨天", "最近1小时", "最近24小时", "最近7天")
    val labels = presets + "自定义"
    fun presetRange(index: Int): AiTimeRange = when (index) {
        0 -> AiTimeRange.today()
        1 -> AiTimeRange.yesterday()
        2 -> AiTimeRange.recent(1)
        3 -> AiTimeRange.recent(24)
        else -> AiTimeRange.recent(168)
    }
    val colors = MiuixTheme.colorScheme
    val imageColors = AiReportColors(colors.surface.toArgb(), colors.surfaceContainer.toArgb(), colors.onSurface.toArgb(),
            colors.onSurfaceVariantSummary.toArgb(), colors.primary.toArgb())
    fun close() { operation.cancel(); onDismiss() }
    fun back() {
        operation.cancel(); message = ""
        step = when {
            step == AiDialogStep.API -> AiDialogStep.ACTIONS
            step == AiDialogStep.RENDERING && document != null -> { output = AiResultStyle.TEXT; AiDialogStep.RESULT }
            step == AiDialogStep.DATE -> AiDialogStep.RANGE
            task == AiTask.SUMMARY && step in listOf(AiDialogStep.GENERATING, AiDialogStep.FAILED, AiDialogStep.RESULT) -> AiDialogStep.RANGE
            initialTask == null && step == AiDialogStep.RANGE -> AiDialogStep.ACTIONS
            else -> { close(); step }
        }
    }
    /** 点空白与返回手势：执行中忽略，其余按返回逐级退出。 */
    fun dismissByGesture() {
        when (step) {
            AiDialogStep.GENERATING, AiDialogStep.RENDERING, AiDialogStep.SAVING, AiDialogStep.SENDING -> Unit
            AiDialogStep.SCHEDULE -> scheduleChrome.back()
            else -> back()
        }
    }
    fun copy() {
        val body = when {
            customActive -> result
            task == AiTask.SUMMARY -> document?.plainText().orEmpty()
            else -> result
        }
        message = if (UiSupport.copy(context, task.title, body)) "已复制" else "复制失败"
    }
    fun renderImage() {
        val content = document ?: return
        output = AiResultStyle.IMAGE
        if (image != null) { step = AiDialogStep.RESULT; return }
        step = AiDialogStep.RENDERING; message = ""
        val call = AiCall()
        val started = System.nanoTime()
        operation.run("正在生成图片", call, { AiReportImage.generate(context, content, imageColors, call::check) }) { response ->
            XLog.trace("X/AI-Report", "图片生成：renderMs=${(System.nanoTime() - started) / 1_000_000} ok=${response.isSuccess}")
            response.onSuccess { image = it }
                    .onFailure { output = AiResultStyle.TEXT; message = it.message ?: "图片生成失败，文字结果已保留" }
            step = AiDialogStep.RESULT
        }
    }
    fun begin() {
        val custom = task == AiTask.SUMMARY && !statsOnly && customPrompt.isNotBlank()
        if (task == AiTask.SUMMARY && !statsOnly && !conversationReady) { message = "会话尚未就绪，请稍候或返回重试"; return }
        val chosen = if (task == AiTask.SUMMARY) runCatching {
            (if (preset >= presets.size) range else presetRange(preset)).also { it.validate() }
        }.getOrElse { message = "请选择有效起止时间，最长30天"; return } else null
        val chosenConversation = conversation
        generatedRange = chosen
        customActive = custom
        if (statsOnly) {
            val time = chosen ?: return
            val statsCall = summaryStats ?: run { message = "统计通道未就绪"; return }
            image?.let { old -> AiUiWork.run(block = { old.file.delete() }, callback = {}) }; image = null
            document = null; result = ""; streamText = ""; step = AiDialogStep.GENERATING; message = ""
            progress = "正在本机统计聊天消息…"
            operation.start("正在统计", { callback ->
                statsCall.invoke(time, { if (show && step == AiDialogStep.GENERATING) progress = it }, callback)
            }) { response ->
                response.onSuccess { stats ->
                    val prepared = runCatching { AiSummaryReport(chosenConversation, time, "", stats, group).document() }
                    prepared.onSuccess {
                        document = it
                        if (output == AiResultStyle.IMAGE) renderImage() else step = AiDialogStep.RESULT
                    }.onFailure { message = it.message ?: "结果排版失败"; step = AiDialogStep.FAILED }
                }.onFailure { streamText = ""; message = it.message ?: "统计失败"; step = AiDialogStep.FAILED }
            }
            return
        }
        image?.let { old -> AiUiWork.run(block = { old.file.delete() }, callback = {}) }; image = null
        document = null; result = ""; streamText = ""; step = AiDialogStep.GENERATING; message = ""
        progress = "正在读取并整理文字…"
        operation.start("正在生成", { callback -> generate(task, chosen, if (custom) customPrompt.trim() else null,
                { if (show && step == AiDialogStep.GENERATING) progress = it },
                { if (show && step == AiDialogStep.GENERATING) streamText = it }, callback) }) { response ->
            response.onSuccess { value ->
                streamText = ""
                result = value.text
                if (task == AiTask.READ) step = AiDialogStep.RESULT
                else if (custom) {
                    document = null
                    step = AiDialogStep.RESULT
                } else {
                    progress = "正在排版"
                    val layoutStarted = System.nanoTime()
                    operation.run("正在排版", block = {
                        AiSummaryReport(chosenConversation, chosen, value.text, value.stats, group).document()
                    }) { prepared ->
                        prepared.onSuccess {
                            XLog.trace("X/AI-Report", "结果排版：layoutMs=${(System.nanoTime() - layoutStarted) / 1_000_000} " +
                                    "textChars=${value.text.length}")
                            document = it
                            if (output == AiResultStyle.IMAGE) renderImage() else step = AiDialogStep.RESULT
                        }.onFailure { message = it.message ?: "结果排版失败"; step = AiDialogStep.FAILED }
                    }
                }
            }.onFailure { streamText = ""; message = it.message ?: "生成失败"; step = AiDialogStep.FAILED }
        }
    }
    fun saveImage() {
        val current = image ?: return
        if (android.os.Build.VERSION.SDK_INT < 29) {
            val activity = context.reportActivity() ?: run { message = "保存页面不可用"; return }
            val requestCode = 0x58414905
            val intent = android.content.Intent(android.content.Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(android.content.Intent.CATEGORY_OPENABLE); type = "image/png"
                putExtra(android.content.Intent.EXTRA_TITLE, "聊天总结.png")
                addFlags(android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            }
            if (!HostResultBridge.prepare(activity, requestCode) { picked ->
                val uri = picked?.data
                if (uri == null) step = AiDialogStep.RESULT
                else if (show && image === current) operation.run("正在保存图片", block = {
                    requireNotNull(context.contentResolver.openOutputStream(uri)).use { out -> current.file.inputStream().use { it.copyTo(out) } }
                }) { response -> step = AiDialogStep.RESULT; message = response.fold({ "图片已保存" }, { "图片保存失败，可重试" }) }
            }) { message = "图片保存通道未就绪"; return }
            step = AiDialogStep.SAVING
            try { @Suppress("DEPRECATION") activity.startActivityForResult(intent, requestCode) }
            catch (_: Exception) { HostResultBridge.cancel(requestCode); step = AiDialogStep.RESULT; message = "无法打开图片保存位置" }
        } else {
            step = AiDialogStep.SAVING; message = ""
            val call = AiCall()
            operation.run("正在保存图片", call, { AiReportImage.saveToAlbum(context, current, call::check) }) { response ->
                step = AiDialogStep.RESULT
                message = response.fold({ "图片已保存到相册 Pictures/ChatSummaries" }, { it.message ?: "图片保存失败，可重试" })
            }
        }
    }
    fun sendResult() {
        step = AiDialogStep.SENDING; message = ""
        operation.start("正在提交", { callback ->
            if (customActive) send(result, callback)
            else if (output == AiResultStyle.IMAGE) sendImage(requireNotNull(image).file, callback)
            else send(requireNotNull(document).plainText(), callback)
        }) { response ->
            step = if (response.getOrNull() == true) AiDialogStep.SENT else AiDialogStep.UNKNOWN
            message = if (step == AiDialogStep.SENT) "已交给微信处理，请在原会话核对发送状态"
                    else response.exceptionOrNull()?.message ?: "未确认提交成功，请先查看原会话"
        }
    }
    LaunchedEffect(replySelected) { if (step == AiDialogStep.ACTIONS) selected = replySelected }
    DisposableEffect(Unit) {
        val subscription = observe { replyState = it }
        onDispose {
            subscription.cancel(); operation.cancel(); apiCall?.cancel(); replyCall?.cancel(); HostResultBridge.cancel(0x58414905)
            image?.let { old -> AiUiWork.run(block = { old.file.delete() }, callback = {}) }
        }
    }
    LaunchedEffect(Unit) { if (initialTask == AiTask.READ) begin() }
    LaunchedEffect(show) { if (!show) operation.cancel() }
    LaunchedEffect(apiEnabled) {
        val channel = apiChannel ?: return@LaunchedEffect
        if (!apiEnabled || apiSnapshot != null) return@LaunchedEffect
        apiCall = channel.profiles { result -> result.onSuccess { apiSnapshot = it } }
    }
    val footerReplyOn = shortcutSwitches.firstOrNull { it.id == WeChatFeatures.AI_REPLY.id }?.checked ?: replyEnabled
    val replyFooterVisible = step == AiDialogStep.ACTIONS && actionsTab == 0 && footerReplyOn && selected && replyEnabled
    WindowDialog(show = show, title = when (step) {
        AiDialogStep.ACTIONS -> "模块助手"
        AiDialogStep.API -> "API"
        AiDialogStep.DATE -> if (editStart) "开始时间" else "结束时间"
        AiDialogStep.SCHEDULE -> scheduleChrome.title
        AiDialogStep.RESULT, AiDialogStep.SENT, AiDialogStep.UNKNOWN -> if (statsOnly) "本地统计结果" else "${task.title}结果"
        else -> task.title
    }, summary = if (step == AiDialogStep.SCHEDULE) scheduleChrome.summary else conversation,
            onDismissRequest = { dismissByGesture() }, onDismissFinished = onDismissFinished) {
        val actions: @Composable ColumnScope.() -> Unit = {
            when (step) {
                AiDialogStep.ACTIONS -> if (clearReplyContext == null) {
                    XDialogSingleAction("完成", enabled = !operation.busy, onClick = ::close)
                } else XDialogActions("完成", onPrimary = ::close, closeText = "清空上下文", onClose = {
                    operation.start("正在清空上下文", clearReplyContext) { response ->
                        XToast.show(context, response.fold({ "已清空本会话回复上下文" }, { it.message ?: "清空失败" }))
                        message = ""
                    }
                }, enabled = !operation.busy)
                AiDialogStep.API -> Unit
                AiDialogStep.SCHEDULE -> Unit
                AiDialogStep.RANGE -> XDialogActions("生成", onPrimary = ::begin, onClose = ::back,
                        closeText = if (initialTask == null) "返回" else "取消")
                AiDialogStep.DATE -> XDialogActions("确定", onPrimary = {
                    val at = date.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
                    range = if (editStart) range.copy(start = at) else range.copy(end = at); step = AiDialogStep.RANGE
                }, onClose = { step = AiDialogStep.RANGE })
                AiDialogStep.GENERATING, AiDialogStep.RENDERING -> XDialogSingleAction("取消", onClick = ::back)
                AiDialogStep.FAILED -> XDialogActions("重试", onPrimary = ::begin, onClose = ::back, closeText = "返回")
                AiDialogStep.RESULT -> if (task == AiTask.READ) XDialogActions("复制", onPrimary = ::copy, onClose = ::close, closeText = "关闭")
                    else {
                        val textOutput = customActive || output == AiResultStyle.TEXT
                        XDialogActions("发送", onPrimary = ::sendResult, onClose = ::back, closeText = "返回",
                                secondaryText = if (textOutput) "复制" else "保存",
                                onSecondary = { if (textOutput) copy() else saveImage() })
                    }
                AiDialogStep.SAVING, AiDialogStep.SENDING -> XDialogSingleAction("正在处理", enabled = false, onClick = {})
                AiDialogStep.SENT, AiDialogStep.UNKNOWN -> XDialogActions("完成", onPrimary = ::close,
                        onClose = { step = AiDialogStep.RESULT }, closeText = "返回")
            }
        }
        if (step == AiDialogStep.SCHEDULE) {
            val currentTask = scheduleTask
            if (currentTask != null && scheduleRuntime != null) {
                ScheduledSendEditorContent(
                        initial = currentTask,
                        isNew = true,
                        runtime = scheduleRuntime,
                        chrome = scheduleChrome,
                        onDismiss = {
                            scheduleTask = null
                            step = AiDialogStep.ACTIONS
                            message = ""
                        }
                )
            }
            return@WindowDialog
        }
        if (step == AiDialogStep.RESULT && task == AiTask.SUMMARY) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (customActive) {
                    SelectionContainer {
                        Text(result, modifier = Modifier.fillMaxWidth(),
                                style = MiuixTheme.textStyles.body2, color = MiuixTheme.colorScheme.onSurface)
                    }
                } else {
                    XTabs(AiResultStyle.entries.map { it.title }, output.ordinal,
                            onSelected = { if (AiResultStyle.entries[it] == AiResultStyle.IMAGE) renderImage() else output = AiResultStyle.TEXT },
                            horizontalPadding = 0.dp)
                    if (output == AiResultStyle.IMAGE) image?.let { AiReportImagePreview(it, Modifier.weight(1f, fill = false)) }
                    else document?.let { AiSummaryContent(it, Modifier.weight(1f, fill = false)) }
                }
                if (message.isNotBlank()) AiSupportingText(message)
                actions()
            }
        } else XDialogForm(contentSpacing = if (step == AiDialogStep.RANGE) 8.dp else 12.dp,
                actionsSpacing = if (step == AiDialogStep.API) 0.dp else 12.dp, actions = actions) {
            when (step) {
                AiDialogStep.ACTIONS -> {
                    XTabs(listOf("智能", "设置"), actionsTab, { actionsTab = it }, horizontalPadding = 16.dp)
                    val switchesUsable = !operation.busy && onToggleShortcut != null
                    /** 按开关列表取状态，没有该项时用传入值。 */
                    fun featureOn(id: String, fallback: Boolean) = shortcutSwitches.firstOrNull { it.id == id }?.checked ?: fallback
                    val summaryOn = featureOn(WeChatFeatures.AI_SUMMARY.id, summaryEnabled)
                    val apiOn = featureOn(WeChatFeatures.API_MESSAGE.id, apiEnabled)
                    val scheduledOn = featureOn(WeChatFeatures.SCHEDULED_SEND.id, scheduledEnabled)
                    val replyOn = featureOn(WeChatFeatures.AI_REPLY.id, replyEnabled)
                    val smartRows = buildList<@Composable () -> Unit> {
                        add {
                            XSwitchArrowRow("聊天总结",
                                    summary = when {
                                        !summaryOn -> "已关闭"
                                        !summaryEnabled -> "会话尚未就绪，请稍候"
                                        else -> "选择时间生成总结或本地统计"
                                    },
                                    icon = XIcons.Notes, checked = summaryOn, enabled = summaryOn && summaryEnabled && !operation.busy,
                                    switchEnabled = switchesUsable, onCheckedChange = { onToggleShortcut?.invoke(WeChatFeatures.AI_SUMMARY.id, it) },
                                    onClick = {
                                        task = AiTask.SUMMARY; statsOnly = false; customPrompt = ""; customActive = false; step = AiDialogStep.RANGE; message = ""
                                    })
                        }
                        add {
                            XSwitchArrowRow("调用 API",
                                    summary = when {
                                        !apiOn -> "已关闭"
                                        !apiEnabled -> "暂不可用"
                                        else -> "选择接口生成结果"
                                    },
                                    icon = XIcons.Link, checked = apiOn, enabled = apiOn && apiEnabled && !operation.busy,
                                    switchEnabled = switchesUsable, onCheckedChange = { onToggleShortcut?.invoke(WeChatFeatures.API_MESSAGE.id, it) },
                                    onClick = { step = AiDialogStep.API; message = "" })
                        }
                        if (scheduleRuntime != null) add {
                            XSwitchArrowRow("定时发送",
                                    summary = when {
                                        !scheduledOn -> "已关闭"
                                        !scheduledEnabled -> "暂不可用"
                                        else -> "设定时间自动发送消息"
                                    },
                                    icon = XIcons.Clock, checked = scheduledOn, enabled = scheduledOn && scheduledEnabled && !operation.busy,
                                    switchEnabled = switchesUsable, onCheckedChange = { onToggleShortcut?.invoke(WeChatFeatures.SCHEDULED_SEND.id, it) },
                                    onClick = {
                                        val name = conversation.trim().takeIf {
                                            it.isNotBlank() && it != talker && !it.endsWith("…") && !it.startsWith("AI ")
                                        }.orEmpty()
                                        scheduleTask = ScheduledSendLogic.Task(
                                                id = ScheduledSendLogic.newId(),
                                                targets = listOf(ScheduledSendLogic.Target(talker, name)),
                                                plan = ScheduledSendLogic.Plan(
                                                        onceAt = (System.currentTimeMillis() / 60_000L + 5L) * 60_000L
                                                )
                                        )
                                        scheduleChrome.title = "新建定时任务"
                                        scheduleChrome.summary = null
                                        step = AiDialogStep.SCHEDULE
                                        message = ""
                                    })
                        }
                        add {
                            XSwitchRow("自动回复",
                                    summary = when {
                                        !replyOn -> "功能未开启，打开后生效"
                                        !replyEnabled -> "会话尚未就绪，请稍候"
                                        group -> "本群仅 @我时回复"
                                        else -> "回复此好友的新文字"
                                    },
                                    icon = XIcons.Members, checked = replyOn && selected,
                                    enabled = (replyOn && replyEnabled || conversationReady) && !operation.busy, onCheckedChange = { value ->
                                if (value && !replyOn) onToggleShortcut?.invoke(WeChatFeatures.AI_REPLY.id, true)
                                val previous = selected
                                selected = value
                                message = if (value) "本会话已开启" else "本会话已关闭"
                                replyCall?.cancel()
                                replyCall = try {
                                    toggleReply(value) { response ->
                                        replyCall = null
                                        response.onSuccess { selected = it; message = if (it) "本会话已开启" else "本会话已关闭" }
                                                .onFailure { selected = previous; message = it.message ?: "保存失败" }
                                    }
                                } catch (error: Exception) {
                                    selected = previous
                                    message = error.message ?: "保存失败"
                                    null
                                }
                            })
                        }
                    }
                    val settingRows = buildList<@Composable () -> Unit> {
                        add {
                            XArrowRow("模块设置", "打开模块设置页", icon = XIcons.Settings,
                                    enabled = !operation.busy && onOpenSettings != null, onClick = {
                                onOpenSettings?.invoke()
                            })
                        }
                        add {
                            XArrowRow("自定义开关", if (customSwitchIds.isEmpty()) "选择要放在这里的常用功能开关"
                                    else "已选 ${customSwitchIds.size} 个常用开关",
                                    icon = XIcons.Tune, enabled = !operation.busy && onToggleShortcut != null) {
                                dialogs.selectMany("自定义开关", selectedFirstChoices(customChoices, dialogCustomSwitches),
                                        dialogCustomSwitches) { chosen ->
                                    dialogCustomSwitches = chosen
                                    onCustomSwitchesChange?.invoke(chosen)
                                }
                            }
                        }
                        customSwitchIds.forEach { id ->
                            add {
                                shortcutSwitches.firstOrNull { it.id == id }?.let { item -> key(item.id) {
                                    XSwitchRow(item.title, item.summary, icon = item.icon, checked = item.checked,
                                            enabled = item.enabled && !operation.busy,
                                            onCheckedChange = { onToggleShortcut?.invoke(item.id, it) })
                                } }
                            }
                        }
                    }
                    val footer: (@Composable () -> Unit)? = if (replyFooterVisible) {
                        {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                Text(replyState?.let(::replyStatusText) ?: "等待新消息", modifier = Modifier.weight(1f),
                                        style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (message.isNotBlank()) Text(message, style = MiuixTheme.textStyles.footnote1,
                                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 1,
                                        overflow = TextOverflow.Ellipsis)
                            }
                        }
                    } else null
                    XBoundedRows(maxRows = 4, rows = if (actionsTab == 0) smartRows else settingRows, footer = footer)
                    if (operation.busy && operation.label != "正在清空上下文") XProgressCard(operation.label)
                }
                AiDialogStep.API -> ApiQuickPanel(talker = talker, enabled = apiEnabled && !operation.busy,
                        onClose = ::back, initial = apiSnapshot, onLoaded = { apiSnapshot = it })
                AiDialogStep.RANGE -> if (task == AiTask.SUMMARY) {
                    Column(Modifier.fillMaxWidth()) {
                        XFieldLabel("统计方式")
                        XTabs(listOf("AI 总结", "本地统计"), if (statsOnly) 1 else 0, { statsOnly = it == 1; message = "" },
                                horizontalPadding = 0.dp)
                    }
                    XTabs(AiResultStyle.entries.map { it.title }, output.ordinal,
                            onSelected = { output = AiResultStyle.entries[it] }, horizontalPadding = 16.dp)
                    XDialogHint(if (statsOnly) "仅在本机统计，不调用 AI" else "按所选时间生成总结，文字或图片可切换",
                            modifier = Modifier.padding(horizontal = 4.dp))
                    XDropdownRow("时间范围", icon = XIcons.Clock, items = labels, selectedIndex = preset, onSelectedIndexChange = {
                        preset = it; message = ""; if (it < presets.size) range = presetRange(it)
                    })
                    if (preset >= presets.size) {
                        XArrowRow("开始", AiTimeRange.format(range.start), icon = XIcons.Clock, onClick = {
                            editStart = true; date = LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(range.start), ZoneId.systemDefault()); step = AiDialogStep.DATE
                        })
                        XArrowRow("结束", AiTimeRange.format(range.end), icon = XIcons.Clock, onClick = {
                            editStart = false; date = LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(range.end), ZoneId.systemDefault()); step = AiDialogStep.DATE
                        })
                    }
                    HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp),
                            color = MiuixTheme.colorScheme.onSurfaceVariantActions.copy(alpha = .16f))
                    XTextFieldRow("自定义总结", value = customPrompt, placeholder = "例如：统计昨天谁发了多少视频", singleLine = false, minLines = 1,
                            icon = XIcons.Edit, enabled = !statsOnly && !operation.busy,
                            supportingText = {
                                if (statsOnly) "本地统计按固定模板汇总，不使用自定义要求"
                                else "选填；按所选时间由 AI 直接回答，输出纯文字"
                            },
                            onValueChange = { customPrompt = it; message = "" })
                } else AiSupportingText("将这条消息整理为简短要点。")
                AiDialogStep.DATE -> XDateTimePicker(date) { date = it }
                AiDialogStep.GENERATING, AiDialogStep.RENDERING, AiDialogStep.SAVING, AiDialogStep.SENDING -> {
                    val shown = when (step) {
                        AiDialogStep.GENERATING -> Triple(progress, AiProgress.hint(progress), AiProgress.fraction(progress))
                        AiDialogStep.RENDERING -> Triple("正在绘制完整总结图片", "单张多栏排版，在本机生成。", AiProgress.fraction("正在排版"))
                        AiDialogStep.SAVING -> Triple("正在保存总结图片", "写入相册后即可查看。", .97f)
                        else -> Triple("正在发送", "处理完成后请在原会话核对。", 1f)
                    }
                    XProgressCard(shown.first, description = shown.second, progress = shown.third)
                    if (step == AiDialogStep.GENERATING && streamText.isNotBlank()) AiStreamPreview(streamText)
                }
                AiDialogStep.FAILED -> {
                    Text(if (message.contains("没有") && message.contains("消息")) "所选时间段没有文字消息" else "本次未能生成", style = MiuixTheme.textStyles.headline2)
                    AiSupportingText(message); generatedRange?.let { AiSupportingText(it.label()) }
                }
                AiDialogStep.RESULT -> AiSummaryPreview(result)
                AiDialogStep.SENT, AiDialogStep.UNKNOWN, AiDialogStep.SCHEDULE -> Unit
            }
            if (message.isNotBlank() && step != AiDialogStep.FAILED && !replyFooterVisible) {
                AiSupportingText(message, Modifier.padding(horizontal = 16.dp))
            }
        }
    }
    dialogs.Render()
}

@Composable
internal fun AiSummaryPreview(text: String) { SelectionContainer { Text(text.trim(), style = MiuixTheme.textStyles.paragraph) } }

@Composable
private fun AiStreamPreview(text: String) {
    val preview = remember(text) {
        val trimmed = text.trimStart()
        val limit = 600
        if (trimmed.length <= limit) trimmed else {
            val start = (trimmed.length - limit).let { offset ->
                trimmed.indexOf('\n', offset).takeIf { it in offset + 1 until trimmed.length }?.plus(1) ?: offset
            }
            "…" + trimmed.substring(start)
        }
    }
    Text(preview, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp), style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 8,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
}

internal fun android.content.Context.reportActivity(): android.app.Activity? {
    var current: android.content.Context? = this
    repeat(16) { if (current is android.app.Activity) return current; current = (current as? android.content.ContextWrapper)?.baseContext ?: return null }
    return null
}
