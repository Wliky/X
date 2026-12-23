package com.x.ui

import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.Dp
import com.x.config.XSettings
import com.x.ui.components.XSwitchRow
import com.x.ui.components.XTextFieldRow
import com.x.ui.components.group
import top.yukonga.miuix.kmp.basic.ScrollBehavior

private val realNameMaskInputTransformation = InputTransformation {
    if (length > XSettings.MAX_REAL_NAME_MASK_LENGTH) revertAllChanges()
}

/** 实名校验与群聊昵称显示设置。 */
@Composable
internal fun RealNameTailDetailScreen(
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
    var nickname by rememberSaveable { mutableStateOf(chat.realNameGroupNickname) }
    var replacement by rememberSaveable { mutableStateOf(chat.realNameMaskReplacement) }
    val controls = available && enabled && nickname

    FeatureSettingsPage(scrollBehavior, topInset, contentBottomPadding, onBack, save = {
        if (enabled != feature.enabled) onToggleFeature(feature.id, enabled)
        if (nickname != chat.realNameGroupNickname) {
            onUpdateFlag(XSettings.KEY_REAL_NAME_GROUP_NICKNAME, nickname)
        }
        if (replacement != chat.realNameMaskReplacement) {
            onUpdateText(XSettings.KEY_REAL_NAME_MASK_REPLACEMENT, replacement)
        }
    }) {
        unavailableNotice(feature, "未找到实名校验资料页入口。")
        group(title = "开关") {
            XSwitchRow(
                    title = feature.title,
                    summary = "资料页查询脱敏实名",
                    icon = feature.listIcon(),
                    checked = enabled,
                    enabled = available,
                    onCheckedChange = { enabled = it }
            )
        }
        group(title = "群昵称实名") {
            XSwitchRow(
                    title = "群聊昵称显示实名",
                    summary = "在群聊昵称后显示脱敏实名",
                    icon = XIcons.Messages,
                    checked = nickname,
                    enabled = available && enabled,
                    onCheckedChange = { nickname = it }
            )
            XTextFieldRow(
                    title = "替换前缀",
                    summary = "任意数量星号统一替换",
                    icon = XIcons.Edit,
                    value = replacement,
                    placeholder = "留空保留星号",
                    inputTransformation = realNameMaskInputTransformation,
                    enabled = controls,
                    onValueChange = { replacement = it }
            )
        }
        featureFooter(feature)
    }
}
