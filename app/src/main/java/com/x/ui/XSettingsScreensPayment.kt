package com.x.ui

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import com.x.ai.AiConversation
import com.x.config.XSettings
import com.x.ai.AiRuntime
import com.x.core.XToast
import com.x.feature.wechat.PaymentKind
import com.x.feature.wechat.PaymentPolicy
import com.x.feature.wechat.WeChatFeatures
import com.x.host.SelfAccount
import com.x.ui.components.*
import top.yukonga.miuix.kmp.basic.ScrollBehavior

/** 钱包分组共用的名单、延迟及成功收款统计设置。 */
@Composable
internal fun PaymentFeatureDetailScreen(tools: ToolsUi, feature: FeatureUi,
        onToggleFeature: (String, Boolean) -> Unit, onUpdateText: (String, String) -> Unit,
        onUpdateFlag: (String, Boolean) -> Unit,
        scrollBehavior: ScrollBehavior, topInset: Dp, contentBottomPadding: Dp, onBack: () -> Unit) {
    val context = LocalContext.current
    val owner = SelfAccount.wxid(context)
    val red = feature.id == WeChatFeatures.AUTO_RED_PACKET.id
    val kind = if (red) PaymentKind.RED_PACKET else PaymentKind.TRANSFER
    val modes = listOf("不筛选", "白名单", "黑名单")
    var enabled by remember(owner, feature.id) { mutableStateOf(feature.enabled) }
    var grabSelf by remember(owner, feature.id) { mutableStateOf(tools.redPacketGrabSelf) }
    var mode by remember(owner, feature.id) { mutableStateOf(if (red) tools.redPacketFilterMode else tools.transferFilterMode) }
    var whitelist by remember(owner, feature.id) { mutableStateOf(PaymentPolicy.tokens(if (red) tools.redPacketWhitelist else tools.transferWhitelist)) }
    var blacklist by remember(owner, feature.id) { mutableStateOf(PaymentPolicy.tokens(if (red) tools.redPacketBlacklist else tools.transferBlacklist)) }
    var delay by remember(owner, feature.id) { mutableStateOf(if (red) tools.redPacketDelayMs else tools.transferDelayMs) }
    val delayValid = delay.isBlank() || delay.toIntOrNull()?.let { it in 0..XSettings.MAX_PAYMENT_DELAY_MS } == true
    var conversations by remember(owner) { mutableStateOf(emptyList<AiConversation>()) }
    var loaded by remember(owner) { mutableStateOf(false) }
    var loadError by remember(owner) { mutableStateOf("") }
    val totals = rememberPaymentTotals(owner, kind)
    val controlsEnabled = feature.switchEnabled && enabled

    val dialogs = remember(owner, feature.id) { XUiDialogs() }
    val operation = remember(owner, feature.id) { AiUiOperation() }
    fun loadContacts() {
        loadError = ""
        val service = AiRuntime.current
        if (service == null) {
            loadError = "通讯录服务暂不可用"
            return
        }
        operation.start("正在读取好友与群聊", { done -> service.conversations(true, done) }) { result ->
            result.onSuccess { conversations = it; loaded = true }
                    .onFailure { loadError = it.message ?: "通讯录读取失败" }
        }
    }
    DisposableEffect(operation, controlsEnabled, mode != "0") {
        if (controlsEnabled && mode != "0" && !loaded) loadContacts()
        onDispose { operation.cancel() }
    }
    fun choose(white: Boolean) {
        val selected = if (white) whitelist else blacklist
        val choices = conversations.map { it.choice() } + (selected - conversations.map { it.id }.toSet()).map {
            XChoiceOverlay.Choice(it, it, "当前通讯录不可用，可取消选择", if (it.endsWith("@chatroom")) "群聊" else "好友")
        }
        dialogs.selectMany(if (white) "白名单" else "黑名单", choices, selected, limit = 200) {
            if (white) whitelist = it else blacklist = it
        }
    }
    XPage(scrollBehavior, topInset = topInset, contentBottomPadding = contentBottomPadding, bottomBar = {
        XBottomBar("保存设置", enabled = delayValid, onPrimary = {
            if (owner.isBlank() || owner != SelfAccount.wxid(context)) { XToast.show(context, "当前登录账号已变化，请重新打开") }
            else {
                onUpdateText(kind.mode, mode)
                onUpdateText(kind.whitelist, whitelist.sorted().joinToString("|"))
                onUpdateText(kind.blacklist, blacklist.sorted().joinToString("|"))
                onUpdateText(kind.delay, PaymentPolicy.delay(delay).toString())
                if (red && grabSelf != tools.redPacketGrabSelf) {
                    onUpdateFlag(XSettings.KEY_RED_PACKET_GRAB_SELF, grabSelf)
                }
                if (enabled != feature.enabled) onToggleFeature(feature.id, enabled)
                onBack()
            }
        })
    }) {
        unavailableNotice(feature, "缺少后台支付处理接口。")
        group(title = "开关") {
            XSwitchRow(feature.title, feature.summary, icon = feature.listIcon(), checked = enabled,
                    enabled = feature.switchEnabled, onCheckedChange = { enabled = it })
        }
        if (red) group(title = "红包") {
            XSwitchRow("抢自己的红包", "允许领取自己发出的红包", icon = XIcons.RedPacket,
                    checked = grabSelf, enabled = controlsEnabled, onCheckedChange = { grabSelf = it })
        }
        group(title = "名单筛选") {
            XDropdownRow("筛选方式", icon = XIcons.Tune, items = modes,
                    selectedIndex = mode.toIntOrNull()?.coerceIn(0, 2) ?: 0,
                    enabled = controlsEnabled, onSelectedIndexChange = { mode = it.toString() })
            val listEnabled = controlsEnabled && mode != "0" && loaded
            val listSummary = when (mode) {
                "1" -> if (whitelist.isEmpty()) "未选择时跳过全部" else "已选 ${whitelist.size} 个好友或群聊"
                "2" -> if (blacklist.isEmpty()) "未选择时不跳过" else "已选 ${blacklist.size} 个好友或群聊"
                else -> "不筛选时无需选择"
            }
            XArrowRow(if (mode == "2") "选择黑名单" else "选择白名单", listSummary,
                    icon = if (mode == "2") XIcons.Hide else XIcons.Ok,
                    enabled = listEnabled, onClick = { choose(mode != "2") })
            if (controlsEnabled && mode != "0" && !loaded) {
                if (loadError.isNotBlank()) XArrowRow("重新读取好友与群聊", loadError,
                        icon = XIcons.Refresh, onClick = ::loadContacts)
                else XTextRow("正在读取好友与群聊")
            }
        }
        group(title = "处理延迟") {
            XTextFieldRow("延迟（毫秒）", icon = XIcons.Clock, value = delay, placeholder = "0",
                    summary = "0～60000 毫秒，即 0～60 秒",
                    keyboardType = KeyboardType.Number, enabled = controlsEnabled,
                    inputTransformation = millisecondInputTransformation,
                    supportingText = { value ->
                        when {
                            value.isBlank() -> "默认：${millisecondsHint("0")}"
                            !delayValid -> "请输入 0～60000 毫秒（0～60 秒）"
                            else -> millisecondsHint(value)
                        }
                    },
                    onValueChange = { delay = it })
        }
        group(title = "当前账号累计") {
            PaymentStatistics(totals, red)
        }
        featureFooter(feature)
    }
    dialogs.Render()
}

/** 好友和群聊多选，保留已失效的选项供取消。 */
internal fun XUiDialogs.chooseContacts(title: String, conversations: List<AiConversation>, selected: Set<String>,
                                      done: (Set<String>) -> Unit) {
    val choices = conversations.map { it.choice() } + (selected - conversations.map { it.id }.toSet()).map {
        XChoiceOverlay.Choice(it, it, "当前通讯录不可用，可取消选择", if (it.endsWith("@chatroom")) "群聊" else "好友")
    }
    selectMany(title, choices, selected, limit = 200, done = done)
}
