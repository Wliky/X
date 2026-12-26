package com.x.ui

import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import com.x.ai.*
import com.x.core.XToast
import com.x.feature.wechat.WeChatFeatures
import com.x.host.SelfAccount
import com.x.ui.components.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import top.yukonga.miuix.kmp.basic.ScrollBehavior

/** 会话回复状态的一行文字：阶段、排队条数与更新时间。 */
internal fun replyStatusText(status: AiReplyStatus): String = buildString {
    append(status.state.label)
    if (status.queued > 1) append("（排队 ").append(status.queued).append(" 条）")
    if (!status.state.active) {
        append(" · ")
        append(Instant.ofEpochMilli(status.at).atZone(ZoneId.systemDefault()).format(REPLY_CLOCK))
    }
}

private val REPLY_CLOCK = DateTimeFormatter.ofPattern("HH:mm")

internal object AiUiWork {
    private val main = Handler(Looper.getMainLooper())
    private val worker = AiWorkQueue({ check(main.post(it)) { "设置页面已关闭" } })
    fun <T> run(call: AiCall? = null, block: () -> T, callback: (Result<T>) -> Unit): AiCancellation =
            worker.submit(call, block = block, callback = callback)
}

@Composable
internal fun AiHomeScreen(features: List<FeatureUi>, scrollBehavior: ScrollBehavior, topInset: Dp, contentBottomPadding: Dp,
                          onOpen: (FeatureUi) -> Unit, onOpenSettings: () -> Unit, onToggle: (String, Boolean) -> Unit,
                          active: Boolean = true, onOpenApi: () -> Unit = {}) {
    XPage(scrollBehavior, topInset = topInset, contentBottomPadding = contentBottomPadding) {
        item(key = "ai_usage") { AiUsageCards(active) }
        val aiFeatures = features.filter { it.kind == FeatureKind.AI }
        if (aiFeatures.isNotEmpty()) group(title = "AI") {
            aiFeatures.forEach { feature -> FeatureRow(feature, onOpen = onOpen, onToggle = onToggle) }
            XArrowRow("AI 接口", "对话模型的地址、密钥与 User-Agent", icon = XIcons.Settings, onClick = onOpenSettings)
        }
        group(title = "接口") {
            val api = features.firstOrNull { it.kind == FeatureKind.API }
            if (api != null) FeatureRow(api, onOpen = { onOpenApi() }, onToggle = onToggle)
            else XArrowRow("接口", "地址、参数与密钥，返回内容自动解析", icon = XIcons.Link, onClick = onOpenApi)
        }
        val scheduledFeatures = features.filter { it.kind == FeatureKind.SCHEDULED_SEND }
        if (scheduledFeatures.isNotEmpty()) group(title = "定时") {
            scheduledFeatures.forEach { feature -> FeatureRow(feature, onOpen = onOpen, onToggle = onToggle) }
        }
    }
}

