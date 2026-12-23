package com.x.feature.wechat

/** 实名校验结果的解析规则与行右侧状态。 */
object RealNameTailLogic {

    /** 行标题。 */
    const val TITLE = "实名校验"

    /** 还没查过时的占位。 */
    const val PENDING = "点击查询"

    /** 正在查询。 */
    const val QUERYING = "查询中…"

    /** 查询走完但没有拿到姓名，多为对方未实名。 */
    const val NOT_FOUND = "未查到"

    /** 通道未就绪、超时或解析失败。 */
    const val FAILED = "查询失败，点此重试"

    /** 行标题要展示的状态。 */
    sealed class State(val label: String) {
        object Pending : State(PENDING)
        object Querying : State(QUERYING)
        object NotFound : State(NOT_FOUND)
        object Failed : State(FAILED)
        class Found(value: String) : State(value)
    }

    /** 归一化姓名：只去空白与路径点，保留宿主的掩码符号与姓名间隔点。 */
    fun normalize(raw: String?): String {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return ""
        val kept = StringBuilder(text.length)
        for (char in text) {
            if (char.isWhitespace()) continue
            if (char == '.') continue
            kept.append(char)
        }
        return kept.toString()
    }

    /**
     * 能当成实名展示的姓名：非空、长度合理、含汉字、不含 ID 与路径符号。
     *
     * <p>不含汉字的串一律不接受。实测未实名时响应里会带回
     * `error` 一类的英文状态词，旧规则取尾字母会把它显示成 `r`。</p>
     */
    fun acceptable(raw: String?): String {
        val text = normalize(raw)
        if (text.isEmpty() || text.length > 16) return ""
        for (char in text) {
            if (char == '@' || char == '/' || char == ':' || char == '_' || char.isDigit()) return ""
        }
        for (char in text) {
            if (isChinese(char)) return text
        }
        return ""
    }

    /** 取姓名尾字，没有可用汉字时返回空串。 */
    fun tail(name: String?): String {
        val text = normalize(name)
        for (index in text.length - 1 downTo 0) {
            if (isChinese(text[index])) return text[index].toString()
        }
        return ""
    }

    /**
     * 展示值：宿主已脱敏的串原样保留，裸尾字或全名按字数补掩码。
     *
     * <p>掩码个数为汉字数减一，最少一个，因此 `*涛` 与 `**涛` 都能按原样呈现。</p>
     */
    fun display(raw: String?): String {
        val text = acceptable(raw)
        if (text.isEmpty()) return ""
        if (text.contains('*')) return text
        val tail = tail(text)
        if (tail.isEmpty()) return ""
        val hidden = text.count { isChinese(it) } - 1
        return "*".repeat(if (hidden < 1) 1 else hidden) + tail
    }

    /** 群昵称显示依赖模块及实名主功能的有效开关与昵称子开关。 */
    fun groupNicknameEnabled(mainEnabled: Boolean, nicknameEnabled: Boolean): Boolean =
            mainEnabled && nicknameEnabled

    /** 群昵称实名掩码前缀的替换配置。 */
    data class NicknameStyle(val replacement: String = "")

    /** 群昵称展示值：前导星号数量不区分，统一替换为一个自定义前缀。 */
    fun nicknameDisplay(raw: String?, style: NicknameStyle): String {
        val text = display(raw)
        if (text.isEmpty()) return ""
        var stars = 0
        while (stars < text.length && text[stars] == '*') stars++
        if (stars == 0) return text
        val replacement = style.replacement.trim()
        if (replacement.isEmpty()) return text
        return replacement + text.substring(stars)
    }

    /** 群昵称后缀：半角括号包裹展示值，前面留一个空格与昵称分隔。 */
    fun nicknameSuffix(
            nickname: CharSequence,
            cachedName: String?,
            enabled: Boolean,
            style: NicknameStyle = NicknameStyle()
    ): String {
        if (!enabled || nickname.isBlank()) return ""
        val name = nicknameDisplay(cachedName, style)
        if (name.isEmpty()) return ""
        val decorated = "($name)"
        return if (nickname.endsWith(decorated)) "" else " $decorated"
    }

    /** 昵称文本仍是本次绑定保存的实例与内容。 */
    fun ownsNicknameText(current: CharSequence, displayed: CharSequence, applied: CharSequence): Boolean =
            current === displayed && current.contentEquals(applied)

    /** 形状检查：等价于 [acceptable] 非空，保留旧名供调用方使用。 */
    fun looksLikeName(value: String): Boolean = acceptable(value).isNotEmpty()

    /** 行右侧的值。 */
    fun summary(state: State): String = state.label

    /** 短提示：和行标题共用前缀，避免每处各写一套文案。 */
    fun notice(message: String): String = "$TITLE：$message"

    /** 按展示值出右侧文本，空值回落到「点击查询」。 */
    fun summary(value: String): String =
            if (value.isEmpty()) summary(State.Pending) else summary(State.Found(value))

    private fun isChinese(char: Char): Boolean =
            char in '\u4E00'..'\u9FFF' || char in '\u3400'..'\u4DBF'
}
