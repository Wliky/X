package com.x.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.Dp
import com.x.config.XSettings
import com.x.feature.wechat.SourceLabel
import com.x.feature.wechat.WeChatFeatures
import com.x.ui.components.XArrowRow
import com.x.ui.components.XPage
import com.x.ui.components.XSwitchRow
import com.x.ui.components.XTemplateVariable
import com.x.ui.components.XTextFieldRow
import com.x.ui.components.XVariableTextFieldRow
import com.x.ui.components.group
import top.yukonga.miuix.kmp.basic.ScrollBehavior


private val momentsDetailVariables = listOf(
        XTemplateVariable("\${originalText}", "原文"),
        XTemplateVariable("\${time}", "时间"),
        XTemplateVariable("\${deleted}", "状态标记")
)

@Composable
internal fun MomentsBottomDetailScreen(
        moments: MomentsUi,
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
    var enabled by rememberSaveable { mutableStateOf(moments.bottomDetailEnabled) }
    var hideGroupIcon by rememberSaveable { mutableStateOf(moments.hideGroupIcon) }
    var textFormat by rememberSaveable { mutableStateOf(moments.textFormat) }
    var timeFormat by rememberSaveable { mutableStateOf(moments.timeFormat) }
    var deletedMark by rememberSaveable { mutableStateOf(moments.deletedMark) }

    FeatureSettingsPage(scrollBehavior, topInset, contentBottomPadding, onBack, save = {
        if (enabled != moments.bottomDetailEnabled) {
            onToggleFeature(WeChatFeatures.MOMENTS_BOTTOM_DETAIL.id, enabled)
        }
        if (hideGroupIcon != moments.hideGroupIcon) {
            onUpdateFlag(XSettings.KEY_MOMENTS_DETAIL_HIDE_GROUP, hideGroupIcon)
        }
        if (textFormat != moments.textFormat) {
            onUpdateText(XSettings.KEY_MOMENTS_DETAIL_TEXT_FORMAT, textFormat)
        }
        if (timeFormat != moments.timeFormat) {
            onUpdateText(XSettings.KEY_MOMENTS_DETAIL_TIME_FORMAT, timeFormat)
        }
        if (deletedMark != moments.deletedMark) {
            onUpdateText(
                    XSettings.KEY_MOMENTS_DETAIL_DELETED_MARK,
                    deletedMark
            )
        }

    }) {
        unavailableNotice(feature, "当前宿主版本里没有找到朋友圈时间的显示位置。")
        group(title = "开关") {
            XSwitchRow(
                    title = feature.title,
                    summary = "把「几分钟前」换成具体时间",
                    icon = feature.listIcon(),
                    checked = enabled,
                    enabled = available,
                    onCheckedChange = { enabled = it }
            )
            XSwitchRow(
                    title = "隐藏可见范围图标",
                    icon = XIcons.Hide,
                    summary = "不再显示「部分可见」「仅自己可见」的小图标",
                    checked = hideGroupIcon,
                    enabled = available && enabled,
                    onCheckedChange = { hideGroupIcon = it }
            )
        }
        group(title = "显示内容") {
            XVariableTextFieldRow(
                    title = "文本模板",
                    icon = XIcons.Notes,
                    summary = "点击变量插入；原文指宿主原来的时间文字；留空使用默认模板",
                    value = textFormat,
                    variables = momentsDetailVariables,
                    placeholder = XSettings.DEFAULT_MOMENTS_DETAIL_TEXT_FORMAT,
                    enabled = available && enabled,
                    onValueChange = { textFormat = it }
            )
            XTextFieldRow(
                    title = "时间格式",
                    icon = XIcons.Clock,
                    summary = "例如 yyyy-MM-dd HH:mm",
                    value = timeFormat,
                    placeholder = XSettings.DEFAULT_MOMENTS_DETAIL_TIME_FORMAT,
                    enabled = available && enabled,
                    onValueChange = { timeFormat = it }
            )
            XTextFieldRow(
                    title = "删除标记",
                    icon = XIcons.Delete,
                    summary = "删除、隐藏或超出可见范围的动态统一显示这段字",
                    value = deletedMark,
                    placeholder = XSettings.DEFAULT_MOMENTS_DETAIL_DELETED_MARK,
                    enabled = available && enabled,
                    onValueChange = { deletedMark = it }
            )
        }
        featureFooter(feature)
    }
}

