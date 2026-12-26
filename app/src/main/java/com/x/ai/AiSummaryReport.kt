package com.x.ai

import java.time.Instant
import java.time.ZoneId

internal data class AiSummaryMember(val name: String, val messages: Long)
internal data class AiSummaryStats(val messages: Long, val participants: Int, val unknownSenders: Long,
                                   val hours: List<Long>, val members: List<AiSummaryMember>,
                                   val kinds: Map<AiMessageKind, Long> = emptyMap(), val activeDays: Int = 0) {
    fun types(): List<Pair<String, Long>> = AiMessageKind.entries.map { it.title to (kinds[it] ?: 0L) }
    fun sections(): List<AiSummarySection> = buildList {
        add(AiSummarySection("聊天概况", "消息总数 $messages 条 · 活跃发言者 $participants 人 · 活跃 $activeDays 天" +
                if (unknownSenders > 0) "\n另有 $unknownSenders 条消息未识别发言者" else ""))
        add(AiSummarySection("消息类型", types().filter { it.second > 0 }
                .joinToString(" · ") { "${it.first} ${it.second} 条" }))
        add(AiSummarySection("发言时段", hours.mapIndexedNotNull { hour, count ->
            if (count == 0L) null else "${hour.toString().padStart(2, '0')}时 $count 条"
        }.joinToString(" · ")))
        if (members.isNotEmpty()) add(AiSummarySection("活跃发言者", members.mapIndexed { index, member ->
            "${index + 1}. ${member.name} · ${member.messages} 条"
        }.joinToString("\n")))
    }
}
/** 聊天总结的文字与本地统计，用于预览与生成内置总结图片。 */
internal data class AiSummaryResult(val text: String, val stats: AiSummaryStats? = null)
internal data class AiSummarySection(val title: String, val body: String)
internal data class AiSummaryReport(val conversation: String, val range: AiTimeRange?,
                                    val text: String, val stats: AiSummaryStats?, val group: Boolean = false) {
    fun document(): AiSummaryDocument {
        return AiSummaryDocument("$conversation · 聊天总结", range?.label().orEmpty(),
                AiSummarySections.parse(text), stats, group)
    }
}
internal data class AiSummaryDocument(val title: String, val subtitle: String, val sections: List<AiSummarySection>,
                                      val stats: AiSummaryStats? = null, val group: Boolean = false) {
    fun allSections(): List<AiSummarySection> = stats?.sections().orEmpty() + sections
    fun plainText(): String = buildString {
        append(title)
        if (subtitle.isNotBlank()) append('\n').append(subtitle)
        allSections().forEach { section ->
            append("\n\n【").append(section.title).append("】")
            if (section.body.isNotEmpty()) append('\n').append(section.body)
        }
    }
}
internal data class AiConversationState(val name: String, val allowed: Boolean, val replySelected: Boolean)

