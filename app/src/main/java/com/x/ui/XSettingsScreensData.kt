package com.x.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.x.feature.FeatureRegistry
import com.x.ui.components.XArrowRow
import com.x.ui.components.XDialogActions
import com.x.ui.components.XDialogForm
import com.x.ui.components.XDialogHint
import com.x.ui.components.XInfoRow
import com.x.ui.components.XPage
import com.x.ui.components.XProgressBar
import com.x.ui.components.XTextRow
import com.x.ui.components.group
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.window.WindowDialog

internal data class DataUi(
        /** 数据所属宿主，决定展示哪些运行数据与清理项。 */
        val hostId: String = FeatureRegistry.WECHAT,
        val deletedCount: Int? = null,
        val backupCount: Int? = null,
        val timeOverrideCount: Int? = null,
        val commentArchiveCount: Int? = null,
        val databaseBytes: Long? = null,
        val failedBackupCount: Int? = null,
        val dexCacheBytes: Long? = null,
        val fakeLikeCount: Int? = null,
        val fakeCommentCount: Int? = null,
        val realNameCount: Int? = null,
        val operation: String = "",
        val operationInDialog: Boolean = false,
        val aiCacheBytes: Long? = null
) {
    val showInlineProgress: Boolean get() = operation.isNotEmpty() && !operationInDialog

    /** 是否为 QQ 宿主，数据项与备份内容按它收窄。 */
    val qq: Boolean get() = FeatureRegistry.isQq(hostId)

    /** 待恢复的消息编辑备份与时间修改总数。 */
    val restoreCount: Int?
        get() = if (backupCount == null || timeOverrideCount == null) null
        else backupCount + timeOverrideCount
}

/** 需要提示的多次恢复失败备份数，没有时为 null。 */
internal val DataUi.failedBackups: Int?
    get() = failedBackupCount?.takeIf { it > 0 }

internal class DataActions(
        val refresh: () -> Unit,
        val export: () -> Unit,
        val import: () -> Unit,
        val clearDeleted: () -> Unit,
        val restoreMessageOriginals: () -> Unit = {},
        val clearCommentArchive: () -> Unit = {},
        val clearFailedBackups: () -> Unit,
        val clearDexCache: () -> Unit,
        val recheckAdaptation: (Boolean) -> Unit,
        val restart: () -> Unit,
        val clearFakeLikes: () -> Unit,
        val clearFakeComments: () -> Unit,
        val clearRealNameCache: () -> Unit,
        val resetDiagnostics: () -> Unit,
        val clearAiCache: () -> Unit = {},
        val clearAllData: () -> Unit = {}
)

