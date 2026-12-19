package com.x.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.x.ai.AiSummaryDocument
import com.x.ai.AiSummarySections
import com.x.ai.AiSummaryStats
import top.yukonga.miuix.kmp.basic.LinearProgressIndicator
import top.yukonga.miuix.kmp.basic.ProgressIndicatorDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** 与导出图片共用内容的文字总结。 */
@Composable
internal fun AiSummaryContent(document: AiSummaryDocument, modifier: Modifier = Modifier, notice: String = "") {
    val blocks = remember(document) { document.sections.flatMap(AiSummarySections::blocks) }
    LazyColumn(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item(key = "heading") {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(document.title, style = MiuixTheme.textStyles.headline2)
                AiSupportingText(document.subtitle)
            }
        }
        document.stats?.let { stats -> item(key = "stats") { AiSummaryStatsBlock(stats) } }
        itemsIndexed(blocks, key = { index, _ -> index }) { _, section ->
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!section.title.endsWith(" · 续")) Text(section.title, style = MiuixTheme.textStyles.headline2,
                        color = MiuixTheme.colorScheme.primary)
                if (section.body.isNotEmpty()) SelectionContainer { Text(section.body, style = MiuixTheme.textStyles.paragraph) }
            }
        }
        if (notice.isNotBlank()) item(key = "notice") { AiSupportingText(notice) }
    }
}

/** 真实消息统计：概况、类型分布与发言排行。 */
@Composable
private fun AiSummaryStatsBlock(stats: AiSummaryStats) {
    val types = remember(stats) { stats.types().filter { it.second > 0 } }
    val typeMaximum = (types.maxOfOrNull { it.second } ?: 1).coerceAtLeast(1)
    val members = stats.members
    val memberMaximum = (members.firstOrNull()?.messages ?: 1).coerceAtLeast(1)
    val hours = remember(stats) { stats.hours.mapIndexedNotNull { hour, count ->
        if (count == 0L) null else "${hour.toString().padStart(2, '0')}时 $count 条"
    }.joinToString(" · ") }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        AiSummaryBlockTitle("聊天概况")
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            AiStatMetric("消息总数", stats.messages.toString(), Modifier.weight(1f))
            AiStatMetric("活跃发言者", stats.participants.toString(), Modifier.weight(1f))
            AiStatMetric("最高单小时", "${stats.hours.maxOrNull() ?: 0L} 条", Modifier.weight(1f))
        }
        if (stats.unknownSenders > 0) AiSupportingText("另有 ${stats.unknownSenders} 条消息未识别发言者")
        AiSummaryBlockTitle("消息类型")
        types.chunked(if (types.size >= 4) 2 else 1).forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                row.forEach { (title, count) ->
                    AiStatBarRow(title = title, value = "$count 条",
                            fraction = count.toFloat() / typeMaximum, modifier = Modifier.weight(1f))
                }
                if (row.size == 1) Spacer(Modifier.weight(1f))
            }
        }
        if (hours.isNotBlank()) {
            AiSummaryBlockTitle("发言时段")
            AiSupportingText(hours)
        }
        if (members.isNotEmpty()) {
            AiSummaryBlockTitle("活跃发言者")
            members.forEachIndexed { index, member ->
                AiStatBarRow(title = member.name, value = "${member.messages} 条",
                        fraction = member.messages.toFloat() / memberMaximum, leading = "${index + 1}")
            }
        }
    }
}

@Composable
private fun AiSummaryBlockTitle(text: String) {
    Text(text, style = MiuixTheme.textStyles.headline2, color = MiuixTheme.colorScheme.primary)
}

@Composable
private fun AiStatMetric(title: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(value, style = MiuixTheme.textStyles.title2, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(title, style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun AiStatBarRow(title: String, value: String, fraction: Float, modifier: Modifier = Modifier,
                         leading: String? = null) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (leading != null) Text(leading, style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.primary, modifier = Modifier.width(18.dp))
            Text(title, style = MiuixTheme.textStyles.body2, modifier = Modifier.weight(1f),
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(value, style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
        }
        LinearProgressIndicator(
                progress = { fraction.coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(),
                colors = ProgressIndicatorDefaults.progressIndicatorColors(
                        foregroundColor = MiuixTheme.colorScheme.primary,
                        backgroundColor = MiuixTheme.colorScheme.onSurfaceVariantActions.copy(alpha = .25f)
                ),
                height = 4.dp
        )
    }
}
