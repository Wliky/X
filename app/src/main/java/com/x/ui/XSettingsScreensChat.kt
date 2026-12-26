package com.x.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.text.input.KeyboardType
import com.x.config.XConfig
import com.x.config.XSettings
import com.x.feature.wechat.WeChatFeatures
import com.x.ui.components.XDropdownRow
import com.x.ui.components.XPage
import com.x.ui.components.XSwitchRow
import com.x.ui.components.XTemplateVariable
import com.x.ui.components.XTextFieldRow
import com.x.ui.components.XVariableTextFieldRow
import com.x.ui.components.group
import com.x.ui.components.millisecondInputTransformation
import com.x.ui.components.millisecondsHint
import top.yukonga.miuix.kmp.basic.ScrollBehavior

private val antiRevokeVariables = listOf(
        XTemplateVariable("{name}", "撤回者"),
        XTemplateVariable("{content}", "文字内容"),
        XTemplateVariable("{sendTime}", "发送时间"),
        XTemplateVariable("{recallTime}", "撤回时间")
)

@Composable
internal fun AntiRevokeDetailScreen(
        feature: FeatureUi,
        chat: ChatUi,
        onToggleFeature: (String, Boolean) -> Unit,
        onUpdateText: (String, String) -> Unit,
        onUpdateFlag: (String, Boolean) -> Unit,
        scrollBehavior: ScrollBehavior,
        topInset: Dp,
        contentBottomPadding: Dp,
        onBack: () -> Unit
) {
    val available = feature.switchEnabled
    val hasSelfRecallOptions = feature.id == WeChatFeatures.ANTI_REVOKE.id
    var antiRevoke by rememberSaveable { mutableStateOf(chat.antiRevokeEnabled) }
    var noticeEnabled by rememberSaveable { mutableStateOf(chat.noticeEnabled) }
    var selfCustomNotice by rememberSaveable { mutableStateOf(chat.selfCustomNoticeEnabled) }
    var showNativeNotice by rememberSaveable { mutableStateOf(chat.showNativeNoticeEnabled) }
    var noticeText by rememberSaveable { mutableStateOf(chat.noticeText) }
    var timeFormat by rememberSaveable { mutableStateOf(chat.noticeTimeFormat) }

    FeatureSettingsPage(scrollBehavior, topInset, contentBottomPadding, onBack, save = {
        if (antiRevoke != chat.antiRevokeEnabled) {
            onToggleFeature(feature.id, antiRevoke)
        }
        if (noticeEnabled != chat.noticeEnabled) {
            onUpdateFlag(XSettings.KEY_ANTI_REVOKE_NOTICE, noticeEnabled)
        }
        if (hasSelfRecallOptions &&
                selfCustomNotice != chat.selfCustomNoticeEnabled) {
            onUpdateFlag(
                    XSettings.KEY_ANTI_REVOKE_SELF_CUSTOM_NOTICE,
                    selfCustomNotice
            )
        }
        if (hasSelfRecallOptions &&
                showNativeNotice != chat.showNativeNoticeEnabled) {
            onUpdateFlag(
                    XSettings.KEY_ANTI_REVOKE_SHOW_NATIVE_NOTICE,
                    showNativeNotice
            )
        }
        if (noticeText != chat.noticeText) {
            onUpdateText(XSettings.KEY_ANTI_REVOKE_NOTICE_TEXT, noticeText)
        }
        if (timeFormat != chat.noticeTimeFormat) {
            onUpdateText(XSettings.KEY_ANTI_REVOKE_TIME_FORMAT, timeFormat)
        }
    }) {
        unavailableNotice(feature, "未找到拦截撤回接口。")
        group(title = "开关") {
            XSwitchRow(
                    title = "防撤回",
                    icon = feature.listIcon(),
                    summary = "撤回的消息不删除，包括自己发的",
                    checked = antiRevoke,
                    enabled = available,
                    onCheckedChange = { antiRevoke = it }
            )
        }
        group(title = "提示内容") {
            XSwitchRow(
                    title = "对方撤回提示",
                    icon = XIcons.Messages,
                    summary = "只控制提示，消息仍保留",
                    checked = noticeEnabled,
                    enabled = available && antiRevoke,
                    onCheckedChange = { noticeEnabled = it }
            )
            if (hasSelfRecallOptions) {
                val selfRecallMode = when {
                    !selfCustomNotice -> 0
                    showNativeNotice -> 2
                    else -> 1
                }
                XDropdownRow(
                        title = "自撤回提示",
                        icon = XIcons.Undo,
                        summary = when (selfRecallMode) {
                            0 -> "仅显示原生提示"
                            1 -> "仅显示自定义提示"
                            else -> "原生和自定义提示都显示"
                        },
                        items = listOf(
                                "仅显示原生提示",
                                "仅显示自定义提示",
                                "显示原生及自定义提示"
                        ),
                        selectedIndex = selfRecallMode,
                        enabled = available && antiRevoke,
                        onSelectedIndexChange = { index ->
                            when (index) {
                                0 -> {
                                    selfCustomNotice = false
                                    showNativeNotice = true
                                }
                                1 -> {
                                    selfCustomNotice = true
                                    showNativeNotice = false
                                }
                                2 -> {
                                    selfCustomNotice = true
                                    showNativeNotice = true
                                }
                            }
                        }
                )
            }
            XVariableTextFieldRow(
                    title = "提示文案",
                    icon = XIcons.Notes,
                    summary = "点击下方变量插入到光标位置",
                    value = noticeText,
                    variables = antiRevokeVariables,
                    placeholder = XSettings.DEFAULT_ANTI_REVOKE_NOTICE_TEXT,
                    enabled = available && antiRevoke && noticeEnabled,
                    onValueChange = { noticeText = it }
            )
            XTextFieldRow(
                    title = "时间格式",
                    icon = XIcons.Clock,
                    summary = "供发送时间与撤回时间两个变量使用",
                    value = timeFormat,
                    placeholder = XSettings.DEFAULT_ANTI_REVOKE_TIME_FORMAT,
                    enabled = available && antiRevoke && noticeEnabled,
                    onValueChange = { timeFormat = it }
            )
        }
        featureFooter(feature)
    }
}