@Composable
internal fun SnsAntiRecallDetailScreen(
        moments: MomentsUi,
        feature: FeatureUi,
        onToggleFeature: (String, Boolean) -> Unit,
        scrollBehavior: ScrollBehavior,
        topInset: Dp,
        contentBottomPadding: Dp
) {
    val available = feature.switchEnabled

    XPage(scrollBehavior, topInset = topInset, contentBottomPadding = contentBottomPadding) {
        unavailableNotice(feature, "当前宿主版本里没有找到朋友圈数据的读写位置。")
        group(title = "开关") {
            XSwitchRow(
                    title = feature.title,
                    summary = "被删的动态仍留在本机，时间线与个人主页都继续显示",
                    icon = feature.listIcon(),
                    checked = moments.antiRecallEnabled,
                    enabled = available,
                    onCheckedChange = { onToggleFeature(WeChatFeatures.SNS_ANTI_RECALL.id, it) }
            )
        }
        featureFooter(feature)
    }
}

@Composable
internal fun SnsFakeDetailScreen(
        feature: FeatureUi,
        onToggleFeature: (String, Boolean) -> Unit,
        scrollBehavior: ScrollBehavior,
        topInset: Dp,
        contentBottomPadding: Dp
) {
    val likePage = feature.id == WeChatFeatures.FAKE_SNS_LIKE.id
    val available = feature.switchEnabled

    XPage(scrollBehavior, topInset = topInset, contentBottomPadding = contentBottomPadding) {
        unavailableNotice(feature, "当前宿主版本里没有找到朋友圈数据或长按菜单。")
        group(title = "开关") {
            XSwitchRow(
                    title = feature.title,
                    summary = if (likePage) {
                        "长按动态多一项「伪集赞」，弹窗里选人数（5/10/20/50）生成"
                    } else {
                        "长按动态多一项「伪评论」，上面填昵称、下面填评论，一次可加多条"
                    },
                    icon = feature.listIcon(),
                    checked = feature.enabled,
                    enabled = available,
                    onCheckedChange = { onToggleFeature(feature.id, it) }
            )
        }
        featureFooter(feature)
    }
}

@Composable
internal fun MomentsSourceDetailScreen(
        moments: MomentsUi, feature: FeatureUi, onToggle: (String, Boolean) -> Unit,
        onUpdate: (String, String) -> Unit, onUpdateFlag: (String, Boolean) -> Unit,
        scrollBehavior: ScrollBehavior, topInset: Dp, contentBottomPadding: Dp, onBack: () -> Unit
) {
    SourceLabelDetailScreen(
            moments, feature, onToggle, onUpdate, onUpdateFlag, scrollBehavior, topInset,
            contentBottomPadding, onBack,
            sourceLabel = moments.sourceLabel, sourceRandom = moments.sourceRandom,
            labelKey = XSettings.KEY_MOMENTS_SOURCE_LABEL, randomKey = XSettings.KEY_MOMENTS_SOURCE_RANDOM,
            switchSummary = "发布朋友圈时使用所选应用来源",
            unavailableReason = "当前微信版本的来源设置入口未就绪。"
    )
}

@Composable
internal fun MessageTailDetailScreen(
        moments: MomentsUi, feature: FeatureUi, onToggle: (String, Boolean) -> Unit,
        onUpdate: (String, String) -> Unit, onUpdateFlag: (String, Boolean) -> Unit,
        scrollBehavior: ScrollBehavior, topInset: Dp, contentBottomPadding: Dp, onBack: () -> Unit
) {
    SourceLabelDetailScreen(
            moments, feature, onToggle, onUpdate, onUpdateFlag, scrollBehavior, topInset,
            contentBottomPadding, onBack,
            sourceLabel = moments.messageTailSourceLabel, sourceRandom = moments.messageTailSourceRandom,
            labelKey = XSettings.KEY_MESSAGE_TAIL_SOURCE_LABEL,
            randomKey = XSettings.KEY_MESSAGE_TAIL_SOURCE_RANDOM,
            switchSummary = "发送文字消息时附带所选应用来源，对方可见",
            unavailableReason = "当前微信版本的聊天消息位置未就绪。"
    )
}

