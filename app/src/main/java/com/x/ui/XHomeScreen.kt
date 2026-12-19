package com.x.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.x.BuildConfig
import com.x.diagnostics.DiagnosticsSnapshot
import com.x.hook.HookRuntime
import com.x.ui.components.XArrowRow
import com.x.ui.components.XPage
import com.x.ui.components.XTextRow
import com.x.ui.components.group
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.PressFeedbackType

@Composable
internal fun HomeScreen(
        appVersion: String,
        deviceModel: String?,
        overview: HostOverview,
        diagnostics: DiagnosticsSnapshot?,
        pendingRestart: PendingRestart,
        data: DataUi,
        scrollBehavior: ScrollBehavior,
        topInset: Dp,
        contentBottomPadding: Dp,
        onOpenReport: () -> Unit,
        onOpenFeatures: () -> Unit,
        onOpenAvailability: () -> Unit,
        onOpenRestart: () -> Unit,
        onOpenData: () -> Unit,
        onOpenDiagnostics: () -> Unit
) {
    XPage(scrollBehavior, topInset = topInset, contentBottomPadding = contentBottomPadding) {
        item(key = "home_status") {
            HomeStatusCard(
                    overview,
                    appVersion,
                    diagnostics?.takeIf { overview.recorded }?.status,
                    onOpenReport
            )
        }
        item(key = "home_stats") {
            HomeSummaryCards(
                    enabled = overview.enabled,
                    total = overview.total,
                    unavailable = overview.unavailable.size,
                    onOpenFeatures = onOpenFeatures,
                    onOpenUnavailable = onOpenAvailability
            )
        }
        pendingOverview(
                overview = overview,
                pendingRestart = pendingRestart,
                data = data,
                onRestart = onOpenRestart,
                onOpenAvailability = onOpenAvailability,
                onOpenData = onOpenData
        )
        group(key = "home_environment") {
            XTextRow("设备型号", deviceModel ?: "读取中…", XIcons.Smartphone)
            XTextRow("Xposed API", HookRuntime.frameworkLabel ?: "尚未采集", XIcons.Xposed)
            XTextRow("构建时间", BuildConfig.BUILD_TIME, XIcons.Clock)
        }
        group(key = "home_adaptation") {
            AdaptationRows(diagnostics?.takeIf { overview.recorded })
        }
        group(key = "home_diagnostics") {
            XArrowRow(
                    title = "启动诊断",
                    summary = "查看启动摘要、功能状态与接口解析",
                    icon = XIcons.Diagnostics,
                    onClick = onOpenDiagnostics
            )
        }
    }
}

@Composable
private fun HomeSummaryCards(
        enabled: Int,
        total: Int,
        unavailable: Int,
        onOpenFeatures: () -> Unit,
        onOpenUnavailable: () -> Unit
) {
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        val oneColumn = maxWidth < 340.dp || androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.3f
        val cards = listOf(
                HomeStat("已开启功能", enabled, total, false, XIcons.Tasks, onOpenFeatures),
                HomeStat("暂不可用", unavailable, null, unavailable > 0, XIcons.Warning, onOpenUnavailable)
        )
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            cards.chunked(if (oneColumn) 1 else 2).forEach { rowCards ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    rowCards.forEach { card ->
                        HomeStatCard(card, Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

private data class HomeStat(
        val title: String,
        val count: Int,
        val total: Int?,
        val attention: Boolean,
        val icon: androidx.compose.ui.graphics.vector.ImageVector,
        val onClick: () -> Unit
)

@Composable
private fun HomeStatCard(stat: HomeStat, modifier: Modifier) {
    val colors = MiuixTheme.colorScheme
    Card(
            modifier = modifier.fillMaxWidth(),
            insideMargin = PaddingValues(16.dp),
            onClick = stat.onClick,
            showIndication = true,
            pressFeedbackType = PressFeedbackType.Tilt
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                        imageVector = stat.icon,
                        contentDescription = null,
                        tint = colors.onSurfaceVariantSummary,
                        modifier = Modifier.padding(end = 6.dp).size(16.dp)
                )
                Text(
                        text = stat.title,
                        style = MiuixTheme.textStyles.footnote1,
                        fontWeight = FontWeight.Medium,
                        color = colors.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                )
                HomeArrow()
            }
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(
                        text = stat.count.toString(),
                        style = MiuixTheme.textStyles.title1,
                        fontWeight = FontWeight.Bold,
                        color = if (stat.attention) colors.error else colors.onSurface
                )
                stat.total?.takeIf { it > 0 }?.let { total ->
                    Text(
                            text = "/ $total",
                            style = MiuixTheme.textStyles.body2,
                            color = colors.onSurfaceVariantSummary,
                            modifier = Modifier.padding(bottom = 4.dp)
                    )
                }
                Text(
                        text = "项",
                        style = MiuixTheme.textStyles.footnote1,
                        color = colors.onSurfaceVariantSummary,
                        modifier = Modifier.padding(bottom = 3.dp)
                )
            }
        }
    }
}

@Composable
private fun AdaptationRows(snapshot: DiagnosticsSnapshot?) {
    val facts = recentAdaptationFacts(snapshot)
    XTextRow("接口解析", facts.resolution, XIcons.Scan)
    XTextRow(
            "缺失接口",
            facts.missing,
            if (facts.missingAttention) XIcons.Warning else XIcons.Ok
    )
    XTextRow(
            "接口变动",
            facts.drift,
            if (facts.driftAttention) XIcons.Warning else XIcons.Repeat
    )
    XTextRow("解析耗时", facts.duration, XIcons.Stopwatch)
}

@Composable
private fun HomeArrow() {
    Icon(
            imageVector = XIcons.ArrowRight,
            contentDescription = null,
            tint = MiuixTheme.colorScheme.onSurfaceVariantActions,
            modifier = Modifier.size(16.dp)
    )
}