@Composable
internal fun MessageTimeDetailScreen(
        feature: FeatureUi,
        chat: ChatUi,
        onToggleFeature: (String, Boolean) -> Unit,
        onUpdateText: (String, String) -> Unit,
        scrollBehavior: ScrollBehavior,
        topInset: Dp,
        contentBottomPadding: Dp,
        onBack: () -> Unit
) {
    val available = feature.switchEnabled
    var enabled by rememberSaveable { mutableStateOf(chat.messageTimeEnabled) }
    var position by rememberSaveable { mutableStateOf(if (chat.timePosition == "above") "above" else "below") }
    var pattern by rememberSaveable { mutableStateOf(chat.messageTimePattern) }
    var textColor by rememberSaveable { mutableStateOf(chat.messageTimeTextColor) }
    var textColorDark by rememberSaveable { mutableStateOf(chat.messageTimeTextColorDark) }
    var textSize by rememberSaveable { mutableStateOf(chat.messageTimeTextSize) }
    var marginH by rememberSaveable { mutableStateOf(chat.messageTimeMarginH) }
    var marginV by rememberSaveable { mutableStateOf(chat.messageTimeMarginV) }
    fun valid(key: String, value: String) = value.isBlank() || XSettings.messageTimeDimension(key, value) != null
    val layoutValid = valid(XSettings.KEY_MESSAGE_TIME_TEXT_SIZE, textSize) &&
            valid(XSettings.KEY_MESSAGE_TIME_MARGIN_H, marginH) && valid(XSettings.KEY_MESSAGE_TIME_MARGIN_V, marginV)

    fun save() {
        if (enabled != chat.messageTimeEnabled) {
            onToggleFeature(feature.id, enabled)
        }
        if (position != (if (chat.timePosition == "above") "above" else "below")) {
            onUpdateText(XSettings.KEY_TIME_POSITION, position)
        }
        if (pattern != chat.messageTimePattern) {
            onUpdateText(XSettings.KEY_MESSAGE_TIME_PATTERN, pattern)
        }
        if (textColor != chat.messageTimeTextColor) {
            onUpdateText(XSettings.KEY_MESSAGE_TIME_TEXT_COLOR, textColor)
        }
        if (textColorDark != chat.messageTimeTextColorDark) {
            onUpdateText(XSettings.KEY_MESSAGE_TIME_TEXT_COLOR_DARK, textColorDark)
        }
        if (layoutValid && textSize != chat.messageTimeTextSize) {
            onUpdateText(XSettings.KEY_MESSAGE_TIME_TEXT_SIZE, textSize)
        }
        if (layoutValid && marginH != chat.messageTimeMarginH) {
            onUpdateText(XSettings.KEY_MESSAGE_TIME_MARGIN_H, marginH)
        }
        if (layoutValid && marginV != chat.messageTimeMarginV) {
            onUpdateText(XSettings.KEY_MESSAGE_TIME_MARGIN_V, marginV)
        }
    }

    FeatureSettingsPage(scrollBehavior, topInset, contentBottomPadding, onBack, canSave = !enabled || layoutValid, save = ::save) {
        unavailableNotice(feature, "未找到消息时间插入位置。")
        group(title = "开关") {
            XSwitchRow(
                    title = feature.title,
                    icon = feature.listIcon(),
                    summary = "随头像显示自定义时间",
                    checked = enabled,
                    enabled = available,
                    onCheckedChange = { enabled = it }
            )
        }
        group(title = "位置与格式") {
            XDropdownRow(
                    title = "显示位置",
                    icon = XIcons.VerticalSpacing,
                    items = listOf("头像上方", "头像下方"),
                    selectedIndex = if (position == "above") 0 else 1,
                    enabled = available && enabled,
                    onSelectedIndexChange = { position = if (it == 0) "above" else "below" }
            )
            XTextFieldRow(
                    title = "格式",
                    icon = XIcons.Clock,
                    summary = "例如 HH:mm:ss",
                    value = pattern,
                    placeholder = XSettings.DEFAULT_MESSAGE_TIME_PATTERN,
                    enabled = available && enabled,
                    onValueChange = { pattern = it }
            )
        }
        group(title = "颜色") {
            XTextFieldRow(
                    title = "浅色模式文字颜色",
                    icon = XIcons.Sun,
                    summary = "使用 #RRGGBB 或 #AARRGGBB 格式",
                    value = textColor,
                    placeholder = XSettings.DEFAULT_MESSAGE_TIME_TEXT_COLOR,
                    enabled = available && enabled,
                    onValueChange = { textColor = it }
            )
            XTextFieldRow(
                    title = "深色模式文字颜色",
                    icon = XIcons.Moon,
                    summary = "使用 #RRGGBB 或 #AARRGGBB 格式",
                    value = textColorDark,
                    placeholder = XSettings.DEFAULT_MESSAGE_TIME_TEXT_COLOR_DARK,
                    enabled = available && enabled,
                    onValueChange = { textColorDark = it }
            )
        }
        group(title = "排版") {
            XTextFieldRow(
                    title = "字号",
                    icon = XIcons.TextSize,
                    summary = "单位为 sp",
                    supportingText = { if (valid(XSettings.KEY_MESSAGE_TIME_TEXT_SIZE, it)) null else "请输入 1～100 或留空" },
                    keyboardType = KeyboardType.Decimal,
                    value = textSize,
                    placeholder = XSettings.DEFAULT_MESSAGE_TIME_TEXT_SIZE.toInt().toString(),
                    enabled = available && enabled,
                    onValueChange = { textSize = it }
            )
            XTextFieldRow(
                    title = "水平间距",
                    icon = XIcons.HorizontalSpacing,
                    summary = "单位为 dp，左右同时生效",
                    supportingText = { if (valid(XSettings.KEY_MESSAGE_TIME_MARGIN_H, it)) null else "请输入 0～500 或留空" },
                    keyboardType = KeyboardType.Decimal,
                    value = marginH,
                    placeholder = XSettings.DEFAULT_MESSAGE_TIME_MARGIN_H.toInt().toString(),
                    enabled = available && enabled,
                    onValueChange = { marginH = it }
            )
            XTextFieldRow(
                    title = "垂直间距",
                    icon = XIcons.VerticalSpacing,
                    summary = "单位为 dp",
                    supportingText = { if (valid(XSettings.KEY_MESSAGE_TIME_MARGIN_V, it)) null else "请输入 0～500 或留空" },
                    keyboardType = KeyboardType.Decimal,
                    value = marginV,
                    placeholder = XSettings.DEFAULT_MESSAGE_TIME_MARGIN_V.toInt().toString(),
                    enabled = available && enabled,
                    onValueChange = { marginV = it }
            )
        }
        featureFooter(feature)
    }
}

