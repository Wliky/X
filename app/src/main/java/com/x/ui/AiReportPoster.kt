package com.x.ui

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import com.x.ai.AiDigestTopic
import com.x.ai.AiMessageKind
import com.x.ai.AiSummaryDigest
import com.x.ai.AiSummaryDocument
import com.x.ai.AiSummaryStats

/** 双栏总结图：固定槽位、内容决定高度，两栏各自排到底。 */
internal object AiReportPoster {
    const val WIDTH = 1320
    private const val PAD = 40
    private const val GAP = 20
    private const val RIGHT = 420
    private const val LEFT = WIDTH - PAD * 2 - RIGHT - GAP
    private const val CX = 28
    private const val CY = 24
    private const val TITLE = 21f
    private const val HEAD = 66
    private const val FOOT = 24

    internal val TOPIC_COLORS = intArrayOf(0xFF4A7DFF.toInt(), 0xFF7B7BFF.toInt(), 0xFFE9A13B.toInt(), 0xFF2FB1A3.toInt(),
            0xFFEF7D8E.toInt(), 0xFF5B8DFF.toInt(), 0xFF39B58A.toInt(), 0xFFB07BFF.toInt(), 0xFFE2725B.toInt())
    private val TEAL = 0xFF2FB1A3.toInt()
    private val AMBER = 0xFFE9A13B.toInt()
    private val ROSE = 0xFFEF7D8E.toInt()
    private val VIOLET = 0xFF7B7BFF.toInt()
    private val GREEN = 0xFF39B58A.toInt()
    private val BLUE = 0xFF5B8DFF.toInt()

    /** 卡片：正文按自身排版绘制，高度可变；[taller] 只加底部留白，不动内容位置。 */
    internal class Card(val width: Int, val height: Int, private val body: (Canvas, Int) -> Unit) {
        fun draw(canvas: Canvas) = body(canvas, height)

        /** 补高到 [target]：多出的高度留成卡片底部空白，用于把较短的一列补齐。 */
        fun taller(target: Int): Card = if (target <= height) this else Card(width, target, body)
    }

    class Poster internal constructor(val width: Int, val height: Int, private val cards: List<Triple<Int, Int, Card>>,
                                      private val background: Int) {
        fun draw(canvas: Canvas) {
            canvas.drawColor(background)
            for ((x, y, card) in cards) {
                canvas.save()
                canvas.translate(x.toFloat(), y.toFloat())
                canvas.clipRect(0, 0, card.width, card.height)
                card.draw(canvas)
                canvas.restore()
            }
        }
    }

    private class Pen(val colors: AiReportColors) {
        val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        val text = TextPaint(Paint.ANTI_ALIAS_FLAG)
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        var canvas: Canvas = Canvas()