@Composable
internal fun AiFeatureScreen(
        feature: FeatureUi, scrollBehavior: ScrollBehavior, topInset: Dp, contentBottomPadding: Dp,
        onToggle: (Boolean) -> Unit, onBack: () -> Unit
) {
    val context = LocalContext.current
    val store = remember(context) { AiStore(context) }
    val service = AiRuntime.current
    val owner = SelfAccount.wxid(context)
    val reply = feature.id == WeChatFeatures.AI_REPLY.id
    var enabled by remember(owner, feature.id) { mutableStateOf(feature.enabled) }
    var recipients by remember(owner) { mutableStateOf(store.contacts(owner)) }
    var prompt by remember(owner, feature.id) { mutableStateOf(if (reply) store.prompt() else store.summaryPrompt()) }
    var contextCount by remember(owner) { mutableStateOf(store.replyContext()) }
    var options by remember(owner) { mutableStateOf(store.replyPreferences()) }
    var conversations by remember(owner) { mutableStateOf(emptyList<AiConversation>()) }
    var loaded by remember(owner) { mutableStateOf(false) }
    var status by remember(owner) { mutableStateOf("") }
    var states by remember(owner) { mutableStateOf(emptyMap<String, AiReplyStatus>()) }
    val dialogs = remember(owner, feature.id) { XUiDialogs() }
    val operation = remember(owner, feature.id) { AiUiOperation() }
    fun load() {
        if (service == null) { status = "请在微信中打开设置，加载 AI 通道后重试"; return }
        operation.start("正在读取会话", { callback -> service.conversations(reply, callback) }) { result ->
            result.onSuccess { values ->
                conversations = values; loaded = true
                if (reply) recipients = recipients.intersect(values.filter { it.canAutoReply }.map { it.id }.toSet())
                status = ""
            }.onFailure { status = ""; XToast.show(context, it.message ?: "读取失败") }
        }
    }
    DisposableEffect(service, owner, feature.id) {
        if (reply) load()
        val observer = if (reply) service?.observeReplies(owner) { states = it } else null
        onDispose { operation.cancel(); observer?.cancel() }
    }
    XPage(scrollBehavior, topInset = topInset, contentBottomPadding = contentBottomPadding, bottomBar = {
        XBottomBar("保存设置", enabled = !operation.busy, onPrimary = {
            operation.run("正在保存", block = {
                check(owner.isNotBlank() && owner == SelfAccount.wxid(context)) { "当前登录账号已变化" }
                if (reply) {
                    check(loaded || recipients.isEmpty()) { "请先读取回复对象" }
                    store.saveReply(owner, recipients, prompt, contextCount, options)
                } else store.saveSummaryPrompt(prompt)
                AiRuntime.cancelAll()
            }) { response ->
                response.onSuccess { if (enabled != feature.enabled) onToggle(enabled); onBack() }
                        .onFailure { XToast.show(context, it.message ?: "保存失败") }
            }
        })
    }) {
        unavailableNotice(feature, "所需接口尚未就绪")
        group(title = "开关") {
            XSwitchRow(feature.title, feature.summary, icon = feature.listIcon(), checked = enabled,
                    enabled = feature.switchEnabled && !operation.busy, onCheckedChange = { enabled = it })
        }
        if (reply) {
            group(title = "回复设置") {
                XArrowRow("回复对象", "已选 ${recipients.size} 个好友或群聊", icon = XIcons.Members,
                        enabled = enabled && loaded && !operation.busy, onClick = {
                    dialogs.recipients(conversations.filter { it.canAutoReply }.map { it.choice() }, recipients) { selected ->
                        recipients = selected
                    }
                })
                XSwitchRow("合并连续文字", "1.5 秒内最多 4 条文字合并回复", icon = XIcons.Messages,
                        checked = options.combine, enabled = enabled && !operation.busy,
                        onCheckedChange = { options = options.copy(combine = it) })
                XArrowRow("自定义提示词", prompt.replace('\n', ' ').take(48).ifBlank { "使用默认提示词" },
                        icon = XIcons.Notes, enabled = enabled && !operation.busy, onClick = {
                    dialogs.edit("自定义提示词", prompt, hint = AiText.DEFAULT_REPLY_PROMPT, multiline = true,
                            description = "留空使用默认提示词，返回页面后保存生效。") { text ->
                        prompt = text.trim().takeIf { it != AiText.DEFAULT_REPLY_PROMPT }.orEmpty()
                    }
                })
                XSwitchRow("调用通用 API", "允许调用已授权的通用接口", icon = XIcons.Settings,
                        checked = options.apiTools, enabled = enabled && !operation.busy, onCheckedChange = { options = options.copy(apiTools = it) })
                XArrowRow("清空上下文", "清除当前账号的全部回复上下文", icon = XIcons.Delete,
                        enabled = enabled && !operation.busy && service != null) {
                    operation.start("正在清空上下文", { callback -> requireNotNull(service).clearReplyContext(owner, null, callback) }) { response ->
                        XToast.show(context, response.fold({ "已清空回复上下文" }, { it.message ?: "上下文清空失败" }))
                    }
                }
            }
            group(title = "回复上限 · 每条回复") {
                val limits = options.limits
                XDropdownRow("上下文条数", summary = "从最近的消息中筛选相关背景", icon = XIcons.Messages,
                        items = remember { AiStore.REPLY_CONTEXT_OPTIONS.map { "$it 条" } },
                        selectedIndex = AiStore.REPLY_CONTEXT_OPTIONS.indexOf(contextCount).coerceAtLeast(0),
                        enabled = enabled && !operation.busy) { contextCount = AiStore.REPLY_CONTEXT_OPTIONS[it] }
                ToolLimitRow("调用轮数", "模型与工具往返最多几轮", 2..12, limits.rounds, enabled && !operation.busy) {
                    options = options.copy(limits = limits.copy(rounds = it))
                }
                ToolLimitRow("调用总次数", "所有工具调用合计次数", 1..24, limits.calls, enabled && !operation.busy) {
                    options = options.copy(limits = limits.copy(calls = it))
                }
                ToolLimitRow("媒体生成次数", "图片、语音、视频生成次数", 1..3, limits.media, enabled && !operation.busy) {
                    options = options.copy(limits = limits.copy(media = it))
                }
            }
            group(title = "运行状态") {
                XArrowRow("最近失败", "当前账号本次运行的最近 20 次失败", icon = XIcons.Warning) {
                    val entries = service?.recentReplyFailures(owner).orEmpty()
                    dialogs.information("最近失败", entries.joinToString("\n").ifEmpty { "暂无失败记录" },
                            copyable = entries.isNotEmpty())
                }
                XArrowRow("回复状态", "查看所选会话的处理状态", icon = XIcons.Diagnostics, onClick = {
                    dialogs.information("回复状态", states.entries.filter { it.key in recipients }.sortedByDescending { it.value.at }.joinToString("\n") {
                        "${conversations.firstOrNull { row -> row.id == it.key }?.name ?: it.key}：${replyStatusText(it.value)}"
                    }.ifBlank { "所选会话正在等待新消息" })
                })
            }
        }
        if (!reply) {
            group(title = "总结设置") {
                XArrowRow("总结要求", prompt.replace('\n', ' ').take(48).ifBlank { "使用默认总结要求" },
                        icon = XIcons.Notes, enabled = enabled && !operation.busy, onClick = {
                    dialogs.edit("总结要求", prompt, hint = AiText.DEFAULT_SUMMARY_PROMPT, multiline = true,
                            description = "留空使用默认要求，返回页面后保存生效。请保留【核心摘要】等四个段标题，缺少对应段落的卡片会显示「本时段没有这一项」。") { text ->
                        prompt = text.trim().takeIf { it != AiText.DEFAULT_SUMMARY_PROMPT }.orEmpty()
                    }
                })
                XArrowRow("清空总结记忆", "清除全部会话的自定义总结记忆与统计", icon = XIcons.Delete,
                        enabled = !operation.busy, onClick = {
                    operation.run("正在清空总结记忆", block = { com.x.ai.AiCustomSummaryStore(context).clear() }) { response ->
                        XToast.show(context, response.fold({ "已清空自定义总结记忆" }, { it.message ?: "清空失败" }))
                    }
                })
            }
        }
        if (reply && !operation.busy && !loaded) group {
            XArrowRow("重新读取回复对象", status.ifBlank { "读取会话列表" }, icon = XIcons.Refresh, onClick = ::load)
        }
        group {
            XHelpContent(when {
                    reply -> "处理当前登录并开启自动回复之后的新文字、图片、可读引用与链接，群聊识别系统 @我与手打或复制的 @本人昵称触发。暂不识别收到的语音和视频。默认按顺序逐条回复，可开启连续文字合并，本人手动回复、切号或关闭功能会取消未完成任务。\n\n联网由模型服务按需处理，是否支持取决于接口和模型。Responses 默认提供原生搜索选项，Chat 使用服务自带的联网能力。两者都可读取指定网页。默认每条回复最多 8 轮、12 次工具调用、2 次媒体生成，上下文条数与以上上限可在“回复上限”中调整。每条回复最多附带 4 个媒体文件；默认发送微信纯文本，明确要求 Markdown 或代码块时保留格式。图片、语音、视频生成模型在“AI 接口”的能力路由里配置，语音模型可不指定由服务选择默认语音，通用接口需分别允许 AI 调用。已授权接口超过 4 个时优先展示相关项，模型可按需展开其余接口，展开计入工具调用次数。密钥与固定参数由本地填入接口请求。\n\n服务明确拒绝原生搜索时保留其他工具和图片继续请求。默认只发送媒体，明确要求附带歌词、介绍等内容时可同时发送文字；语音只合成用户指定朗读的原文。通用接口返回的音频仍可转换为微信语音，单条最长60秒；视频与文件可保存在本地。回复前会从最近的消息里筛选相关背景。短期记忆按账号、会话和群成员分开，追问时可参考最近 20 分钟内最多 3 轮文字问答。记忆只存在进程内，清空上下文时一并清除，不删除微信聊天。"
                    else -> "长按当前聊天“＋”打开「模块助手」。\n\n「智能」页包含聊天总结、调用 API、定时发送和自动回复，右侧开关就是各功能的总开关；「设置」页顶部固定模块设置与自定义开关，自选的功能开关排在同一个列表里，超过四行时在列表内滚动。\n\n聊天总结可选「AI 总结」或「本地统计」：AI 总结先选文字或图片，再选今天、昨天、最近1小时、24小时、7天或自定义时间，按「总结要求」生成总结，默认输出图片；也可在下方填写「自定义总结」，AI 按所选时间范围直接回答，输出纯文字，不套图文模板。同一会话会增量读取聊天记录并记住最近 5 次自定义总结统计，30 天过期，可在「清空总结记忆」清除。本地统计只在本机统计所选时段的消息数量、类型分布、发言时段与活跃发言者，不调用 AI，也不需要配置模型。\n\n总结文字、引用、链接、文件和小程序卡片中的文字；图片、视频、语音、表情等媒体只统计数量。文字与图片在结果内切换，可复制、保存或发送。每次生成独立读取所选时段，关闭弹窗释放本次结果，微信聊天记录保留。"
                }, summary = if (reply) "触发规则与用量" else "长按聊天“＋”快速打开")
        }
        featureFooter(feature)
    }
    dialogs.Render()
}

internal fun AiConversation.choice(): XChoiceOverlay.Choice = XChoiceOverlay.Choice(id, name,
        if (name == id) (if (group) "群聊" else "好友") else id, if (group) "群聊" else "好友")

@Composable
private fun ToolLimitRow(title: String, summary: String, range: IntRange, value: Int, enabled: Boolean, change: (Int) -> Unit) {
    XDropdownRow(title, summary = summary, icon = XIcons.Tune, items = remember(range) { range.map(Int::toString) },
            selectedIndex = value - range.first, enabled = enabled) { change(it + range.first) }
}