@Composable
internal fun EditMessageDetailScreen(
        chat: ChatUi,
        feature: FeatureUi,
        onToggleFeature: (String, Boolean) -> Unit,
        onUpdateFlag: (String, Boolean) -> Unit,
        scrollBehavior: ScrollBehavior,
        topInset: Dp,
        contentBottomPadding: Dp
) {
    val available = feature.switchEnabled
    val master = feature.enabled
    XPage(scrollBehavior, topInset = topInset, contentBottomPadding = contentBottomPadding) {
        unavailableNotice(feature, "未找到消息修改接口。")
        group(title = "开关") {
            XSwitchRow(
                    title = "修改消息",
                    summary = feature.listSummary(),
                    icon = feature.listIcon(),
                    checked = master,
                    enabled = available,
                    onCheckedChange = { onToggleFeature(feature.id, it) }
            )
        }
        group(title = "时间显示") {
            XSwitchRow(
                    title = "修改原生时间",
                    summary = "长按改原生时间显示，可还原",
                    icon = XIcons.Clock,
                    checked = chat.editMessageTimeEnabled,
                    enabled = available && master,
                    onCheckedChange = { onUpdateFlag(XConfig.KEY_EDIT_MESSAGE_TIME, it) }
            )
        }
        featureFooter(feature)
    }
}

