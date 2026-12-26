package com.x.api

import java.util.Locale

/**
 * 接口触发匹配与参数解析，不依赖宿主状态。
 *
 * 关键词可写「前缀{参数名}」：如 `点歌{歌名}`、`点歌{歌名}{歌手}`。命中后关键词后面的文字按空白/逗号等分段，
 * 依次填给参数；没写占位的关键词把后面内容按「使用时填写」参数顺序填入，没取到内容的参数不传。
 */
internal object ApiTrigger {
    private val leadMentions = Regex("^(?:@[^\\s\\u2005@]+[\\s\\u2005]*)+")
    private val templatePattern = Regex("^(.+?)((?:\\{[^{}]+\\})+)$")
    private val placeholder = Regex("\\{([^{}]+)\\}")
    private val argTrim = charArrayOf(' ', '\t', '\n', '\r', '\u2005', '\u3000',
            '：', ':', '，', ',', '。', '.', '；', ';', '、', '！', '!', '？', '?', '~', '～', '-', '—')
    private val keywordSplits = charArrayOf('\n', '\r', '/', ',', '，', ';', '；')
    private val segmentSplits = charArrayOf(' ', '\t', '\n', '\r', '\u2005', '\u3000', ',', '，', ';', '；', '、', '|')

    /** 一次触发命中的关键词与捕获的参数。 */
    data class Match(val keyword: String, val params: Map<String, String> = emptyMap())

    private data class Hit(val keyword: String, val rest: String, val params: Map<String, String>)

    /** 规范化关键词：去空白、去空项、去重，保持填写顺序。 */
    fun keywords(raw: List<String>): List<String> =
            raw.map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    /** 配置界面用 /、逗号、分号或换行分隔关键词。 */
    fun parseKeywords(text: String): List<String> =
            keywords(text.split(*keywordSplits))

    /** 解析 `前缀{参数名}{参数名2}...` 形式的关键词；普通关键词返回 null。 */
    fun template(keyword: String): Pair<String, List<String>>? {
        val text = keyword.trim()
        val match = templatePattern.matchEntire(text) ?: return null
        val prefix = match.groupValues[1].trim()
        val names = placeholder.findAll(match.groupValues[2]).map { it.groupValues[1].trim() }.toList()
        if (prefix.isEmpty() || names.isEmpty() || names.any { it.isEmpty() } || names.distinct().size != names.size) return null
        return prefix to names
    }

    /** 校验关键词模板与参数是否匹配，返回错误文案或 null。 */
    fun validateKeywords(keywords: List<String>, parameters: List<ApiParameter>): String? {
        val inputs = parameters.filter { it.source == ApiSource.INPUT }.map { it.name.trim() }.toSet()
        for (raw in keywords) {
            val keyword = raw.trim()
            if (!keyword.contains('{') && !keyword.contains('}')) continue
            val parsed = template(keyword) ?: return "触发关键词占位格式应为 前缀{参数名}：$keyword"
            val missing = parsed.second.firstOrNull { it !in inputs }
            if (missing != null) return "触发关键词里的 {$missing} 需要对应一个使用时填写的参数"
        }
        return null
    }

    /** 消息正文：去掉群消息的发送者前缀与开头的 @昵称。 */
    fun body(content: String, group: Boolean): String {
        val raw = if (group) content.substringAfter(":\n", content) else content
        return raw.trimStart().replace(leadMentions, "").trim()
    }

    fun matches(profile: ApiProfile, text: String, group: Boolean, atMe: Boolean, talker: String = ""): Boolean =
            match(profile, text, group, atMe, talker) != null

