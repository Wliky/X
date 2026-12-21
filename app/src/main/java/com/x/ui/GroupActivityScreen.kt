package com.x.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import com.x.ai.AiConversation
import com.x.ai.AiRuntime
import com.x.config.XSettings
import com.x.core.XToast
import com.x.feature.wechat.GroupActivityPolicy
import com.x.feature.wechat.GroupNotice
import com.x.feature.wechat.GroupSendStyle
import com.x.host.SelfAccount
import com.x.ui.components.XArrowRow
import com.x.ui.components.XBottomBar
import com.x.ui.components.XDropdownRow
import com.x.ui.components.XExpandRow
import com.x.ui.components.XPage
import com.x.ui.components.XSwitchRow
import com.x.ui.components.XTemplateVariable
import com.x.ui.components.XTextRow
import com.x.ui.components.XVariableTextFieldRow
import com.x.ui.components.group
import top.yukonga.miuix.kmp.basic.ScrollBehavior

@Composable
internal fun GroupActivityScreen(
        chat: ChatUi, feature: FeatureUi, onToggle: (String, Boolean) -> Unit,
        onText: (String, String) -> Unit, scroll: ScrollBehavior, top: Dp, bottom: Dp, onBack: () -> Unit
) {
    val context = LocalContext.current
    val owner = SelfAccount.wxid(context)
    val service = AiRuntime.current
    var enabled by remember(owner) { mutableStateOf(feature.enabled) }
    var policy by remember(owner) { mutableStateOf(GroupActivityPolicy.read(chat.groupActivity, owner)) }
    var groups by remember(owner) { mutableStateOf<List<AiConversation>?>(null) }
    val dialogs = remember(owner) { XUiDialogs() }
    val operation = remember(owner) { AiUiOperation() }
    DisposableEffect(operation) { onDispose { operation.cancel() } }
    val available = feature.switchEnabled
    val controls = available && enabled
    fun choose(title: String, selected: Set<String>, apply: (Set<String>) -> Unit) {
        fun open(items: List<AiConversation>) {
            dialogs.chooseContacts(title, items, selected, done = apply)
        }
        groups?.let { open(it); return }
        if (service == null) {
            XToast.show(context, "通讯录服务暂不可用")
            if (selected.isNotEmpty()) open(emptyList())
            return
        }
        operation.start("正在读取群聊", { done -> service.conversations(callback = done, groupsOnly = true) }) { result ->
            if (SelfAccount.wxid(context) != owner) return@start
            result.onSuccess { rooms ->
                groups = rooms
                open(rooms)
            }.onFailure {
                XToast.show(context, "群聊读取失败，请重试")
                if (selected.isNotEmpty()) open(emptyList())
            }
        }
    }
    fun summary(rooms: Set<String>, empty: String) = if (rooms.isEmpty()) empty else "已选 ${rooms.size} 个群聊"
    fun save() {
        if (owner.isBlank() || owner != SelfAccount.wxid(context)) {
            XToast.show(context, "当前登录账号已变化，请重新打开")
            return
        }
        val saved = runCatching { policy.save(chat.groupActivity, owner) }.getOrElse {
            XToast.show(context, it.message ?: "群聊设置保存失败")
            return
        }
        if (!enabled && feature.enabled) onToggle(feature.id, false)
        onText(XSettings.KEY_GROUP_ACTIVITY, saved)
        if (enabled && !feature.enabled) onToggle(feature.id, true)
        onBack()
    }
    XPage(scroll, topInset = top, contentBottomPadding = bottom, bottomBar = {
        XBottomBar("保存设置", enabled = !operation.busy, onPrimary = ::save)
    }) {
        unavailableNotice(feature, "当前微信版本无法读取群资料或插入本地提示。")
        group {
            XSwitchRow(
                    title = feature.title,
                    summary = feature.summary,
                    icon = feature.listIcon(),
                    checked = enabled,
                    enabled = available,
                    onCheckedChange = { enabled = it }
            )
        }
        group(title = "本机提示 · 仅自己可见") {
            XSwitchRow("系统插入提示", "退群和群昵称变化时自动插入群内提示",
                    XIcons.Notes, policy.local, controls) {
                policy = policy.copy(local = it)
            }
            XArrowRow("选择群聊", summary(policy.localRooms, "所有群聊"), icon = XIcons.Members,
                    enabled = controls && policy.local && !operation.busy) {
                choose("系统提示的群聊", policy.localRooms) { policy = policy.copy(localRooms = it) }
            }
        }
        group(title = "本人发送 · 群内可见") {
            val styles = GroupSendStyle.entries
            XSwitchRow("自动发送", "以本人账号发送群内可见消息",
                    XIcons.Send, policy.autoSend,
                    controls && (policy.autoSend || policy.sendStyle == GroupSendStyle.CARD ||
                            service?.textConstructor != null)) {
                policy = policy.copy(autoSend = it)
            }
            XDropdownRow("发送样式", summary = "本人发送的群内消息样式", icon = XIcons.Messages,
                    items = styles.map { it.title }, selectedIndex = styles.indexOf(policy.sendStyle).coerceAtLeast(0),
                    enabled = controls) {
                policy = policy.copy(sendStyle = styles[it])
            }
            XArrowRow("选择群聊", summary(policy.send, "未选择，不生效"), icon = XIcons.Members,
                    enabled = controls && policy.autoSend && !operation.busy) {
                choose("本人发送的群聊", policy.send) { policy = policy.copy(send = it) }
            }
            GroupNoticeEditor(
                    templates = policy.sendTemplates,
                    title = "文字模板",
                    icon = XIcons.Notes,
                    enabled = controls,
                    onChange = { templates -> policy = policy.copy(sendTemplates = templates) })
            GroupNoticeEditor(
                    templates = policy.cardTemplates,
                    subtitles = policy.cardSubtitles,
                    title = "卡片模板",
                    icon = XIcons.Messages,
                    enabled = controls,
                    onChange = { templates -> policy = policy.copy(cardTemplates = templates) },
                    onSubtitleChange = { subtitles -> policy = policy.copy(cardSubtitles = subtitles) })
            if (policy.sendStyle != GroupSendStyle.CARD && service?.textConstructor == null) XTextRow("文字发送接口暂不可用")
        }
        if (operation.busy) group { XTextRow(operation.label) }
        featureFooter(feature)
    }
    dialogs.Render()
}