@Composable
internal fun RepeatMessageDetailScreen(
        chat: ChatUi,
        feature: FeatureUi,
        onToggleFeature: (String, Boolean) -> Unit,
        onUpdateFlag: (String, Boolean) -> Unit,
        scrollBehavior: ScrollBehavior,
        topInset: Dp,
        contentBottomPadding: Dp
) {
    val enabled = feature.switchEnabled && feature.enabled
    XPage(scrollBehavior, topInset = topInset, contentBottomPadding = contentBottomPadding) {
        unavailableNotice(feature, "未找到聊天消息或长按菜单。")
        group(title = "开关") {
            XSwitchRow(feature.title, "开启后，长按消息可选择「复读」", feature.listIcon(),
                    feature.enabled, feature.switchEnabled) { onToggleFeature(feature.id, it) }
        }
        group(title = "滑动手势") {
            XSwitchRow("左滑引用", "向左滑动消息，松手后在输入框引用", XIcons.Messages,
                    chat.swipeQuote, enabled) { onUpdateFlag(XSettings.KEY_SWIPE_QUOTE, it) }
            XSwitchRow("右滑复读", "右滑消息直接发送到当前会话", XIcons.Repeat,
                    chat.swipeRepeat, enabled) { onUpdateFlag(XSettings.KEY_SWIPE_REPEAT, it) }
        }
        featureFooter(feature)
    }
}

@Composable
internal fun VoiceForwardDetailScreen(
        chat: ChatUi,
        feature: FeatureUi,
        onToggleFeature: (String, Boolean) -> Unit,
        onUpdateFlag: (String, Boolean) -> Unit,
        scrollBehavior: ScrollBehavior,
        topInset: Dp,
        contentBottomPadding: Dp
) {
    val available = feature.switchEnabled
    val master = feature.enabled
    XPage(scrollBehavior, topInset = topInset, contentBottomPadding = contentBottomPadding) {
        unavailableNotice(feature, "未找到语音长按菜单。")
        group(title = "开关") {
            XSwitchRow(
                    title = feature.title,
                    summary = "聊天与收藏语音的转发保存入口",
                    icon = feature.listIcon(),
                    checked = master,
                    enabled = available,
                    onCheckedChange = { onToggleFeature(feature.id, it) }
            )
        }
        group(title = "聊天语音") {
            XSwitchRow(
                    title = "聊天语音转发",
                    icon = XIcons.Forward,
                    summary = "长按聊天语音时显示「转发」入口",
                    checked = chat.chatVoiceForwardEnabled,
                    enabled = available && master,
                    onCheckedChange = {
                        onUpdateFlag(XSettings.KEY_CHAT_VOICE_FORWARD, it)
                    }
            )
            XSwitchRow(
                    title = "聊天语音保存",
                    icon = XIcons.Download,
                    summary = "长按聊天语音保存为 MP3",
                    checked = chat.chatVoiceSaveEnabled,
                    enabled = available && master,
                    onCheckedChange = {
                        onUpdateFlag(XSettings.KEY_CHAT_VOICE_SAVE, it)
                    }
            )
        }
        group(title = "收藏语音") {
            XSwitchRow(
                    title = "收藏语音转发",
                    icon = XIcons.Forward,
                    summary = "长按收藏语音选好友转发",
                    checked = chat.favoriteVoiceForwardEnabled,
                    enabled = available && master,
                    onCheckedChange = {
                        onUpdateFlag(XSettings.KEY_FAVORITE_VOICE_FORWARD, it)
                    }
            )
            XSwitchRow(
                    title = "收藏语音保存",
                    icon = XIcons.Download,
                    summary = "长按收藏语音保存为 MP3",
                    checked = chat.favoriteVoiceSaveEnabled,
                    enabled = available && master,
                    onCheckedChange = {
                        onUpdateFlag(XSettings.KEY_FAVORITE_VOICE_SAVE, it)
                    }
            )
        }
        featureFooter(feature)
    }
}