        fun layout(value: String, width: Int, size: Float, color: Int, bold: Boolean = false,
                   lineHeight: Float = 1.55f): StaticLayout {
            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = size; this.color = color; typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            }
            return StaticLayout.Builder.obtain(value, 0, value.length, paint, width.coerceAtLeast(24))
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL).setIncludePad(false)
                    .setLineSpacing(size * (lineHeight - 1f), 1.06f).build()
        }

        private fun prepare(size: Float, color: Int, bold: Boolean, align: Paint.Align) {
            text.textSize = size; text.color = color
            text.typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            text.textAlign = align
        }

        /** 顶部对齐：y 是文字框上沿。 */
        fun label(value: String, x: Float, y: Float, size: Float, color: Int, bold: Boolean = false,
                  align: Paint.Align = Paint.Align.LEFT) {
            if (value.isEmpty()) return
            prepare(size, color, bold, align)
            canvas.drawText(value, x, y - text.fontMetrics.ascent, text)
        }

        /** 中线对齐：centerY 是文字视觉中线，用于图标、色点、进度条同行。 */
        fun mid(value: String, x: Float, centerY: Float, size: Float, color: Int, bold: Boolean = false,
                align: Paint.Align = Paint.Align.LEFT) {
            if (value.isEmpty()) return
            prepare(size, color, bold, align)
            val metrics = text.fontMetrics
            canvas.drawText(value, x, centerY - (metrics.ascent + metrics.descent) / 2f, text)
        }

        fun width(value: String, size: Float, bold: Boolean = false): Float {
            prepare(size, Color.BLACK, bold, Paint.Align.LEFT)
            return text.measureText(value)
        }

        fun ellipsize(value: String, size: Float, maxWidth: Float, bold: Boolean = false): String {
            prepare(size, Color.BLACK, bold, Paint.Align.LEFT)
            return TextUtils.ellipsize(value, text, maxWidth.coerceAtLeast(8f), TextUtils.TruncateAt.END).toString()
        }

        fun draw(value: StaticLayout, x: Float, y: Float) {
            canvas.save(); canvas.translate(x, y); value.draw(canvas); canvas.restore()
        }

        fun round(x: Float, y: Float, w: Float, h: Float, r: Float, color: Int) {
            fill.shader = null
            fill.color = color
            canvas.drawRoundRect(x, y, x + w, y + h, r, r, fill)
        }
    }

    /** 单行文字的视觉中线（相对布局顶部）。 */
    private fun StaticLayout.lineCenter(line: Int): Float {
        val metrics = paint.fontMetrics
        return getLineBaseline(line) + (metrics.ascent + metrics.descent) / 2f
    }

    private fun tint(color: Int, alpha: Float): Int = Color.argb((alpha * 255).toInt(),
            Color.red(color), Color.green(color), Color.blue(color))

    private fun blend(base: Int, over: Int, ratio: Float): Int = Color.argb(255,
            (Color.red(base) * (1 - ratio) + Color.red(over) * ratio).toInt(),
            (Color.green(base) * (1 - ratio) + Color.green(over) * ratio).toInt(),
            (Color.blue(base) * (1 - ratio) + Color.blue(over) * ratio).toInt())

    private const val GLYPH_LIST = 0
    private const val GLYPH_HASH = 1
    private const val GLYPH_CHECK = 2
    private const val GLYPH_BARS = 3
    private const val GLYPH_PEOPLE = 4
    private const val GLYPH_QUOTE = 5
    private const val GLYPH_CLOCK = 6
    private const val GLYPH_BUBBLE = 7

    private val glyphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2.2f; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }

    private fun glyph(canvas: Canvas, cx: Float, cy: Float, kind: Int, color: Int, scale: Float = 1f) {
        val paint = glyphPaint
        paint.color = color
        val s = scale
        when (kind) {
            GLYPH_LIST -> {
                canvas.drawLine(cx - 6 * s, cy - 5 * s, cx + 6 * s, cy - 5 * s, paint)
                canvas.drawLine(cx - 6 * s, cy, cx + 4 * s, cy, paint)
                canvas.drawLine(cx - 6 * s, cy + 5 * s, cx + 2 * s, cy + 5 * s, paint)
            }
            GLYPH_HASH -> {
                canvas.drawLine(cx - 3 * s, cy - 7 * s, cx - 4.5f * s, cy + 7 * s, paint)
                canvas.drawLine(cx + 4 * s, cy - 7 * s, cx + 2.5f * s, cy + 7 * s, paint)
                canvas.drawLine(cx - 7 * s, cy - 2.5f * s, cx + 7 * s, cy - 2.5f * s, paint)
                canvas.drawLine(cx - 7 * s, cy + 2.5f * s, cx + 7 * s, cy + 2.5f * s, paint)
            }
            GLYPH_CHECK -> {
                val path = android.graphics.Path()
                path.moveTo(cx - 6.5f * s, cy)
                path.lineTo(cx - 2 * s, cy + 5 * s)
                path.lineTo(cx + 6.5f * s, cy - 5.5f * s)
                canvas.drawPath(path, paint)
            }
            GLYPH_BARS -> {
                canvas.drawLine(cx - 6 * s, cy + 6 * s, cx - 6 * s, cy + 1 * s, paint)
                canvas.drawLine(cx, cy + 6 * s, cx, cy - 6 * s, paint)
                canvas.drawLine(cx + 6 * s, cy + 6 * s, cx + 6 * s, cy - 2 * s, paint)
            }
            GLYPH_PEOPLE -> {
                canvas.drawCircle(cx, cy - 3.5f * s, 3 * s, paint)
                canvas.drawArc(RectF(cx - 6 * s, cy + 2 * s, cx + 6 * s, cy + 13 * s), 190f, 160f, false, paint)
            }
            GLYPH_QUOTE -> {
                canvas.drawLine(cx - 5 * s, cy - 4 * s, cx - 5 * s, cy + 4 * s, paint)
                canvas.drawLine(cx - 5 * s, cy - 4 * s, cx - 1 * s, cy - 4 * s, paint)
                canvas.drawLine(cx + 1.5f * s, cy - 4 * s, cx + 1.5f * s, cy + 4 * s, paint)
                canvas.drawLine(cx + 1.5f * s, cy - 4 * s, cx + 5.5f * s, cy - 4 * s, paint)
            }
            GLYPH_CLOCK -> {
                canvas.drawCircle(cx, cy, 6.5f * s, paint)
                canvas.drawLine(cx, cy - 3.6f * s, cx, cy, paint)
                canvas.drawLine(cx, cy, cx + 3 * s, cy + 1.6f * s, paint)
            }
            else -> {
                canvas.drawRoundRect(cx - 6.5f * s, cy - 5 * s, cx + 6.5f * s, cy + 2.5f * s, 3 * s, 3 * s, paint)
                canvas.drawLine(cx - 2 * s, cy + 2.5f * s, cx - 4.5f * s, cy + 6.5f * s, paint)
            }
        }
    }

    /** 卡片标题行：图标块与标题按中线对齐，返回正文起点。 */
    private fun titleRow(pen: Pen, width: Int, title: String, color: Int, note: String, kind: Int): Int {
        val top = CY.toFloat()
        val center = top + 12f
        pen.round(CX.toFloat(), top, 24f, 24f, 8f, color)
        glyph(pen.canvas, CX + 12f, center, kind, Color.WHITE, .66f)
        pen.mid(title, (CX + 34).toFloat(), center, TITLE, pen.colors.text, true)
        if (note.isNotBlank()) {
            pen.mid(note, (width - CX).toFloat(), center, 13f, pen.colors.secondary, false, Paint.Align.RIGHT)
        }
        return HEAD
    }

    /** 空槽位：没有内容时同样画出卡片和标题，并用浅色说明这一项确实为空。 */
    private fun blankCard(width: Int, title: String, color: Int, kind: Int, pen: Pen): Card {
        val height = HEAD + 56 + FOOT
        return Card(width, height) { canvas, h ->
            pen.canvas = canvas
            pen.round(0f, 0f, width.toFloat(), h.toFloat(), 24f, pen.colors.card)
            titleRow(pen, width, title, color, "", kind)
            pen.label("本时段没有这一项", CX.toFloat(), HEAD + 10f, 14f, pen.colors.secondary)
        }
    }

    private fun headerCard(document: AiSummaryDocument, pen: Pen): Card {
        val content = WIDTH - PAD * 2
        val name = pen.layout(document.title, content, 36f, pen.colors.text, true, 1.32f)
        val meta = pen.layout(document.subtitle, content, 16f, pen.colors.secondary, false, 1.4f)
        val nameWidth = pen.width(document.title, 36f, true)
        val tag = if (document.group) "群聊总结" else "单聊总结"
        val tagWidth = pen.width(tag, 13f) + 20f
        val inline = document.title.length <= 20 && name.lineCount == 1 && nameWidth + 14 + tagWidth <= content - 140
        val tagRow = if (inline) 0 else 32
        val height = name.height + 8 + tagRow + meta.height
        val accent = pen.colors.accent
        return Card(content, height) { canvas, _ ->
            pen.canvas = canvas
            pen.draw(name, 0f, 0f)
            val tagTop = if (inline) 12f else name.height + 8f
            val bx = if (inline) nameWidth + 14f else 0f
            pen.round(bx, tagTop, tagWidth, 26f, 8f, tint(accent, .1f))
            pen.mid(tag, bx + 10f, tagTop + 13f, 13f, accent)
            pen.draw(meta, 0f, name.height + 8 + tagRow.toFloat())
        }
    }

    /** 一句话结论：整行气泡加左侧竖条。 */
    private fun summaryCard(digest: AiSummaryDigest, pen: Pen): Card? {
        if (digest.headline.isBlank()) return null
        val content = WIDTH - PAD * 2
        val body = pen.layout(digest.headline, content - 66, 20f, pen.colors.text, false, 1.6f)
        val height = body.height + 48
        val accent = pen.colors.accent
        return Card(content, height) { canvas, h ->
            pen.canvas = canvas
            pen.round(0f, 0f, content.toFloat(), h.toFloat(), 22f, blend(pen.colors.card, accent, .12f))
            pen.round(26f, 22f, 4f, (h - 44f), 2f, accent)
            pen.draw(body, 46f, 24f)
        }
    }

    private fun metricCards(stats: AiSummaryStats?, digest: AiSummaryDigest, pen: Pen): List<Card> {
        val gap = 14
        val width = (WIDTH - PAD * 2 - gap * 3) / 4
        val peak = stats?.hours?.maxOrNull() ?: 0L
        val values = listOf(Triple("消息总数", stats?.messages?.toString().orEmpty(), ""),
                Triple("发言人数", stats?.participants?.toString().orEmpty(), "人"),
                Triple("核心话题", digest.topics.size.toString(), "个"),
                Triple("单小时峰值", if (stats == null) "" else peak.toString(), "条"))
        val icons = intArrayOf(pen.colors.accent, VIOLET, TEAL, AMBER)
        val metricGlyphs = intArrayOf(GLYPH_BUBBLE, GLYPH_PEOPLE, GLYPH_HASH, GLYPH_CLOCK)
        return values.mapIndexed { index, (title, value, unit) ->
            Card(width, 96) { canvas, h ->
                pen.canvas = canvas
                pen.round(0f, 0f, width.toFloat(), h.toFloat(), 20f, pen.colors.card)
                pen.round(16f, 26f, 44f, 44f, 14f, tint(icons[index], .12f))
                glyph(canvas, 38f, 48f, metricGlyphs[index], icons[index], 1.05f)
                pen.mid(value, 74f, 44f, 30f, pen.colors.text, true)
                if (unit.isNotBlank()) {
                    pen.mid(unit, 74f + pen.width(value, 30f, true) + 3f, 48f, 14f, pen.colors.secondary, true)
                }
                pen.mid(title, 74f, 77f, 12.5f, pen.colors.secondary)
            }
        }
    }

    /** 核心摘要：竖线加节点的时间线，节点与首行文字中线对齐。 */
    private fun keysCard(digest: AiSummaryDigest, pen: Pen): Card {
        if (digest.keys.isEmpty()) return blankCard(LEFT, "核心摘要", pen.colors.accent, GLYPH_LIST, pen)
        val content = LEFT - CX * 2
        val rows = digest.keys.map { pen.layout(it, content - 26, 17.5f, pen.colors.text, false, 1.58f) }
        val rowGap = 14
        val bodyHeight = rows.sumOf { it.height } + rowGap * (rows.size - 1)
        val height = HEAD + bodyHeight + FOOT
        val tops = ArrayList<Float>(rows.size)
        var cursor = HEAD.toFloat()
        rows.forEach { tops.add(cursor); cursor += it.height + rowGap }
        val centers = rows.mapIndexed { index, layout -> tops[index] + layout.lineCenter(0) }
        val lineX = CX + 6f
        val accent = pen.colors.accent
        return Card(LEFT, height) { canvas, h ->
            pen.canvas = canvas
            pen.round(0f, 0f, LEFT.toFloat(), h.toFloat(), 24f, pen.colors.card)
            titleRow(pen, LEFT, "核心摘要", accent, "", GLYPH_LIST)
            if (centers.size > 1) {
                pen.round(lineX - 1f, centers.first(), 2f, centers.last() - centers.first(), 1f, tint(accent, .2f))
            }
            rows.forEachIndexed { index, layout ->
                pen.round(lineX - 6f, centers[index] - 6f, 12f, 12f, 6f, pen.colors.card)
                pen.fill.color = accent
                canvas.drawCircle(lineX, centers[index], 4f, pen.fill)
                pen.draw(layout, (CX + 24).toFloat(), tops[index])
            }
        }
    }

    private fun topicsCard(digest: AiSummaryDigest, pen: Pen): Card {
        if (digest.topics.isEmpty()) return blankCard(LEFT, "主要话题", TEAL, GLYPH_HASH, pen)
        val content = LEFT - CX * 2
        val gap = 8
        val rowHeight = 42
        val nameWidth = 150
        val height = HEAD + digest.topics.size * rowHeight + (digest.topics.size - 1) * gap + FOOT
        return Card(LEFT, height) { canvas, h ->
            pen.canvas = canvas
            pen.round(0f, 0f, LEFT.toFloat(), h.toFloat(), 24f, pen.colors.card)
            titleRow(pen, LEFT, "主要话题", TEAL, "共 ${digest.topics.size} 个", GLYPH_HASH)
            digest.topics.forEachIndexed { index, topic: AiDigestTopic ->
                val color = TOPIC_COLORS[index % TOPIC_COLORS.size]
                val y = (HEAD + index * (rowHeight + gap)).toFloat()
                val center = y + rowHeight / 2f
                pen.round(CX.toFloat(), y, content.toFloat(), rowHeight.toFloat(), 14f, tint(color, .07f))
                pen.mid("${index + 1}", (CX + 14).toFloat(), center, 12f, color, true)
                val nameX = (CX + 32).toFloat()
                pen.mid(pen.ellipsize(topic.name, 14.5f, nameWidth.toFloat(), true), nameX, center, 14.5f, color, true)
                val right = (CX + content - 14).toFloat()
                val count = topic.count?.let { "$it 条" }
                val countWidth = if (count == null) 0f else pen.width(count, 12f, true)
                if (count != null) pen.mid(count, right, center, 12f, pen.colors.text, true, Paint.Align.RIGHT)
                val summaryX = nameX + nameWidth + 10f
                val summaryRight = right - countWidth - 12f
                if (topic.summary.isNotBlank() && summaryRight > summaryX) {
                    pen.mid(pen.ellipsize(topic.summary, 12.5f, summaryRight - summaryX), summaryX, center, 12.5f,
                            pen.colors.text)
                }
            }
        }
    }

    private fun factsCard(digest: AiSummaryDigest, pen: Pen): Card {
        val facts = digest.facts
        if (facts.isEmpty()) return blankCard(LEFT, "重要事项", GREEN, GLYPH_CHECK, pen)
        val content = LEFT - CX * 2
        val gap = 12
        val width = (content - gap * (facts.size - 1)) / facts.size
        val bodies = facts.map { pen.layout(it.body, width - 32, 13.5f, pen.colors.text, false, 1.6f) }
        val tallest = bodies.maxOf { it.height }
        // 三块内容按最高的一块固定高度。
        val blockHeight = 44 + tallest + 16
        val height = HEAD + blockHeight + FOOT
        val palette = intArrayOf(TEAL, AMBER, ROSE)
        return Card(LEFT, height) { canvas, h ->
            pen.canvas = canvas
            pen.round(0f, 0f, LEFT.toFloat(), h.toFloat(), 24f, pen.colors.card)
            titleRow(pen, LEFT, "重要事项", GREEN, "", GLYPH_CHECK)
            facts.forEachIndexed { index, fact ->
                val color = palette[index % palette.size]
                val x = (CX + index * (width + gap)).toFloat()
                val y = HEAD.toFloat()
                pen.round(x, y, width.toFloat(), blockHeight.toFloat(), 16f, tint(color, .07f))
                pen.fill.color = color
                canvas.drawCircle(x + 16f, y + 22f, 3.5f, pen.fill)
                pen.mid(pen.ellipsize(fact.title, 15f, (width - 40).toFloat(), true), x + 27f, y + 22f, 15f, color, true)
                pen.draw(bodies[index], x + 16f, y + 44f)
            }
        }
    }

    private fun typeRows(stats: AiSummaryStats?): List<Triple<String, Long, Int>> {
        val otherTitle = AiMessageKind.OTHER.title
        val raw = stats?.types().orEmpty().filter { it.second > 0 }
        val other = raw.firstOrNull { it.first == otherTitle }?.second ?: 0L
        val all = raw.filter { it.first != otherTitle }.sortedByDescending { it.second }
        if (all.isEmpty() && other <= 0) return emptyList()
        val common = AiMessageKind.COMMON.map { it.title }
        val kept = LinkedHashMap<String, Long>()
        if (all.size <= common.size + 1) {
            all.forEach { kept[it.first] = it.second }
        } else {
            // 常用类型即使条数少也单独占一行，其余按条数补位，剩下的并入「其他」。
            common.forEach { title -> all.firstOrNull { it.first == title }?.let { kept[title] = it.second } }
            all.forEach { if (kept.size < common.size && !kept.containsKey(it.first)) kept[it.first] = it.second }
        }
        val rest = all.filter { !kept.containsKey(it.first) }.sumOf { it.second } + other
        val rows = kept.entries.mapIndexed { index, entry ->
            Triple(entry.key, entry.value, TOPIC_COLORS[index % TOPIC_COLORS.size])
        }
        return if (rest > 0) rows + Triple(otherTitle, rest, 0xFFB9C2D4.toInt()) else rows
    }

    /** 消息构成圆环、两列图例与全宽时段柱图。 */
    private fun chartsCard(stats: AiSummaryStats?, pen: Pen): Card {
        val types = typeRows(stats)
        if (stats == null || types.isEmpty()) return blankCard(LEFT, "数据分析", pen.colors.accent, GLYPH_BARS, pen)
        val total = types.sumOf { it.second }.coerceAtLeast(1)
        val content = LEFT - CX * 2
        val donut = 152
        val ringTop = HEAD.toFloat()
        val legendX = CX + donut + 28
        val columnWidth = (content - donut - 28) / 2
        val rowsPerColumn = (types.size + 1) / 2
        val legendTop = ringTop + (176 - rowsPerColumn * 30) / 2f
        val barsTop = ringTop + 176 + 18
        val plotTop = barsTop + 26
        val plotHeight = 104f
        val baseline = plotTop + plotHeight
        val height = (baseline + 40).toInt()
        val maxHour = (stats.hours.maxOrNull() ?: 0).coerceAtLeast(1)
        val peakHour = stats.hours.withIndex().maxByOrNull { it.value }?.index ?: 0
        return Card(LEFT, height) { canvas, h ->
            pen.canvas = canvas
            pen.round(0f, 0f, LEFT.toFloat(), h.toFloat(), 24f, pen.colors.card)
            titleRow(pen, LEFT, "数据分析", pen.colors.accent, "近 24 小时", GLYPH_BARS)

            val ring = RectF(CX + 12f, ringTop + 12f, CX + donut - 12f, ringTop + donut - 12f)
            pen.stroke.strokeWidth = 22f
            pen.stroke.strokeCap = Paint.Cap.BUTT
            var start = -90f
            val gapAngle = if (types.size > 1) 1.8f else 0f
            types.forEach { item ->
                val sweep = 360f * item.second / total
                pen.stroke.color = item.third
                canvas.drawArc(ring, start + gapAngle / 2f, (sweep - gapAngle).coerceAtLeast(.8f), false, pen.stroke)
                start += sweep
            }
            pen.mid(stats.messages.toString(), CX + donut / 2f, ringTop + 70f, 24f, pen.colors.text, true, Paint.Align.CENTER)
            pen.mid("条消息", CX + donut / 2f, ringTop + 96f, 12f, pen.colors.secondary, false, Paint.Align.CENTER)

            types.forEachIndexed { index, item ->
                val column = index / rowsPerColumn
                val row = index % rowsPerColumn
                val x = legendX + column * columnWidth
                val centerY = legendTop + 15f + row * 30f
                pen.round(x.toFloat(), centerY - 5f, 10f, 10f, 3f, item.third)
                pen.mid(pen.ellipsize(item.first, 13.5f, (columnWidth - 76).toFloat()), (x + 18).toFloat(), centerY,
                        13.5f, pen.colors.text)
                pen.mid("${item.second * 100 / total}%", (x + columnWidth - 26).toFloat(), centerY, 13.5f,
                        pen.colors.secondary, true, Paint.Align.RIGHT)
            }

            val barsX = CX.toFloat()
            val barsWidth = content.toFloat()
            pen.label("消息时段分布", barsX, barsTop, 12.5f, pen.colors.secondary)
            pen.mid("峰值 ${peakHour.toString().padStart(2, '0')}:00 · $maxHour 条", barsX + barsWidth, barsTop + 8f, 12.5f,
                    pen.colors.accent, true, Paint.Align.RIGHT)
            pen.stroke.color = tint(pen.colors.secondary, .22f); pen.stroke.strokeWidth = 1f
            for (index in 0..2) {
                val line = baseline - plotHeight * index / 2f
                canvas.drawLine(barsX, line, barsX + barsWidth, line, pen.stroke)
            }
            pen.stroke.color = tint(pen.colors.secondary, .12f)
            for (hour in 3..21 step 3) {
                val x = barsX + barsWidth * hour / 24f
                canvas.drawLine(x, plotTop, x, baseline, pen.stroke)
            }
            val slot = barsWidth / 24f
            val barWidth = (slot - 9f).coerceAtLeast(5f)
            stats.hours.take(24).forEachIndexed { hour, count ->
                if (count <= 0) return@forEachIndexed
                val center = barsX + slot * (hour + .5f)
                val barHeight = (plotHeight * (count.toFloat() / maxHour)).coerceAtLeast(3f)
                val isPeak = count == maxHour
                pen.round(center - barWidth / 2f, baseline - barHeight, barWidth, barHeight, barWidth / 3f,
                        if (isPeak) pen.colors.accent else tint(pen.colors.accent, .3f))
            }
            for (hour in 0..24 step 3) {
                pen.mid(hour.toString().padStart(2, '0'), barsX + barsWidth * hour / 24f, baseline + 16f, 11.5f,
                        pen.colors.secondary, false,
                        when (hour) { 0 -> Paint.Align.LEFT; 24 -> Paint.Align.RIGHT; else -> Paint.Align.CENTER })
            }
        }
    }

    /** 活跃成员：序号、名称、进度条、条数与占比，不带头像。 */
    private fun membersCard(source: AiSummaryStats?, pen: Pen): Card {
        val stats = source?.takeIf { it.members.isNotEmpty() }
                ?: return blankCard(RIGHT, "活跃成员", VIOLET, GLYPH_PEOPLE, pen)
        val members = stats.members
        val rankWidth = 22
        val nameWidth = 100
        val barWidth = 92
        val nameX = (CX + rankWidth + 4).toFloat()
        val barX = nameX + nameWidth + 10f
        val countRight = (RIGHT - CX - 72).toFloat()
        val rows = members.size
        val rowHeight = if (rows > 7) 34f else 38f
        val height = Math.round(HEAD + rows * rowHeight + FOOT)
        val maximum = members.first().messages.coerceAtLeast(1)
        val total = stats.messages.coerceAtLeast(1)
        return Card(RIGHT, height) { canvas, h ->
            pen.canvas = canvas
            pen.round(0f, 0f, RIGHT.toFloat(), h.toFloat(), 24f, pen.colors.card)
            titleRow(pen, RIGHT, "活跃成员", VIOLET, "前十名", GLYPH_PEOPLE)
            var y = HEAD.toFloat()
            members.forEachIndexed { index, member ->
                val center = y + rowHeight / 2f
                pen.mid("${index + 1}", CX.toFloat(), center, 13f,
                        if (index < 3) AMBER else pen.colors.secondary, index < 3)
                pen.mid(pen.ellipsize(member.name, 15f, nameWidth.toFloat()), nameX, center, 15f, pen.colors.text)
                pen.round(barX, center - 3.5f, barWidth.toFloat(), 7f, 3.5f, tint(pen.colors.secondary, .13f))
                val filled = (barWidth * (member.messages.toFloat() / maximum)).coerceAtLeast(3f)
                pen.fill.shader = LinearGradient(barX, 0f, barX + filled, 0f, pen.colors.accent, VIOLET, Shader.TileMode.CLAMP)
                pen.fill.color = Color.WHITE
                canvas.drawRoundRect(barX, center - 3.5f, barX + filled, center + 3.5f, 3.5f, 3.5f, pen.fill)
                pen.fill.shader = null
                pen.mid("${member.messages} 条", countRight, center, 12.5f, pen.colors.secondary, false, Paint.Align.RIGHT)
                pen.mid("${member.messages * 100 / total}%", (RIGHT - CX).toFloat(), center, 12.5f,
                        pen.colors.secondary, false, Paint.Align.RIGHT)
                y += rowHeight
            }
        }
    }

    /** 群聊画像：人均消息、日均消息、高峰时段、峰值占比。 */
    private fun profileCard(source: AiSummaryStats?, group: Boolean, pen: Pen): Card {
        val title = if (group) "群聊画像" else "聊天画像"
        val cells = ArrayList<Pair<String, String>>(4)
        if (source != null) {
            if (source.participants > 0) cells.add("人均消息" to "${source.messages / source.participants} 条")
            if (source.activeDays > 0 && source.messages > 0) {
                cells.add("日均消息" to "${source.messages / source.activeDays} 条")
            }
            val peak = source.hours.withIndex().maxByOrNull { it.value }
            if (peak != null && peak.value > 0) {
                cells.add("高峰时段" to "${peak.index.toString().padStart(2, '0')}:00")
                if (source.messages > 0) cells.add("峰值占比" to "${peak.value * 100 / source.messages}%")
            }
        }
        if (cells.isEmpty()) return blankCard(RIGHT, title, BLUE, GLYPH_BUBBLE, pen)
        val content = RIGHT - CX * 2
        val gap = 12
        val cellWidth = (content - gap) / 2
        val rows = (cells.size + 1) / 2
        val cellHeight = 62f
        val height = Math.round(HEAD + rows * cellHeight + (rows - 1) * gap + FOOT)
        return Card(RIGHT, height) { canvas, h ->
            pen.canvas = canvas
            pen.round(0f, 0f, RIGHT.toFloat(), h.toFloat(), 24f, pen.colors.card)
            titleRow(pen, RIGHT, title, BLUE, "", GLYPH_BUBBLE)
            cells.forEachIndexed { index, cell ->
                val x = (CX + (index % 2) * (cellWidth + gap)).toFloat()
                val y = HEAD + (index / 2) * (cellHeight + gap)
                pen.round(x, y, cellWidth.toFloat(), cellHeight, 14f, tint(pen.colors.secondary, .05f))
                pen.mid(cell.second, x + 14f, y + cellHeight / 2f - 7f, 19f, pen.colors.text, true)
                pen.mid(cell.first, x + 14f, y + cellHeight / 2f + 14f, 12f, pen.colors.secondary)
            }
        }
    }

    /** 精彩观点：与话题一致的气泡底色，左侧色条区分条目。 */
    private fun quotesCard(digest: AiSummaryDigest, pen: Pen): Card {
        if (digest.quotes.isEmpty()) return blankCard(RIGHT, "精彩观点", BLUE, GLYPH_QUOTE, pen)
        val content = RIGHT - CX * 2
        val bodies = digest.quotes.map { pen.layout(it.text, content - 40, 14.5f, pen.colors.text, false, 1.6f) }
        val textHeights = bodies.map { it.height }
        val blockHeights = textHeights.map { 14 + it + 10 + 17 + 12 }
        val gap = 12
        val height = HEAD + blockHeights.sum() + (bodies.size - 1) * gap + FOOT
        return Card(RIGHT, height) { canvas, h ->
            pen.canvas = canvas
            pen.round(0f, 0f, RIGHT.toFloat(), h.toFloat(), 24f, pen.colors.card)
            titleRow(pen, RIGHT, "精彩观点", BLUE, "", GLYPH_QUOTE)
            var y = HEAD.toFloat()
            bodies.forEachIndexed { index, body ->
                val color = TOPIC_COLORS[index % TOPIC_COLORS.size]
                val blockHeight = blockHeights[index].toFloat()
                pen.round(CX.toFloat(), y, content.toFloat(), blockHeight, 16f, tint(color, .07f))
                pen.round(CX + 10f, y + 14f, 3f, blockHeight - 28f, 1.5f, color)
                pen.draw(body, (CX + 22).toFloat(), y + 14f)
                val speaker = digest.quotes[index].speaker
                if (speaker.isNotBlank()) {
                    pen.mid(speaker, (CX + content - 14).toFloat(), y + 14 + textHeights[index] + 18f, 12.5f,
                            pen.colors.secondary, false, Paint.Align.RIGHT)
                }
                y += blockHeight + gap
            }
        }
    }

    fun build(document: AiSummaryDocument, colors: AiReportColors): Poster {
        val pen = Pen(colors)
        val digest = AiSummaryDigest.of(document)
        val header = headerCard(document, pen)
        val summary = summaryCard(digest, pen)
        val metrics = metricCards(document.stats, digest, pen)
        val keys = keysCard(digest, pen)
        val topics = topicsCard(digest, pen)
        val facts = factsCard(digest, pen)
        val charts = chartsCard(document.stats, pen)
        val members = membersCard(document.stats, pen)
        val profile = profileCard(document.stats, document.group, pen)
        val quotes = quotesCard(digest, pen)
        // 七张卡固定占位：左列核心摘要、主要话题、重要事项、数据分析，右列活跃成员、画像、精彩观点。
        val left = listOf(keys, topics, facts, charts)
        val right = listOf(members, profile, quotes)
        val placed = ArrayList<Triple<Int, Int, Card>>()
        var y = PAD
        placed.add(Triple(PAD, y, header))
        y += header.height + GAP
        if (summary != null) {
            placed.add(Triple(PAD, y, summary))
            y += summary.height + GAP
        }
        var metricX = PAD
        metrics.forEach { card ->
            placed.add(Triple(metricX, y, card))
            metricX += card.width + 14
        }
        y += (metrics.firstOrNull()?.height ?: 0) + GAP
        // 两列各自按内容向下排；较短的一列把最后一张卡补高到与另一列齐平，补出的高度留成卡片底部空白。
        fun column(cards: List<Card>) = cards.sumOf { it.height } + GAP * (cards.size - 1)
        fun fitted(cards: List<Card>, total: Int): List<Card> {
            val delta = total - column(cards)
            return if (delta <= 0) cards else cards.dropLast(1) + cards.last().taller(cards.last().height + delta)
        }
        fun place(cards: List<Card>, x: Int) {
            var top = y
            cards.forEach { card ->
                placed.add(Triple(x, top, card))
                top += card.height + GAP
            }
        }
        val columnHeight = maxOf(column(left), column(right))
        place(fitted(left, columnHeight), PAD)
        place(fitted(right, columnHeight), PAD + LEFT + GAP)
        val background = blend(colors.background, colors.text,
                if (Color.luminance(colors.background) < .5f) .12f else .045f)
        return Poster(WIDTH, y + columnHeight + PAD, placed, background)
    }
}
