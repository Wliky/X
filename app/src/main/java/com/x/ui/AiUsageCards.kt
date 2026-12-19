package com.x.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalWindowInfo
import com.x.ai.AiStore
import com.x.ai.AiUsageDay
import com.x.ai.AiUsageStore
import com.x.ai.AiUsageTotals
import com.x.ui.components.XDialogForm
import com.x.ui.components.XDialogSingleAction
import com.x.ui.components.XTextRow
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.LinearProgressIndicator
import top.yukonga.miuix.kmp.basic.ProgressIndicatorDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.VerticalDivider
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.window.WindowDialog
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.TimeZone

/** AI 页顶部的用量总览卡片，点击空白处展开完整明细，点击柱子查看当天明细。 */
@Composable
internal fun AiUsageCards(active: Boolean) {
    val context = LocalContext.current
    val focused = LocalWindowInfo.current.isWindowFocused
    val usage = remember(context) { AiUsageStore(context) }
    val ai = remember(context) { AiStore(context) }
    var snapshot by remember(context) { mutableStateOf<AiUsageSnapshot?>(null) }
    var selectedDay by remember { mutableStateOf<AiUsageDay?>(null) }
    var showDetails by remember { mutableStateOf(false) }
    val operation = remember { AiUiOperation() }
    fun refresh() {
        operation.run("正在读取 AI 用量", block = {
            AiUsageSnapshot(usage.snapshot(), usage.daily(), ai.profiles().isNotEmpty())
        }) { response ->
            response.onSuccess { snapshot = it }
        }
    }
    LaunchedEffect(usage, active, focused, showDetails) {
        if (active && (focused || showDetails)) {
            try { usage.changes.collect { refresh() } } finally { operation.cancel() }
        }
    }
    val loaded = snapshot?.takeIf { it.configured }
    val counts = loaded?.totals ?: AiUsageTotals()
    val visibleDaily = loaded?.daily.orEmpty()
    val todayUsage = remember(visibleDaily) { visibleDaily.firstOrNull { it.day == todayIndex() } }
    Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            onClick = { selectedDay = null; showDetails = true }, showIndication = false,
            insideMargin = PaddingValues(12.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth().padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                Text("AI 用量", style = MiuixTheme.textStyles.footnote1, fontWeight = FontWeight.Medium,
                        maxLines = 1, modifier = Modifier.weight(1f))
                Icon(XIcons.ArrowRight, null, Modifier.size(12.dp), tint = MiuixTheme.colorScheme.onSurfaceVariantActions)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.Bottom) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("总 Token", style = MiuixTheme.textStyles.footnote2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                    Text(compactTokens(counts.total ?: 0L), style = MiuixTheme.textStyles.title1,
                            fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    AiUsageBars(visibleDaily, onSelect = {
                        selectedDay = it
                        showDetails = true
                    },
                            modifier = Modifier.fillMaxWidth().height(28.dp))
                    AiUsageAxis()
                }
            }
            val extra: Pair<String, Long>? = when {
                (counts.cached ?: 0L) > 0L -> "缓存" to (counts.cached ?: 0L)
                (counts.reasoning ?: 0L) > 0L -> "推理" to (counts.reasoning ?: 0L)
                else -> null
            }
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                AiUsageBar("输入", counts.input, ratio(counts.input, counts.total),
                        MiuixTheme.colorScheme.primary)
                AiUsageBar("输出", counts.output, ratio(counts.output, counts.total),
                        MiuixTheme.colorScheme.primary.copy(alpha = .6f))
                extra?.let { (title, value) ->
                    AiUsageBar(title, value, ratio(value, counts.total),
                            MiuixTheme.colorScheme.primary.copy(alpha = .35f))
                }
            }
            HorizontalDivider(
                    modifier = Modifier.fillMaxWidth(),
                    color = MiuixTheme.colorScheme.onSurfaceVariantActions.copy(alpha = .16f)
            )
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                AiMetric("平均每次", averageTokens(counts), Modifier.weight(1f))
                MetricDivider()
                AiMetric("今日", compactTokens(todayUsage?.tokens ?: 0L), Modifier.weight(1f))
                MetricDivider()
                AiMetric("日均", compactTokens(dailyAverage(visibleDaily)), Modifier.weight(1f))
            }
        }
    }
    val day = selectedDay?.let { selected -> visibleDaily.firstOrNull { it.day == selected.day } ?: selected }
    WindowDialog(show = showDetails, title = day?.let { dayTitle(it.day) } ?: "AI 用量",
            onDismissRequest = { showDetails = false },
            onDismissFinished = { if (!showDetails) selectedDay = null }) {
        XDialogForm(actions = { XDialogSingleAction("完成", onClick = { showDetails = false }) }) {
            if (day != null) {
                if (day.tokens == 0L && day.requests == 0L) {
                    XTextRow("当天没有用量记录")
                } else {
                    AiUsageGrid(listOf(
                            "总 Token" to tokens(day.tokens), "请求次数" to "${day.requests} 次",
                            "输入" to tokens(day.input), "输出" to tokens(day.output),
                            "缓存命中" to tokens(day.cached), "推理" to tokens(day.reasoning)))
                    AiSupportingText("缓存命中与推理分别包含在输入或输出里，不重复相加。")
                }
                return@XDialogForm
            }
            fun number(value: Long?) = value?.let(::tokens) ?: "0"
            val otherRequests = (counts.requests - counts.autoReplies).coerceAtLeast(0)
            val items = listOf(
                    "总 Token" to number(counts.total),
                    "输入" to number(counts.input),
                    "输出" to number(counts.output),
                    "缓存命中" to number(counts.cached),
                    "推理" to number(counts.reasoning),
                    "聊天请求" to "${counts.requests} 次",
                    "自动回复" to "${counts.autoReplies} 次",
                    "其它请求" to "$otherRequests 次",
                    "已上报" to "${counts.reported} 次",
                    "未上报" to "${counts.unreported} 次")
            AiUsageGrid(items)
            Text("只记录接口实际返回的用量；缓存命中与推理分别包含在输入或输出里，不重复相加。",
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
        }
    }
}