@Composable
internal fun FakeVoiceDurationDetailScreen(
        chat: ChatUi,
        feature: FeatureUi,
        onToggleFeature: (String, Boolean) -> Unit,
        onUpdateText: (String, String) -> Unit,
        onUpdateFlag: (String, Boolean) -> Unit,
        scrollBehavior: ScrollBehavior,
        topInset: Dp,
        contentBottomPadding: Dp,
        onBack: () -> Unit
) {
    val available = feature.switchEnabled
    var enabled by rememberSaveable { mutableStateOf(feature.enabled) }
    var duration by rememberSaveable { mutableStateOf(chat.fakeVoiceDurationMs) }
    var applyForward by rememberSaveable { mutableStateOf(chat.fakeVoiceDurationApplyForward) }
    val durationValid = duration.isBlank() || duration.toIntOrNull()?.let {
        it in XSettings.MIN_FAKE_VOICE_DURATION_MS..XSettings.MAX_FAKE_VOICE_DURATION_MS
    } == true

    fun save() {
        if (enabled != feature.enabled) {
            onToggleFeature(feature.id, enabled)
        }
        val normalized = duration.trim().let { raw ->
            if (raw.isEmpty()) {
                ""
            } else {
                raw.toIntOrNull()?.coerceIn(
                        XSettings.MIN_FAKE_VOICE_DURATION_MS,
                        XSettings.MAX_FAKE_VOICE_DURATION_MS
                )?.toString() ?: XSettings.DEFAULT_FAKE_VOICE_DURATION_MS.toString()
            }
        }
        if (normalized != chat.fakeVoiceDurationMs) {
            onUpdateText(XSettings.KEY_FAKE_VOICE_DURATION_MS, normalized)
        }
        if (applyForward != chat.fakeVoiceDurationApplyForward) {
            onUpdateFlag(XSettings.KEY_FAKE_VOICE_DURATION_APPLY_FORWARD, applyForward)
        }
    }

    FeatureSettingsPage(scrollBehavior, topInset, contentBottomPadding, onBack, canSave = durationValid, save = ::save) {
        unavailableNotice(feature, "未找到录音时长设置位置。")
        group(title = "开关") {
            XSwitchRow(
                    title = "伪造语音时长",
                    icon = feature.listIcon(),
                    summary = "只改气泡显示的时长，录音内容不变",
                    checked = enabled,
                    enabled = available,
                    onCheckedChange = { enabled = it }
            )
        }
        group(title = "生效范围") {
            XSwitchRow(
                    title = "复读和转发使用此时长",
                    icon = XIcons.Forward,
                    summary = if (enabled) {
                        "复读和转发同样显示该时长"
                    } else {
                        "先打开上方「伪造语音时长」开关"
                    },
                    checked = applyForward,
                    enabled = available && enabled,
                    onCheckedChange = { applyForward = it }
            )
        }
        group(title = "时长") {
            XTextFieldRow(
                    title = "时长（毫秒）",
                    icon = feature.listIcon(),
                    summary = "1000～60000 毫秒，即 1～60 秒",
                    keyboardType = KeyboardType.Number,
                    inputTransformation = millisecondInputTransformation,
                    supportingText = { value ->
                        when {
                            value.isBlank() -> "默认：${millisecondsHint(XSettings.DEFAULT_FAKE_VOICE_DURATION_MS.toString())}"
                            !durationValid -> "请输入 1～60 秒"
                            else -> millisecondsHint(value)
                        }
                    },
                    value = duration,
                    placeholder = XSettings.DEFAULT_FAKE_VOICE_DURATION_MS.toString(),
                    enabled = available && enabled,
                    onValueChange = { duration = it }
            )
        }
        featureFooter(feature)
    }
}