internal enum class ClearTarget(val title: String, val message: String, val confirm: String) {
    IMPORT(
            "导入配置",
            "仅覆盖备份中包含的设置和接口列表。导入 AI 接口会清空原有模型和能力路由，需要重新配置。备份可能包含明文密钥，请选择可信文件。启动级设置变化时会提示重启宿主。",
            "选择备份"
    ),
    DELETED(
            "删除保留的朋友圈动态",
            "动态和标记记录都会删掉，不可撤销。",
            "删除"
    ),
    TIME_OVERRIDES(
            "清理并恢复消息时间原文",
            "恢复全部消息编辑备份中的原文，并清除修改过的消息时间记录，让聊天恢复原始时间显示；不修改未修改过的消息，也不能恢复已清除的记录。",
            "清理并恢复"
    ),
    COMMENT_ARCHIVE(
            "清除评论历史归档",
            "清除本宿主全部账号的真实评论原文归档和删除标记，撤销历史补显并刷新列表。不会删除真实评论或修改宿主数据库；已清除的历史原文无法恢复，开启功能后新读到的真实评论仍会归档。",
            "清除"
    ),
    FAILED(
            "清除多次恢复失败的备份",
            "只删除备份，不修改聊天消息。删除后无法再用这些备份恢复原文。",
            "清除"
    ),
    DEX_CACHE(
            "删除全部适配缓存",
            "删除当前宿主所有版本的适配缓存，重启宿主后重新解析。不删除配置或运行记录。",
            "删除"
    ),
    AI_CACHE(
            "清除 AI 缓存",
            "清除临时总结图片、待发送副本、接口下载与转码的媒体文件、收藏语音转存，并重置 AI 用量统计，正在查看的缓存图片可能需要重新生成。不会删除聊天、相册或接口配置。",
            "清除"
    ),
    FAKE_LIKES(
            "清空全部伪点赞",
            "清除伪点赞记录和朋友圈缓存中的伪点赞，不影响真实点赞。",
            "清空"
    ),
    FAKE_COMMENTS(
            "清空全部伪评论",
            "清除伪评论记录和朋友圈缓存中的伪评论，不影响真实评论。",
            "清空"
    ),
    REAL_NAME(
            "清空实名校验缓存",
            "只清除本地缓存，下次打开资料页时可重新查询。",
            "清空"
    ),
    DIAGNOSTICS(
            "清除诊断记录",
            "清除本宿主已保存的适配摘要、功能状态和命中计数；功能设置与适配缓存不受影响。",
            "清除"
    ),
    ALL_DATA(
            "删除模块全部数据",
            "删除本宿主里的模块配置与开关、AI 与通用接口、用量统计、朋友圈记录、消息编辑备份、消息时间修改、诊断与模块日志记录、适配缓存与媒体缓存。保存的导出文件、宿主聊天与本机相册不受影响；删除后重启宿主回到刚安装的状态。",
            "全部删除"
    )
}