/** 全类型真实统计与带宿主显示名的可读素材。 */
internal class AiSummaryCollector(private val owner: String, private val talker: String,
                                   private val name: (String, String?) -> String,
                                   private val zone: ZoneId = ZoneId.systemDefault()) {
    private val group = AiText.groupChat(talker)
    private var total = 0L
    private var unknown = 0L
    private val hours = LongArray(24)
    private val counts = LinkedHashMap<String, Long>()
    private val names = HashMap<String, String>()
    private val kinds = java.util.EnumMap<AiMessageKind, Long>(AiMessageKind::class.java)
    private val memberKinds = HashMap<String, java.util.EnumMap<AiMessageKind, Long>>()
    private val days = HashSet<java.time.LocalDate>()

    fun add(message: AiMessage): String? {
        val kind = AiMessageContent.kind(message) ?: return null
        val sender = AiMessageContent.sender(message, owner, talker)
        total++
        val time = Instant.ofEpochMilli(message.at).atZone(zone)
        hours[time.hour]++; days.add(time.toLocalDate())
        kinds[kind] = kinds.getOrDefault(kind, 0) + 1
        if (sender.isBlank()) unknown++ else {
            counts[sender] = counts.getOrDefault(sender, 0) + 1
            memberKinds.getOrPut(sender) { java.util.EnumMap(AiMessageKind::class.java) }.merge(kind, 1L, Long::plus)
        }
        val shown = if (sender.isBlank()) "群成员（身份未知）" else display(sender)
        // 统计按全类型记账，素材只上传文字、引用、链接、文件和小程序卡片的可读文字，其余媒体仅计数。
        val text = AiMessageContent.summaryText(message, group) ?: return null
        return "[${message.id} · ${AiTimeRange.format(message.at)}] $shown：$text"
    }

    /** 给模型的本地统计摘要：含每人各类型条数，便于回答「谁发了多少视频」这类问题。 */
    fun promptDigest(): String = buildString {
        val snapshot = snapshot()
        appendLine("本时段统计（本地计算，可直接引用）：")
        append("消息总数 ${snapshot.messages} 条 · 活跃发言者 ${snapshot.participants} 人 · 活跃 ${snapshot.activeDays} 天")
        if (snapshot.unknownSenders > 0) append(" · 未识别发言者 ${snapshot.unknownSenders} 条")
        appendLine()
        val typeLine = snapshot.types().filter { it.second > 0 }.joinToString(" · ") { "${it.first} ${it.second} 条" }
        if (typeLine.isNotEmpty()) appendLine("消息类型：$typeLine")
        val hourLine = snapshot.hours.mapIndexedNotNull { hour, count ->
            if (count == 0L) null else "${hour.toString().padStart(2, '0')}时 $count 条"
        }.joinToString(" · ")
        if (hourLine.isNotEmpty()) appendLine("发言时段：$hourLine")
        val ranked = counts.entries.sortedByDescending { it.value }
        if (ranked.isNotEmpty()) {
            appendLine("活跃发言者（共 ${ranked.size} 人，按消息总数排序）：")
            ranked.take(30).forEach { (id, count) ->
                val detail = memberKinds[id]?.entries?.filter { it.value > 0 }
                        ?.joinToString("、") { "${it.key.title} ${it.value} 条" }.orEmpty()
                appendLine("- ${display(id)}：共 $count 条" + if (detail.isNotEmpty()) "（$detail）" else "")
            }
            if (ranked.size > 30) appendLine("其余 ${ranked.size - 30} 人共 ${ranked.drop(30).sumOf { it.value }} 条")
        }
    }.trim()

    /** 各类型条数，供日志确认哪些内容未上传。 */
    fun kindCounts(): Map<AiMessageKind, Long> = kinds.toMap()

    private fun display(id: String): String = names.getOrPut(id) {
        name(id, talker.takeIf { group }).ifBlank { id }
    }

    fun snapshot(): AiSummaryStats = AiSummaryStats(total, counts.size, unknown, hours.toList(),
            counts.entries.sortedByDescending { it.value }.take(10).map { AiSummaryMember(display(it.key), it.value) }, kinds.toMap(), days.size)
}

/** 总结原文的分区，保留全部段落。 */
internal object AiSummarySections {
    private val heading = Regex("^(?:\\d+\\s*[.、)）]\\s*|[-*·•>]\\s+)?(?:【([^】]+)】|#{1,6}\\s+(.+?)|\\*\\*([^*]+)\\*\\*[:：]?)(?:\\s*)$")
    fun parse(text: String): List<AiSummarySection> {
        val sections = ArrayList<AiSummarySection>()
        var title = "内容概览"
        var titled = false
        val body = StringBuilder()
        fun flush() {
            if (body.isNotBlank() || titled) sections.add(AiSummarySection(title, body.toString().trim()))
            body.setLength(0)
        }
        for (line in text.lineSequence()) {
            val match = heading.matchEntire(line.trim())
            if (match != null) {
                flush()
                title = match.groupValues.drop(1).first { it.isNotBlank() }.trim()
                titled = true
            } else { if (body.isNotEmpty()) body.append('\n'); body.append(line) }
        }
        flush()
        if (sections.isEmpty() && text.isNotBlank()) sections.add(AiSummarySection("内容概览", text.trim()))
        return sections
    }

    fun blocks(section: AiSummarySection): List<AiSummarySection> {
        val blocks = ArrayList<AiSummarySection>()
        var offset = 0
        if (section.body.isEmpty()) return listOf(section)
        while (offset < section.body.length) {
            var end = minOf(offset + 1200, section.body.length)
            if (end < section.body.length) {
                val newline = section.body.lastIndexOf('\n', end)
                if (newline > offset) end = newline + 1
                if (end < section.body.length && section.body[end - 1].isHighSurrogate() && section.body[end].isLowSurrogate()) end--
            }
            blocks.add(AiSummarySection(if (offset == 0) section.title else "${section.title} · 续", section.body.substring(offset, end)))
            offset = end
        }
        return blocks
    }
}