@Composable
internal fun AutoOriginalImageDetailScreen(
        chat: ChatUi,
        feature: FeatureUi,
        onToggleFeature: (String, Boolean) -> Unit,
        onUpdateFlag: (String, Boolean) -> Unit,
        scrollBehavior: ScrollBehavior,
        topInset: Dp,
        contentBottomPadding: Dp,
        onBack: () -> Unit
) {
    val available = feature.switchEnabled
    var enabled by rememberSaveable { mutableStateOf(feature.enabled) }
    var send by rememberSaveable { mutableStateOf(chat.autoOriginalSend) }
    var live by rememberSaveable { mutableStateOf(chat.autoOriginalLive) }
    var view by rememberSaveable { mutableStateOf(chat.autoOriginalView) }

    fun save() {
        if (enabled != feature.enabled) {
            onToggleFeature(feature.id, enabled)
        }
        if (send != chat.autoOriginalSend) {
            onUpdateFlag(XSettings.KEY_AUTO_ORIGINAL_SEND, send)
        }
        if (live != chat.autoOriginalLive) {
            onUpdateFlag(XSettings.KEY_AUTO_ORIGINAL_LIVE, live)
        }
        if (view != chat.autoOriginalView) {
            onUpdateFlag(XSettings.KEY_AUTO_ORIGINAL_VIEW, view)
        }
    }

    FeatureSettingsPage(scrollBehavior, topInset, contentBottomPadding, onBack, save = ::save) {
        unavailableNotice(feature, "未找到相册或大图页面入口。")
        group(title = "开关") {
            XSwitchRow(
                    title = "自动原图",
                    icon = feature.listIcon(),
                    summary = "发送图片与查看大图都按原图处理",
                    checked = enabled,
                    enabled = available,
                    onCheckedChange = { enabled = it }
            )
        }
        group(title = "发送") {
            XSwitchRow(
                    title = "发送时自动勾选原图",
                    icon = XIcons.Send,
                    summary = if (enabled) "从聊天相册发图时默认勾上原图" else "先打开上方「自动原图」开关",
                    checked = send,
                    enabled = available && enabled,
                    onCheckedChange = { send = it }
            )
            XSwitchRow(
                    title = "发送时自动勾选实况",
                    icon = XIcons.Video,
                    summary = if (enabled) "从聊天相册发图时默认勾上实况照片" else "先打开上方「自动原图」开关",
                    checked = live,
                    enabled = available && enabled,
                    onCheckedChange = { live = it }
            )
        }
        group(title = "查看") {
            XSwitchRow(
                    title = "查看大图时自动查看原图",
                    icon = XIcons.Show,
                    summary = if (enabled) "进聊天大图自动点一次原图按钮" else "先打开上方「自动原图」开关",
                    checked = view,
                    enabled = available && enabled,
                    onCheckedChange = { view = it }
            )
        }
        featureFooter(feature)
    }
}

@Composable
internal fun SecMsgDetailScreen(
        chat: ChatUi,
        feature: FeatureUi,
        onToggleFeature: (String, Boolean) -> Unit,
        onUpdateFlag: (String, Boolean) -> Unit,
        scrollBehavior: ScrollBehavior,
        topInset: Dp,
        contentBottomPadding: Dp
) {
    val available = feature.switchEnabled
    val master = feature.enabled
    XPage(scrollBehavior, topInset = topInset, contentBottomPadding = contentBottomPadding) {
        unavailableNotice(feature, "未找到安全消息相关接口。")
        group(title = "开关") {
            XSwitchRow(
                    title = "安全消息",
                    icon = feature.listIcon(),
                    summary = "发送与反安全消息总开关",
                    checked = master,
                    enabled = available,
                    onCheckedChange = { onToggleFeature(feature.id, it) }
            )
        }
        group(title = "子开关") {
            XSwitchRow(
                    title = "发送安全消息",
                    icon = XIcons.Send,
                    summary = "发送文本自动带安全标记",
                    checked = chat.secMsgSendEnabled,
                    enabled = available && master,
                    onCheckedChange = { onUpdateFlag(XSettings.KEY_SEC_MSG_SEND, it) }
            )
            XSwitchRow(
                    title = "反安全消息",
                    icon = XIcons.Shield,
                    summary = "本机长按显示完整菜单",
                    checked = chat.secMsgAntiEnabled,
                    enabled = available && master,
                    onCheckedChange = { onUpdateFlag(XSettings.KEY_SEC_MSG_ANTI, it) }
            )
        }
        featureFooter(feature)
    }
}
