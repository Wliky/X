package com.x.ui

import androidx.compose.foundation.text.input.InputTransformation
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

private val commentMarkInputTransformation = InputTransformation {
    if (length > XSettings.MAX_SNS_COMMENT_DELETED_MARK_LENGTH) revertAllChanges()
}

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
        unavailableNotice(feature, "未找到朋友圈时间显示位置。")
        group(title = "开关") {
            XSwitchRow(
                    title = feature.title,
                    summary = "把「几分钟前」换成具体时间",
                    icon = feature.listIcon(),
                    checked = enabled,
                    enabled = available,
                    onCheckedChange = { enabled = it }
            )
        }
        group(title = "显示内容") {
            XSwitchRow(
                    title = "隐藏可见范围图标",
                    icon = XIcons.Hide,
                    summary = "隐藏可见范围的小图标",
                    checked = hideGroupIcon,
                    enabled = available && enabled,
                    onCheckedChange = { hideGroupIcon = it }
            )
            XVariableTextFieldRow(
                    title = "文本模板",
                    icon = XIcons.Notes,
                    summary = "留空用默认模板，可点变量插入",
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
                    summary = "动态不可见时显示这段字",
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
        onUpdateText: (String, String) -> Unit,
        onUpdateFlag: (String, Boolean) -> Unit,
        scrollBehavior: ScrollBehavior,
        topInset: Dp,
        contentBottomPadding: Dp,
        onBack: () -> Unit
) {
    val available = feature.switchEnabled
    var enabled by rememberSaveable { mutableStateOf(moments.antiRecallEnabled) }
    var commentAntiRecall by rememberSaveable { mutableStateOf(moments.commentAntiRecallEnabled) }
    var deletedMark by rememberSaveable { mutableStateOf(moments.commentDeletedMark) }

    FeatureSettingsPage(scrollBehavior, topInset, contentBottomPadding, onBack, save = {
        if (enabled != moments.antiRecallEnabled) {
            onToggleFeature(WeChatFeatures.SNS_ANTI_RECALL.id, enabled)
        }
        if (commentAntiRecall != moments.commentAntiRecallEnabled) {
            onUpdateFlag(XSettings.KEY_SNS_COMMENT_ANTI_RECALL, commentAntiRecall)
        }
        if (deletedMark != moments.commentDeletedMark) {
            onUpdateText(XSettings.KEY_SNS_COMMENT_DELETED_MARK, deletedMark)
        }
    }) {
        unavailableNotice(feature, "未找到朋友圈数据读写位置。")
        group(title = "开关") {
            XSwitchRow(
                    title = feature.title,
                    summary = "在本机保留被删动态",
                    icon = feature.listIcon(),
                    checked = enabled,
                    enabled = available,
                    onCheckedChange = { enabled = it }
            )
        }
        group(title = "评论防删除") {
            XSwitchRow(
                    title = "评论防删除",
                    summary = "保留曾见评论并标记已删除",
                    icon = XIcons.Messages,
                    checked = commentAntiRecall,
                    enabled = available && enabled,
                    onCheckedChange = { commentAntiRecall = it }
            )
            XTextFieldRow(
                    title = "删除标记",
                    summary = "显示为 (自定义内容)",
                    icon = XIcons.Edit,
                    value = deletedMark,
                    placeholder = XSettings.DEFAULT_SNS_COMMENT_DELETED_MARK,
                    inputTransformation = commentMarkInputTransformation,
                    enabled = available && enabled && commentAntiRecall,
                    onValueChange = { deletedMark = it }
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
    val forwardPage = feature.id == WeChatFeatures.FAKE_SNS_FORWARD.id
    val likePage = feature.id == WeChatFeatures.FAKE_SNS_LIKE.id
    val available = feature.switchEnabled

    XPage(scrollBehavior, topInset = topInset, contentBottomPadding = contentBottomPadding) {
        unavailableNotice(feature, "未找到朋友圈数据或菜单。")
        group(title = "开关") {
            XSwitchRow(
                    title = feature.title,
                    summary = when {
                        forwardPage -> "长按选择转发内容与去向"
                        likePage -> "随机或选择好友添加本地赞"
                        else -> "随机或选择好友添加本地评论"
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
            unavailableReason = "未找到朋友圈来源设置入口。"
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
            switchSummary = "发送文字消息时附带来源，对方可见",
            unavailableReason = "未找到聊天消息位置。"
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
                    icon = XIcons.Dice, checked = random, enabled = feature.switchEnabled && enabled,
                    onCheckedChange = { random = it })
            XArrowRow(title = "应用预设",
                    summary = if (random) "共 ${SourceLabel.presets.size} 个应用随机选择"
                    else "共 ${SourceLabel.presets.size} 个应用，可搜索选择",
                    value = if (random) "随机" else if (unset) "未设置" else preset?.name ?: "自定义",
                    icon = XIcons.Link, enabled = feature.switchEnabled && enabled && !random, onClick = { picking = true })
            XTextFieldRow(title = "来源名称", value = name, placeholder = "输入 1～64 个字符",
                    enabled = feature.switchEnabled && enabled && !random, onValueChange = { name = it }, supportingText = {
                        if (!unset && !SourceLabel.validName(it)) "请输入 1～64 个有效字符" else null
                    })
            XTextFieldRow(title = "应用 ID", value = id, placeholder = "wx 或 ww 开头的应用 ID",
                    enabled = feature.switchEnabled && enabled && !random, onValueChange = { id = it }, supportingText = {
                        if (!unset && !SourceLabel.validId(it)) "wx 或 ww 加 16 位十六进制" else null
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