@Composable
private fun SourceLabelDetailScreen(
        moments: MomentsUi, feature: FeatureUi, onToggle: (String, Boolean) -> Unit,
        onUpdate: (String, String) -> Unit, onUpdateFlag: (String, Boolean) -> Unit,
        scrollBehavior: ScrollBehavior, topInset: Dp, contentBottomPadding: Dp, onBack: () -> Unit,
        sourceLabel: String, sourceRandom: Boolean, labelKey: String, randomKey: String,
        switchSummary: String, unavailableReason: String
) {
    val initial = SourceLabel.parse(sourceLabel)
    var enabled by rememberSaveable { mutableStateOf(feature.enabled) }
    var random by rememberSaveable { mutableStateOf(sourceRandom) }
    var name by rememberSaveable { mutableStateOf(initial?.name.orEmpty()) }
    var id by rememberSaveable { mutableStateOf(initial?.id.orEmpty()) }
    var picking by rememberSaveable { mutableStateOf(false) }
    val value = SourceLabel.encodeInput(id, name)
    val unset = value == ""
    val preset = if (random || value.isNullOrEmpty()) null else SourceLabel.presets.firstOrNull {
        it.id == id.trim() && it.name == name.trim()
    }
    val choices = remember { SourceLabel.presets.map { XChoiceOverlay.Choice(it.id, it.name, it.id) } }
    FeatureSettingsPage(scrollBehavior, topInset, contentBottomPadding, onBack,
            canSave = random || value != null, save = {
                if (!random && value != null && value != sourceLabel) onUpdate(labelKey, value)
                if (random != sourceRandom) onUpdateFlag(randomKey, random)
                if (enabled != feature.enabled) onToggle(feature.id, enabled)
            }) {
        unavailableNotice(feature, unavailableReason)
        group(title = "开关") {
            XSwitchRow(feature.title, switchSummary, feature.listIcon(), enabled, feature.switchEnabled) { enabled = it }
        }
        group(title = "应用来源") {
            XSwitchRow(title = "随机尾巴", summary = "每次从应用预设中随机使用一个来源",
                    icon = XIcons.Dice, checked = random, enabled = feature.switchEnabled,
                    onCheckedChange = { random = it })
            XArrowRow(title = "应用预设",
                    summary = if (random) "共 ${SourceLabel.presets.size} 个应用随机选择"
                    else "共 ${SourceLabel.presets.size} 个应用，可搜索选择",
                    value = if (random) "随机" else if (unset) "未设置" else preset?.name ?: "自定义",
                    icon = XIcons.Link, enabled = !random, onClick = { picking = true })
            XTextFieldRow(title = "来源名称", value = name, placeholder = "输入 1～64 个字符",
                    enabled = !random, onValueChange = { name = it }, supportingText = {
                        if (!unset && !SourceLabel.validName(it)) "请输入 1～64 个有效字符" else null
                    })
            XTextFieldRow(title = "应用 ID", value = id, placeholder = "wx 或 ww 开头的应用 ID",
                    enabled = !random, onValueChange = { id = it }, supportingText = {
                        if (!unset && !SourceLabel.validId(it)) "请填写 wx 或 ww 加 16 位十六进制字符" else null
                    })
        }
        featureFooter(feature)
    }
    XSelectionDialog(
            show = picking, title = "选择应用预设",
            choices = choices,
            selected = setOfNotNull(preset?.id),
            onSelect = { ids ->
                SourceLabel.presets.firstOrNull { it.id in ids }?.let { name = it.name; id = it.id }
                picking = false
            },
            onDismiss = { picking = false },
            onDismissFinished = {}
    )
}