    /**
     * 命中时返回关键词与捕获的参数，没取到内容的参数不在返回里、不传给接口：
     * - 关键词带 `{参数}` 占位时，后面的内容分段填给占位参数；
     * - 关键词不带占位时，后面内容按「使用时填写」参数顺序分段填入；
     * - 「@我」填了关键词时，需要 @我 且命中关键词才触发。
     */
    fun match(profile: ApiProfile, text: String, group: Boolean, atMe: Boolean, talker: String = ""): Match? {
        if (!profile.enabled || profile.trigger == ApiTriggerMode.OFF) return null
        if (profile.triggerTalkers.isEmpty() || talker !in profile.triggerTalkers) return null
        val at = group && atMe
        val hit = keywordHit(profile.keywords, text)
        val matched = when (profile.trigger) {
            ApiTriggerMode.KEYWORD -> hit != null
            ApiTriggerMode.AT -> at && (profile.keywords.none { it.isNotBlank() } || hit != null)
            ApiTriggerMode.AT_KEYWORD -> at || hit != null
            ApiTriggerMode.OFF -> false
        }
        if (!matched) return null
        return when {
            hit != null && hit.params.isNotEmpty() -> Match(hit.keyword, hit.params)
            hit != null && hit.rest.isNotEmpty() -> Match(hit.keyword, positional(profile, hit.rest))
            hit != null -> Match(hit.keyword)
            else -> Match("", positional(profile, text.trim()))
        }
    }

    /** 把关键词后的内容按「使用时填写」参数顺序分段填入，未取到的参数不占位。 */
    private fun positional(profile: ApiProfile, rest: String): Map<String, String> {
        if (rest.isEmpty()) return emptyMap()
        val names = profile.parameters.filter { it.source == ApiSource.INPUT }.map { it.name.trim() }.filter { it.isNotEmpty() }
        if (names.isEmpty()) return emptyMap()
        val values = segments(rest, names.size)
        return names.mapIndexedNotNull { index, name -> values.getOrNull(index)?.takeIf { it.isNotEmpty() }?.let { name to it } }.toMap()
    }

    /** 任一关键词命中即可，匹配时忽略大小写；多个命中取最早出现、同位置取较长或带参数模板。 */
    private fun keywordHit(keywords: List<String>, text: String): Hit? {
        if (text.isEmpty()) return null
        val lower = text.lowercase(Locale.ROOT)
        var best: Hit? = null
        var bestStart = -1
        var bestEnd = -1
        for (raw in keywords) {
            val keyword = raw.trim()
            if (keyword.isEmpty()) continue
            val parsed = template(keyword)
            val literal = parsed?.first ?: keyword
            val needle = literal.lowercase(Locale.ROOT)
            val index = lower.indexOf(needle)
            if (index < 0) continue
            val end = index + needle.length
            val rest = remainder(text, end)
            val params = if (parsed == null) emptyMap() else {
                val values = segments(rest, parsed.second.size)
                parsed.second.mapIndexedNotNull { position, name ->
                    values.getOrNull(position)?.takeIf { it.isNotEmpty() }?.let { name to it }
                }.toMap()
            }
            val current = Hit(keyword, rest, params)
            val better = best == null || index < bestStart || index == bestStart && (
                    end > bestEnd || end == bestEnd && current.params.isNotEmpty() && best.params.isEmpty())
            if (better) {
                best = current
                bestStart = index
                bestEnd = end
            }
        }
        return best
    }

    /** 按给定数量把关键词后的内容分段：前 N-1 段取首个分隔片段，最后一段保留剩余全文。 */
    fun segments(text: String, count: Int): List<String> {
        if (count <= 0) return emptyList()
        if (count == 1) return listOf(text.trim())
        val result = ArrayList<String>(count)
        var rest = text.trimStart { it in segmentSplits || it in argTrim }
        for (i in 0 until count - 1) {
            val cut = rest.indexOfFirst { it in segmentSplits || it in argTrim }
            if (cut < 0) {
                result.add(rest.trim())
                while (result.size < count) result.add("")
                return result
            }
            result.add(rest.substring(0, cut).trim())
            rest = rest.substring(cut + 1).trimStart { it in segmentSplits || it in argTrim }
        }
        result.add(rest.trim())
        return result
    }

    private fun remainder(text: String, end: Int): String {
        if (end >= text.length) return ""
        var start = end
        while (start < text.length && text[start] in argTrim) start++
        var stop = text.length
        while (stop > start && text[stop - 1] in argTrim) stop--
        return text.substring(start, stop)
    }

    fun hit(keywords: List<String>, text: String): Boolean =
            keywordHit(keywords, text) != null

    /** 为触发调用生成参数：只带消息里取到内容的「使用时填写」参数。 */
    fun inputs(profile: ApiProfile, params: Map<String, String> = emptyMap()): Map<String, String> =
            profile.parameters.filter { it.source == ApiSource.INPUT }.mapNotNull { field ->
                params[field.name.trim()]?.let { field.id to it }
            }.toMap()
}