@Composable
internal fun DataDetailScreen(
        data: DataUi,
        actions: DataActions,
        scrollBehavior: ScrollBehavior,
        topInset: Dp,
        contentBottomPadding: Dp
) {
    val confirmation = remember { DataActionConfirmationState() }
    val qq = data.qq
    val idle = data.operation.isEmpty()

    LaunchedEffect(Unit) { actions.refresh() }

    XPage(
            scrollBehavior, topInset = topInset, contentBottomPadding = contentBottomPadding,
            bottomBar = if (!data.showInlineProgress) null else {
                {
                    DataOperationFeedback(data)
                }
            }
    ) {
        group(title = "存储占用") {
            XInfoRow("模块数据库", data.databaseBytes?.let(::formatSize) ?: UNKNOWN_DATA, icon = XIcons.Database)
            XInfoRow("适配缓存", data.dexCacheBytes?.let(::formatSize) ?: UNKNOWN_DATA, icon = XIcons.Cache)
            if (!qq) XInfoRow("AI 缓存", data.aiCacheBytes?.let(::formatSize) ?: UNKNOWN_DATA, icon = XIcons.Ai)
        }
        if (!qq) {
            group(title = "数据") {
                XInfoRow("保留的朋友圈动态", formatCount(data.deletedCount), icon = XIcons.Notes)
                XInfoRow("消息编辑备份", formatCount(data.backupCount), icon = XIcons.Backup)
                XInfoRow("消息时间修改", formatCount(data.timeOverrideCount), icon = XIcons.Clock)
                XInfoRow("真实评论历史归档", formatCount(data.commentArchiveCount), icon = XIcons.Messages)
                XInfoRow("多次恢复失败的备份", formatCount(data.failedBackupCount), icon = XIcons.Warning)
                XInfoRow("伪点赞记录", formatCount(data.fakeLikeCount), icon = XIcons.Heart)
                XInfoRow("伪评论记录", formatCount(data.fakeCommentCount), icon = XIcons.Messages)
                XInfoRow("实名校验缓存", formatCount(data.realNameCount), icon = XIcons.AuthenticityCheck)
            }
        }
        group(title = "清理与恢复") {
            if (!qq) {
                XArrowRow(ClearTarget.AI_CACHE.title, data.aiCacheBytes?.let(::formatSize) ?: UNKNOWN_DATA,
                        icon = XIcons.Delete, enabled = idle,
                        onClick = { confirmation.open(ClearTarget.AI_CACHE) })
                RecordActionRow(ClearTarget.DELETED, data.deletedCount, "没有保留的动态", "同时删除动态和记录", idle) {
                    confirmation.open(ClearTarget.DELETED)
                }
                RecordActionRow(ClearTarget.COMMENT_ARCHIVE, data.commentArchiveCount, "没有评论历史归档", "撤销补显，保留真实评论", idle) {
                    confirmation.open(ClearTarget.COMMENT_ARCHIVE)
                }
                RecordActionRow(ClearTarget.FAKE_LIKES, data.fakeLikeCount, "没有伪点赞记录", "同时清理缓存中的伪点赞", idle) {
                    confirmation.open(ClearTarget.FAKE_LIKES)
                }
                RecordActionRow(ClearTarget.FAKE_COMMENTS, data.fakeCommentCount, "没有伪评论记录", "同时清理缓存中的伪评论", idle) {
                    confirmation.open(ClearTarget.FAKE_COMMENTS)
                }
                RecordActionRow(ClearTarget.TIME_OVERRIDES, data.restoreCount, "没有待恢复的消息原文", "恢复原文并还原时间显示", idle) {
                    confirmation.open(ClearTarget.TIME_OVERRIDES)
                }
                if (data.failedBackupCount != 0) {
                    RecordActionRow(ClearTarget.FAILED, data.failedBackupCount, "没有多次恢复失败的备份", "只删除备份，不修改消息", idle) {
                        confirmation.open(ClearTarget.FAILED)
                    }
                }
                RecordActionRow(ClearTarget.REAL_NAME, data.realNameCount, "没有缓存的实名校验", "下次打开资料页再查询", idle) {
                    confirmation.open(ClearTarget.REAL_NAME)
                }
            }
            XArrowRow(
                    title = ClearTarget.DIAGNOSTICS.title,
                    summary = "清除适配摘要、功能状态与命中计数",
                    icon = XIcons.Delete,
                    enabled = idle,
                    onClick = { confirmation.open(ClearTarget.DIAGNOSTICS) }
            )
            XArrowRow(
                    title = ClearTarget.ALL_DATA.title,
                    summary = if (qq) "清空模块设置、诊断记录与适配缓存" else "清空配置、接口、用量、记录与缓存",
                    icon = XIcons.Delete,
                    enabled = idle,
                    onClick = { confirmation.open(ClearTarget.ALL_DATA) }
            )
        }
    }

    DataActionConfirmation(confirmation, data, actions)
}

@Composable
internal fun DataOperationFeedback(data: DataUi) {
    Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 12.dp, vertical = 8.dp)) {
        XTextRow(title = data.operation, summary = "完成后会自动刷新统计")
        XProgressBar(null)
    }
}

internal fun LazyListScope.adaptationActionRows(
        data: DataUi,
        actions: DataActions,
        onClearCache: () -> Unit
) {
    val idle = data.operation.isEmpty()
    group(title = "适配操作") {
        XArrowRow(
                title = "检查并修复适配", summary = "核对缓存，按需重新扫描失效的接口",
                icon = XIcons.Scan, enabled = idle,
                onClick = { actions.recheckAdaptation(false) }
        )
        XArrowRow(
                title = "完整重新扫描", summary = "跳过缓存，扫描完成后更新适配结果",
                icon = XIcons.Refresh, enabled = idle,
                onClick = { actions.recheckAdaptation(true) }
        )
    }
    group(title = "高级操作") {
        XArrowRow(
                title = ClearTarget.DEX_CACHE.title,
                summary = "${data.dexCacheBytes?.let(::formatSize) ?: UNKNOWN_DATA} · 重启重解析",
                icon = XIcons.Delete, enabled = idle, onClick = onClearCache
        )
        XArrowRow(
                title = "重启宿主", summary = "重新载入模块与启动级设置",
                icon = XIcons.Restart, enabled = idle, onClick = actions.restart
        )
    }
}

