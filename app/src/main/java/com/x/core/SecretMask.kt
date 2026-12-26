package com.x.core

/** 错误文案与返回内容里的密钥、凭据统一替换为占位文字。 */
internal object SecretMask {
    private val bearer = Regex("(?i)bearer\\s+\\S+")
    private val named = Regex("(?i)(api[_ -]?key|access[_ -]?token|token|secret|key)(\\s*[:=]\\s*)[^\\s,;]+")
    private val sk = Regex("(?i)sk-[a-z0-9_-]{8,}")

    fun mask(text: String, key: String = "", values: List<String> = emptyList()): String {
        var result = text
        if (key.isNotBlank()) result = result.replace(key, HIDDEN)
        values.forEach { value -> if (value.isNotBlank()) result = result.replace(value, HIDDEN) }
        return result
            .replace(bearer, "Bearer $HIDDEN")
            .replace(named) { match -> "${match.groupValues[1]}${match.groupValues[2]}$HIDDEN" }
            .replace(sk, HIDDEN)
    }

    const val HIDDEN = "[已隐藏]"
}
