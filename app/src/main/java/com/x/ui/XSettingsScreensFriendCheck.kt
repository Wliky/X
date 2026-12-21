package com.x.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.x.config.XSettings
import com.x.feature.wechat.FriendCheckFeature
import com.x.feature.wechat.FriendCheckLogic
import com.x.feature.wechat.FriendCheckRuntime
import com.x.feature.wechat.UiSupport
import com.x.ui.components.XArrowRow
import com.x.ui.components.XDialogActions
import com.x.ui.components.XDialogForm
import com.x.ui.components.XDialogSummary
import com.x.ui.components.XInfoRow
import com.x.ui.components.XPage
import com.x.ui.components.XSwitchRow
import com.x.ui.components.group
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.window.WindowDialog

@Composable
internal fun FriendCheckDetailScreen(
        feature: FeatureUi,
        onToggleFeature: (String, Boolean) -> Unit,
        scrollBehavior: ScrollBehavior,
        topInset: Dp,
        contentBottomPadding: Dp
) {
    val context = LocalContext.current
    val activity = rememberActivity(context)
    val runtime = FriendCheckFeature.current()
    val snapshot = rememberFriendCheck(runtime)
    val available = feature.switchEnabled
    val controlsEnabled = available && feature.enabled
    var showDeleteDialog by rememberSaveable { mutableStateOf(false) }
    val busy = snapshot.labeling || snapshot.deleting || snapshot.preparing

    fun report(message: String) {
        if (message.isNotBlank()) UiSupport.toast(context, message)
    }

    XPage(scrollBehavior, topInset = topInset, contentBottomPadding = contentBottomPadding) {
        unavailableNotice(feature, "当前宿主版本里没有找到好友检测所需的接口。")
        group {
            XSwitchRow(
                    title = feature.title,
                    summary = "逐个检测好友关系，进度自动保存",
                    icon = feature.listIcon(),
                    checked = feature.enabled,
                    enabled = available,
                    onCheckedChange = { onToggleFeature(feature.id, it) }
            )
        }
        group(title = "检测状态") {
            if (runtime == null) {
                XInfoRow("运行状态", "功能尚未就绪，重新打开设置页后再试", wrap = true, icon = XIcons.Tasks)
            } else {
                XInfoRow("运行状态", snapshot.status.ifBlank { "等待检测" }, wrap = true, icon = XIcons.Tasks)
                XInfoRow(
                        "检测进度",
                        "已检测 ${snapshot.checked} / ${snapshot.total}，待检测 ${snapshot.pendingCount}",
                        wrap = true,
                        icon = XIcons.Statistics
                )
                XInfoRow(
                        "异常统计",
                        "已删除 ${snapshot.deletedCount} · 疑删除 ${snapshot.suspectCount} · " +
                                "检测失败 ${snapshot.failedCount}",
                        wrap = true,
                        icon = XIcons.Members
                )
            }
        }
        if (runtime != null) {
            val running = snapshot.running
            val resumable = snapshot.pendingCount > 0 || snapshot.checked < snapshot.total
            group(title = "操作") {
                XArrowRow(
                        title = when {
                            snapshot.preparing -> "读取好友列表"
                            running -> "暂停检测"
                            resumable -> "继续检测"
                            else -> "开始检测"
                        },
                        summary = when {
                            snapshot.preparing -> "正在获取好友列表"
                            running -> "当前请求完成后暂停并保存进度"
                            resumable -> "继续检测剩余好友"
                            else -> "检测全部好友，单个请求间隔 1.5～2.5 秒"
                        },
                        icon = if (running || snapshot.preparing) XIcons.Clock else XIcons.Search,
                        enabled = controlsEnabled && (!busy || snapshot.preparing),
                        onClick = {
                            if (running || snapshot.preparing) {
                                report(runtime.pause())
                            } else {
                                report(runtime.start())
                            }
                        }
                )
                if (snapshot.total > 0 || snapshot.results.isNotEmpty()) {
                    XArrowRow(
                            title = "重置检测进度",
                            summary = "清空待检测队列与已保存的结果",
                            icon = XIcons.Delete,
                            enabled = controlsEnabled && !busy,
                            onClick = { report(runtime.reset()) }
                    )
                }
            }
        }
        val labelables = FriendCheckLogic.labelTargets(snapshot.results)
        val deletedResults = FriendCheckLogic.deletedTargets(snapshot.results)
        val failedResults = FriendCheckLogic.failedTargets(snapshot.results)
        if (runtime != null && labelables.isNotEmpty()) {
            group(title = "批量操作") {
                XArrowRow(
                        title = "一键添加标签",
                        summary = "为已删除、疑删除好友追加标签「${XSettings.DEFAULT_FRIEND_CHECK_TAG_NAME}」，保留原有标签",
                        icon = XIcons.Tag,
                        enabled = controlsEnabled && !busy && !snapshot.running,
                        onClick = {
                            runtime.let { report(it.addLabels()) }
                        }
                )
                if (deletedResults.isNotEmpty()) {
                    XArrowRow(
                            title = "删除已删除好友",
                            summary = "仅删除判定为已删除且重测确认的好友",
                            icon = XIcons.Delete,
                            enabled = controlsEnabled && !snapshot.running && !busy,
                            onClick = { showDeleteDialog = true }
                    )
                }
            }
        }
        if (labelables.isNotEmpty()) {
            group(title = "已删除 / 疑删除") {
                labelables.forEach { result ->
                    XArrowRow(
                            title = result.name,
                            summary = result.detail.ifBlank { result.verdict.label },
                            value = result.verdict.label,
                            icon = XIcons.Warning,
                            onClick = {
                                if (activity != null && runtime != null) {
                                    runtime.openProfile(activity, result.wxid)
                                }
                            }
                    )
                }
            }
        }
        if (failedResults.isNotEmpty()) {
            group(title = "检测失败") {
                failedResults.forEach { result ->
                    XArrowRow(
                            title = result.name,
                            summary = result.detail.ifBlank { result.verdict.label },
                            value = result.verdict.label,
                            icon = XIcons.Warning,
                            onClick = {
                                if (activity != null && runtime != null) {
                                    runtime.openProfile(activity, result.wxid)
                                }
                            }
                    )
                }
            }
        }
        featureFooter(feature)
    }

    WindowDialog(
            show = showDeleteDialog,
            title = "删除异常好友",
            onDismissRequest = { showDeleteDialog = false }
    ) {
        XDialogForm(contentSpacing = 12.dp, actions = {
            XDialogActions(
                    primaryText = "删除好友和聊天记录",
                    onPrimary = {
                        showDeleteDialog = false
                        runtime?.let { report(it.deleteAbnormal(true)) }
                    },
                    onClose = { showDeleteDialog = false },
                    closeText = "取消",
                    secondaryText = "删除好友",
                    onSecondary = {
                        showDeleteDialog = false
                        runtime?.let { report(it.deleteAbnormal(false)) }
                    }
            )
        }) {
            XDialogSummary("仅删除已确认删除且重测仍为已删除的好友。同时删除聊天记录会清理本地记录。")
        }
    }
}

@Composable
private fun rememberFriendCheck(runtime: FriendCheckRuntime?): FriendCheckRuntime.Snapshot {
    if (runtime == null) return FriendCheckRuntime.Snapshot()
    val snapshot by runtime.snapshot.collectAsState()
    return snapshot
}

@Composable
private fun rememberActivity(context: Context): Activity? {
    return remember(context) { findActivity(context) }
}

private fun findActivity(context: Context?): Activity? {
    var current = context
    repeat(24) {
        if (current is Activity) return current
        val next = (current as? ContextWrapper)?.baseContext ?: return null
        if (next === current) return null
        current = next
    }
    return null
}