@Composable
internal fun DataActionConfirmation(
        state: DataActionConfirmationState,
        data: DataUi,
        actions: DataActions
) {
    val request = state.request ?: return
    val target = request.target
    val idle = data.operation.isEmpty()
    WindowDialog(
            show = request.visible,
            title = target.title,
            onDismissRequest = state::dismiss,
            onDismissFinished = {
                when (state.finish(request)) {
                    ClearTarget.IMPORT -> actions.import()
                    ClearTarget.DELETED -> actions.clearDeleted()
                    ClearTarget.TIME_OVERRIDES -> actions.restoreMessageOriginals()
                    ClearTarget.COMMENT_ARCHIVE -> actions.clearCommentArchive()
                    ClearTarget.FAILED -> actions.clearFailedBackups()
                    ClearTarget.DEX_CACHE -> actions.clearDexCache()
                    ClearTarget.AI_CACHE -> actions.clearAiCache()
                    ClearTarget.FAKE_LIKES -> actions.clearFakeLikes()
                    ClearTarget.FAKE_COMMENTS -> actions.clearFakeComments()
                    ClearTarget.REAL_NAME -> actions.clearRealNameCache()
                    ClearTarget.DIAGNOSTICS -> actions.resetDiagnostics()
                    ClearTarget.ALL_DATA -> actions.clearAllData()
                    null -> Unit
                }
            }
    ) {
        XDialogForm(
                actions = {
                    XDialogActions(
                            primaryText = target.confirm,
                            enabled = idle && request.visible,
                            onPrimary = { if (idle) state.confirm() },
                            onClose = state::dismiss
                    )
                }
        ) {
            XDialogHint(when {
                data.qq && target == ClearTarget.ALL_DATA -> "删除 QQ 中的模块设置、模块日志、诊断记录和适配缓存。重启 QQ 后恢复初始设置。"
                data.qq && target == ClearTarget.IMPORT -> "选择备份后覆盖 QQ 的模块设置。启动级设置变化时会提示重启 QQ。"
                else -> target.message
            })
        }
    }
}

private const val UNKNOWN_DATA = "未知"

private fun formatCount(count: Int?): String = count?.let { "$it 条" } ?: UNKNOWN_DATA

internal fun recordActionEnabled(target: ClearTarget, count: Int?, idle: Boolean): Boolean =
        idle && count != null && (count > 0 || (target == ClearTarget.COMMENT_ARCHIVE && count == 0))

@Composable
private fun RecordActionRow(
        target: ClearTarget,
        count: Int?,
        empty: String,
        detail: String,
        idle: Boolean,
        onClick: () -> Unit
) {
    XArrowRow(
            title = target.title,
            summary = when {
                count == null -> "记录数量未知，暂不可操作"
                count == 0 && target == ClearTarget.COMMENT_ARCHIVE -> detail
                count == 0 -> empty
                else -> "${formatCount(count)} · $detail"
            },
            enabled = recordActionEnabled(target, count, idle),
            icon = if (target == ClearTarget.TIME_OVERRIDES) XIcons.Undo else XIcons.Delete,
            onClick = onClick
    )
}

internal fun formatSize(bytes: Long): String {
    if (bytes <= 0L) {
        return "0 B"
    }
    if (bytes < 1024L) {
        return bytes.toString() + " B"
    }
    val kb = bytes / 1024.0
    if (kb < 1024.0) {
        return String.format(java.util.Locale.US, "%.1f KB", kb)
    }
    val mb = kb / 1024.0
    return if (mb < 1024.0) {
        String.format(java.util.Locale.US, "%.1f MB", mb)
    } else {
        String.format(java.util.Locale.US, "%.2f GB", mb / 1024.0)
    }
}
