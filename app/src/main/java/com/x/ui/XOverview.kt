package com.x.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.x.ui.components.XArrowRow
import com.x.ui.components.group
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.PressFeedbackType

/** 首页适配状态卡。 */
@Composable
internal fun HomeStatusCard(
        overview: HostOverview,
        appVersion: String,
        status: String?,
        onOpen: () -> Unit
) {
    val colors = MiuixTheme.colorScheme
    val dark = colors.surface.luminance() < 0.5f
    val background = when (overview.tone) {
        OverviewTone.ATTENTION, OverviewTone.RESTART ->
            if (dark) Color(0xFF3B2E17) else Color(0xFFFFF1D6)
        OverviewTone.READY -> if (dark) Color(0xFF1A3825) else Color(0xFFDFFAE4)
        OverviewTone.BLOCKED -> if (dark) Color(0xFF33201C) else Color(0xFFFBE9E7)
        OverviewTone.IDLE -> colors.surfaceContainer
    }
    val foreground = when (overview.tone) {
        OverviewTone.ATTENTION, OverviewTone.RESTART ->
            if (dark) Color(0xFFFFDDA3) else Color(0xFF765419)
        OverviewTone.READY -> if (dark) Color(0xFFB8E8C5) else Color(0xFF164A29)
        OverviewTone.BLOCKED -> if (dark) Color(0xFFFFB4A6) else Color(0xFF8C2F1E)
        OverviewTone.IDLE -> colors.onSurfaceContainer
    }
    val markColor = when (overview.tone) {
        OverviewTone.ATTENTION, OverviewTone.RESTART ->
            if (dark) Color(0xFFEFC16C) else Color(0xFFD99B24)
        OverviewTone.READY -> Color(0xFF36D167)
        OverviewTone.BLOCKED -> if (dark) Color(0xFFFF8A80) else Color(0xFFE5484D)
        OverviewTone.IDLE -> colors.onSurfaceVariantSummary.copy(alpha = 0.45f)
    }
    Card(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            insideMargin = PaddingValues(0.dp),
            colors = CardDefaults.defaultColors(color = background),
            onClick = onOpen,
            showIndication = true,
            pressFeedbackType = PressFeedbackType.Tilt
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth().clipToBounds()) {
            // 右侧是超出卡片的半个环，窄屏和大字号时让位给文字。
            val compact = maxWidth < 300.dp || LocalDensity.current.fontScale > 1.35f
            val markSize = (maxWidth * 0.28f).coerceIn(72.dp, 110.dp)
            Box(Modifier.fillMaxWidth()) {
                if (!compact) Box(
                        modifier = Modifier.matchParentSize().offset(x = 24.dp, y = 22.dp),
                        contentAlignment = Alignment.BottomEnd
                ) {
                    HomeStatusMark(
                            markSize = markSize,
                            color = markColor,
                            tone = overview.tone
                    )
                }
                Column(
                        modifier = Modifier.fillMaxWidth().padding(
                                start = 16.dp, top = 16.dp,
                                end = if (compact) 16.dp else markSize * 0.78f, bottom = 14.dp
                        )
                ) {
                    if (overview.tone == OverviewTone.IDLE) {
                        HomeStatusSkeleton(color = foreground)
                    } else {
                        Text(
                                text = overview.title,
                                style = MiuixTheme.textStyles.title3,
                                fontWeight = FontWeight.SemiBold,
                                color = foreground
                        )
                        Row(
                                modifier = Modifier.padding(top = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                    text = "v$appVersion",
                                    style = MiuixTheme.textStyles.footnote1,
                                    color = foreground.copy(alpha = 0.85f),
                                    modifier = Modifier.weight(1f, fill = false)
                            )
                            status?.takeIf { it.isNotBlank() }?.let {
                                HomeStatusBadge(it, foreground)
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                        Text(
                                text = overview.host.ifBlank { "宿主版本未记录" },
                                style = MiuixTheme.textStyles.footnote1,
                                color = foreground.copy(alpha = 0.85f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeStatusBadge(label: String, foreground: Color) {
    Text(
            text = label,
            style = MiuixTheme.textStyles.footnote2,
            fontWeight = FontWeight.Medium,
            color = foreground,
            modifier = Modifier
                    .background(foreground.copy(alpha = 0.12f), RoundedCornerShape(6.dp))
                    .padding(horizontal = 10.dp, vertical = 6.dp)
    )
}

/** 检查中占位：按标题、版本行、宿主行三段出骨架。 */
@Composable
private fun HomeStatusSkeleton(color: Color) {
    val transition = rememberInfiniteTransition(label = "status_skeleton")
    val pulse by transition.animateFloat(
            initialValue = 0.10f,
            targetValue = 0.22f,
            animationSpec = infiniteRepeatable(tween(900, easing = LinearEasing), RepeatMode.Reverse),
            label = "pulse"
    )
    Column {
        SkeletonBar(widthFraction = 0.40f, height = 18.dp, color = color.copy(alpha = pulse))
        Row(
                modifier = Modifier.padding(top = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            SkeletonBar(widthFraction = 0.20f, height = 14.dp, color = color.copy(alpha = pulse * 0.72f))
            SkeletonBar(widthFraction = 0.26f, height = 14.dp, color = color.copy(alpha = pulse * 0.72f))
        }
        SkeletonBar(
                widthFraction = 0.52f,
                height = 14.dp,
                color = color.copy(alpha = pulse * 0.72f),
                modifier = Modifier.padding(top = 12.dp)
        )
    }
}

@Composable
private fun SkeletonBar(
        widthFraction: Float,
        height: Dp,
        color: Color,
        modifier: Modifier = Modifier
) {
    Box(
            modifier.fillMaxWidth(widthFraction)
                    .height(height)
                    .clip(RoundedCornerShape(percent = 50))
                    .background(color)
    )
}

@Composable
private fun HomeStatusMark(markSize: Dp, color: Color, tone: OverviewTone) {
    Canvas(Modifier.size(markSize)) {
        val stroke = markSize.toPx() * 0.08f
        val center = Offset(size.width / 2f, size.height / 2f)
        val radius = (size.minDimension - stroke) / 2f
        drawCircle(color = color, radius = radius, center = center, style = Stroke(stroke))
        when (tone) {
            OverviewTone.READY -> checkGlyph(center, radius, stroke, color)
            OverviewTone.ATTENTION -> attentionGlyph(center, radius, stroke, color)
            OverviewTone.RESTART -> restartGlyph(center, radius, stroke, color)
            OverviewTone.BLOCKED -> blockedGlyph(center, radius, stroke, color)
            OverviewTone.IDLE -> loadingGlyph(center, radius, stroke, color)
        }
    }
}

/** 对勾：三段折线居中，转角圆滑。 */
private fun DrawScope.checkGlyph(center: Offset, radius: Float, stroke: Float, color: Color) {
    val path = Path().apply {
        moveTo(center.x - radius * 0.40f, center.y + radius * 0.02f)
        lineTo(center.x - radius * 0.10f, center.y + radius * 0.30f)
        lineTo(center.x + radius * 0.44f, center.y - radius * 0.30f)
    }
    drawPath(
            path = path,
            color = color,
            style = Stroke(stroke, cap = StrokeCap.Round, join = StrokeJoin.Round)
    )
}

/** 感叹号：竖杆加圆点，整体落在环心。 */
private fun DrawScope.attentionGlyph(center: Offset, radius: Float, stroke: Float, color: Color) {
    drawLine(
            color = color,
            start = Offset(center.x, center.y - radius * 0.38f),
            end = Offset(center.x, center.y + radius * 0.12f),
            strokeWidth = stroke,
            cap = StrokeCap.Round
    )
    drawCircle(
            color = color,
            radius = stroke * 0.62f,
            center = Offset(center.x, center.y + radius * 0.34f)
    )
}

/** 重启：开口朝上的圆弧，左端点顶着实心箭头。 */
private fun DrawScope.restartGlyph(center: Offset, radius: Float, stroke: Float, color: Color) {
    val arcRadius = radius * 0.44f
    drawArc(
            color = color,
            startAngle = -70f,
            sweepAngle = 250f,
            useCenter = false,
            topLeft = Offset(center.x - arcRadius, center.y - arcRadius),
            size = Size(arcRadius * 2f, arcRadius * 2f),
            style = Stroke(width = stroke, cap = StrokeCap.Round)
    )
    val unit = Offset(-1f, 0f)
    val tangent = Offset(-unit.y, unit.x)
    val across = Offset(unit.x, unit.y)
    val tip = Offset(center.x + arcRadius * unit.x, center.y + arcRadius * unit.y)
    val head = radius * 0.24f
    val base = tip - tangent * head * 0.35f
    val nose = tip + tangent * head * 0.55f
    val arrow = Path().apply {
        moveTo(nose.x, nose.y)
        lineTo(base.x + across.x * head * 0.72f, base.y + across.y * head * 0.72f)
        lineTo(base.x - across.x * head * 0.72f, base.y - across.y * head * 0.72f)
        close()
    }
    drawPath(path = arrow, color = color)
}

/** 阻断：一个叉号。 */
private fun DrawScope.blockedGlyph(center: Offset, radius: Float, stroke: Float, color: Color) {
    val arm = radius * 0.30f
    drawLine(
            color = color,
            start = Offset(center.x - arm, center.y - arm),
            end = Offset(center.x + arm, center.y + arm),
            strokeWidth = stroke,
            cap = StrokeCap.Round
    )
    drawLine(
            color = color,
            start = Offset(center.x - arm, center.y + arm),
            end = Offset(center.x + arm, center.y - arm),
            strokeWidth = stroke,
            cap = StrokeCap.Round
    )
}

/** 检查中：环内三个圆点。 */
private fun DrawScope.loadingGlyph(center: Offset, radius: Float, stroke: Float, color: Color) {
    val dot = radius * 0.085f
    val gap = radius * 0.34f
    drawCircle(color = color, radius = dot, center = Offset(center.x - gap, center.y))
    drawCircle(color = color, radius = dot, center = center)
    drawCircle(color = color, radius = dot, center = Offset(center.x + gap, center.y))
}

internal fun LazyListScope.pendingOverview(
        overview: HostOverview,
        pendingRestart: PendingRestart,
        data: DataUi,
        onRestart: () -> Unit,
        onOpenAvailability: () -> Unit,
        onOpenData: () -> Unit
) {
    if (overview.unavailable.isEmpty() && data.failedBackups == null && !pendingRestart.isPending) return
    group(key = "home_pending") {
        if (overview.unavailable.isNotEmpty()) XArrowRow(
                title = "功能可用性",
                summary = "查看异常原因与处理建议",
                icon = XIcons.Warning,
                onClick = onOpenAvailability
        )
        PendingNoteRows(pendingRestart, data, onRestart, onOpenData)
    }
}

/** 首页与可用性页共用的待处理提示：待重启、备份恢复失败。 */
@Composable
internal fun PendingNoteRows(
        pendingRestart: PendingRestart,
        data: DataUi,
        onRestart: () -> Unit,
        onOpenData: () -> Unit
) {
    if (pendingRestart.isPending) XArrowRow(
            title = pendingRestart.title,
            summary = pendingRestart.summary,
            enabled = data.operation.isEmpty(),
            icon = XIcons.Restart,
            onClick = onRestart
    )
    val failed = data.failedBackups ?: return
    XArrowRow(
            title = "$failed 条备份恢复失败",
            summary = "备份仍保留，可重新备份或清理",
            icon = XIcons.Warning,
            onClick = onOpenData
    )
}