/** 用量总计和最近七天的明细。 */
private data class AiUsageSnapshot(
        val totals: AiUsageTotals,
        val daily: List<AiUsageDay>,
        val configured: Boolean
)

/** 明细弹窗里的两列键值对，标签靠左、数值靠右，两端与弹窗内容边界对齐。 */
@Composable
private fun AiUsageGrid(items: List<Pair<String, String>>) {
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        items.chunked(2).forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                repeat(2) { index ->
                    val item = row.getOrNull(index)
                    if (item == null) {
                        Spacer(Modifier.weight(1f))
                    } else {
                        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                            Text(item.first, style = MiuixTheme.textStyles.footnote1,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 1,
                                    modifier = Modifier.weight(1f))
                            Text(item.second, style = MiuixTheme.textStyles.body1, fontWeight = FontWeight.Bold,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.End,
                                    modifier = Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}

/** 卡片里的一列指标，数值在上、名称在下；列间用细线分隔。 */
@Composable
private fun AiMetric(title: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(value, style = MiuixTheme.textStyles.title3, fontWeight = FontWeight.Bold,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(title, style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** 指标之间的竖直细线。 */
@Composable
private fun MetricDivider() {
    VerticalDivider(
            modifier = Modifier.height(24.dp),
            color = MiuixTheme.colorScheme.onSurfaceVariantActions.copy(alpha = .16f)
    )
}

/** 一行占比进度：左侧名称、中间条形、右侧数值。 */
@Composable
private fun AiUsageBar(title: String, value: Long?, share: Float, color: Color, modifier: Modifier = Modifier) {
    val track = MiuixTheme.colorScheme.onSurfaceVariantActions.copy(alpha = .14f)
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(title, style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 1,
                modifier = Modifier.width(32.dp))
        LinearProgressIndicator(
                progress = { share.coerceIn(0f, 1f) },
                modifier = Modifier.weight(1f),
                colors = ProgressIndicatorDefaults.progressIndicatorColors(
                        foregroundColor = color,
                        backgroundColor = track
                ),
                height = 6.dp
        )
        Text(compactTokens(value ?: 0L), style = MiuixTheme.textStyles.footnote1,
                fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.End, modifier = Modifier.width(56.dp))
    }
}

/** Token 柱形，按周一至周日固定七列，柱高为当天占峰值的比例，今天那一列用主色，点击有记录的柱子查看当天明细。 */
@Composable
private fun AiUsageBars(days: List<AiUsageDay>, onSelect: (AiUsageDay) -> Unit, modifier: Modifier = Modifier) {
    val accent = MiuixTheme.colorScheme.primary
    val idle = MiuixTheme.colorScheme.onSurfaceVariantActions.copy(alpha = .2f)
    val columns = remember(days) { sevenDays(days) }
    val today = todayColumn()
    val maximum = (columns.maxOfOrNull { it?.tokens ?: 0L } ?: 0L).coerceAtLeast(1L)
    Row(
            modifier = modifier.semantics { contentDescription = "AI 用量趋势，点击柱子查看当天明细" },
            verticalAlignment = Alignment.Bottom
    ) {
        columns.forEachIndexed { index, day ->
            val interaction = remember { MutableInteractionSource() }
            BoxWithConstraints(
                    modifier = Modifier.weight(1f).fillMaxHeight().clickable(
                            interactionSource = interaction,
                            indication = null,
                            enabled = day != null
                    ) { day?.let(onSelect) },
                    contentAlignment = Alignment.BottomCenter
            ) {
                val value = day?.tokens ?: 0L
                val floor = minOf(3.dp, maxHeight)
                val fraction = if (value <= 0L) 0f
                else (value.toFloat() / maximum).coerceIn(0f, 1f)
                val barHeight = if (fraction <= 0f) floor
                else (maxHeight * fraction).coerceIn(floor, maxHeight)
                val barWidth = minOf(maxWidth * .42f, 14.dp)
                val color = if (index == today) accent else idle
                Box(
                        modifier = Modifier.width(barWidth).height(barHeight)
                                .clip(RoundedCornerShape(percent = 50))
                                .background(color)
                )
            }
        }
    }
}

/** 柱形图下方的一周单字，按周一至周日固定排列，今天那一格写作「今」并用主色。 */
@Composable
private fun AiUsageAxis() {
    val today = todayColumn()
    Row(Modifier.fillMaxWidth()) {
        WEEKDAYS.forEachIndexed { index, label ->
            Text(if (index == today) "今" else label.toString(), style = MiuixTheme.textStyles.footnote2,
                    maxLines = 1, textAlign = TextAlign.Center,
                    color = if (index == today) MiuixTheme.colorScheme.primary
                    else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.weight(1f))
        }
    }
}

/** 用量日期标题。 */
private fun dayTitle(day: Long): String =
        LocalDate.ofEpochDay(day).format(DateTimeFormatter.ofPattern("M月d日", Locale.CHINA))

/** 最近七天的用量，按周一至周日固定排列；没有记录的日子为 null。 */
private fun sevenDays(days: List<AiUsageDay>): List<AiUsageDay?> {
    val today = todayIndex()
    val column = todayColumn()
    val byDay = days.associateBy { it.day }
    return List(WEEKDAYS.length) { index ->
        byDay[today - ((column - index + WEEKDAYS.length) % WEEKDAYS.length).toLong()]
    }
}

/** 今天在周一至周日七列中的下标。 */
private fun todayColumn(): Int = LocalDate.ofEpochDay(todayIndex()).dayOfWeek.value - 1

/** 今天在用量账本里的日序号。 */
private fun todayIndex(): Long {
    val now = System.currentTimeMillis()
    return (now + TimeZone.getDefault().getOffset(now)) / 86_400_000L
}

/** 周一到周日的单字。 */
private const val WEEKDAYS = "一二三四五六日"

/** 数值占总量的比例，缺值按 0 计。 */
private fun ratio(value: Long?, total: Long?): Float {
    val part = value ?: return 0f
    val all = total ?: return 0f
    if (all <= 0) return 0f
    return (part.toFloat() / all).coerceIn(0f, 1f)
}

/** 当前区间平均每天的 Token。 */
private fun dailyAverage(days: List<AiUsageDay>): Long {
    if (days.isEmpty()) return 0L
    return days.sumOf { it.tokens } / days.size
}

/** 每次请求的平均 Token。 */
private fun averageTokens(totals: AiUsageTotals): String {
    if (totals.requests <= 0L) return "0"
    val total = totals.total ?: return "0"
    return compactTokens(total / totals.requests)
}

/** 千分位整数。 */
private fun tokens(value: Long): String = String.format(Locale.US, "%,d", value)

/** 过长时压缩成 K/M/B，保留一位小数。 */
private fun compactTokens(value: Long): String = when {
    value < 10_000 -> tokens(value)
    value < 1_000_000 -> String.format(Locale.US, "%.1f K", value / 1_000.0)
    value < 1_000_000_000 -> String.format(Locale.US, "%.1f M", value / 1_000_000.0)
    else -> String.format(Locale.US, "%.1f B", value / 1_000_000_000.0)
}