/** 本人发送各事件分别保存模板，卡片包含标题与副标题。 */
@Composable
private fun GroupNoticeEditor(templates: Map<GroupNotice, String>, title: String,
                              icon: androidx.compose.ui.graphics.vector.ImageVector, enabled: Boolean,
                              subtitles: Map<GroupNotice, String>? = null,
                              onChange: (Map<GroupNotice, String>) -> Unit,
                              onSubtitleChange: ((Map<GroupNotice, String>) -> Unit)? = null) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    var index by rememberSaveable { mutableIntStateOf(0) }
    val events = GroupNotice.entries
    val event = events[index]
    val count = events.count { item ->
        templates[item].orEmpty().isNotBlank() || subtitles?.get(item).orEmpty().isNotBlank()
    }
    XExpandRow(title, if (count == 0) "使用默认文案" else "已自定义 $count 项", icon, expanded) {
        expanded = !expanded
    }
    if (!expanded) return
    XDropdownRow("提示事件", icon = XIcons.Notifications, items = events.map { it.title }, selectedIndex = index,
            enabled = enabled, onSelectedIndexChange = { index = it })
    key(event) {
        val variables = remember(event) { event.variables.map { (token, label) -> XTemplateVariable(token, label) } }
        if (subtitles == null) {
            XVariableTextFieldRow("提示文案", summary = "点击变量插入，留空使用默认文案",
                    value = templates[event].orEmpty(), variables = variables,
                    placeholder = event.defaultText, enabled = enabled) { text ->
                onChange(if (text.isEmpty()) templates - event else templates + (event to text))
            }
        } else {
            XVariableTextFieldRow("卡片标题", summary = "点击变量插入，留空使用默认标题",
                    value = templates[event].orEmpty(), variables = variables,
                    placeholder = event.cardTitle, enabled = enabled) { text ->
                onChange(if (text.isEmpty()) templates - event else templates + (event to text))
            }
            XVariableTextFieldRow("卡片副标题", summary = "点击变量插入，留空使用默认副标题",
                    value = subtitles[event].orEmpty(), variables = variables,
                    placeholder = event.cardSubtitle, enabled = enabled) { text ->
                onSubtitleChange?.invoke(if (text.isEmpty()) subtitles - event else subtitles + (event to text))
            }
        }
    }
    XTextRow("变量说明", if (event == GroupNotice.RENAME)
        "昵称为空时使用微信昵称。新昵称留空时使用微信昵称。"
        else "昵称为空时使用微信昵称。")
}
