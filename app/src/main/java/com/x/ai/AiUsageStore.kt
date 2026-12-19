package com.x.ai

import android.content.Context
import android.content.SharedPreferences
import com.x.config.XConfig
import com.x.data.XDataStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 当前宿主的本地用量账本，按天保留最近七天。 */
internal class AiUsageStore(
        context: Context,
        private val preferences: SharedPreferences = XDataStore.preferences(
                context.applicationContext, XConfig.AI_USAGE_NAMESPACE)
) {

    fun snapshot(): AiUsageTotals = synchronized(lock) { totals(preferences.all) }

    private fun totals(values: Map<String, *>): AiUsageTotals {
        fun count(key: String): Long? = (values[key] as? Long)?.coerceAtLeast(0)
        return AiUsageTotals(count("input"), count("output"), count("total"), count("cached"), count("reasoning"),
                count("reported") ?: 0, count("unreported") ?: 0,
                count("requests") ?: 0, count("auto_replies") ?: 0)
    }

    /** 最近七天（含今天）的每日用量，缺少记录的日期为 0。 */
    fun daily(): List<AiUsageDay> = synchronized(lock) {
        val today = dayIndex(System.currentTimeMillis())
        (KEEP_DAYS - 1 downTo 0).map { offset ->
            val day = today - offset
            val values = readDay(preferences.getString(DAY_KEY + day, null))
            AiUsageDay(day, values[0], values[1], values[2], values[3], values[4], values[5])
        }
    }

    fun record(usage: AiUsage) = synchronized(lock) {
        val values = preferences.all
        val next = totals(values).add(usage)
        val editor = preferences.edit()
        listOf("input" to next.input, "output" to next.output, "total" to next.total,
                "cached" to next.cached, "reasoning" to next.reasoning,
                "reported" to next.reported, "unreported" to next.unreported).forEach { (key, value) ->
            if (value != null) editor.putLong(key, value)
        }
        putDay(editor, values, System.currentTimeMillis(), usage, 0)
        check(editor.commit()) { "AI 用量统计保存失败" }
        revision.value = revision.value + 1
    }

    fun recordRequest(autoReply: Boolean) = synchronized(lock) {
        val values = preferences.all
        val next = totals(values).addRequest(autoReply)
        val editor = preferences.edit().putLong("requests", next.requests).putLong("auto_replies", next.autoReplies)
        putDay(editor, values, System.currentTimeMillis(), null, 1)
        check(editor.commit()) { "AI 请求统计保存失败" }
        revision.value = revision.value + 1
    }

    /** 清空全部用量记录，卡片随之归零。 */
    fun clear() = synchronized(lock) {
        val editor = preferences.edit()
        preferences.all.keys.filter { it in TOTAL_KEYS || it.startsWith(DAY_KEY) }.forEach(editor::remove)
        check(editor.commit()) { "AI 用量统计清除失败" }
        revision.value = revision.value + 1
    }

    val changes = revision.asStateFlow()

    /** 累加当天用量并清理超过保留期的日期。 */
    private fun putDay(editor: SharedPreferences.Editor, values: Map<String, *>, now: Long, usage: AiUsage?, requests: Long) {
        val today = dayIndex(now)
        val key = DAY_KEY + today
        val current = readDay(values[key] as? String)
        val tokens = usage?.let { it.total ?: sum(it.input, it.output) } ?: 0
        val next = longArrayOf(
                add(current[0], tokens),
                add(current[1], requests),
                add(current[2], usage?.input ?: 0),
                add(current[3], usage?.output ?: 0),
                add(current[4], usage?.cached ?: 0),
                add(current[5], usage?.reasoning ?: 0)
        )
        editor.putString(key, next.joinToString(","))
        values.keys.filter { it.startsWith(DAY_KEY) }.forEach { old ->
            val day = old.removePrefix(DAY_KEY).toLongOrNull() ?: return@forEach
            if (day < today - KEEP_DAYS + 1) editor.remove(old)
        }
    }

    /** 当前格式为总 Token、请求、输入、输出、缓存、推理六项。 */
    private fun readDay(raw: String?): LongArray {
        val parts = raw?.split(',') ?: return LongArray(6)
        if (parts.size != 6) return LongArray(6)
        return LongArray(6) { index -> parts[index].toLongOrNull()?.coerceAtLeast(0) ?: 0 }
    }

    private fun add(first: Long, second: Long): Long =
            if (second <= 0) first else first + minOf(second, Long.MAX_VALUE - first)

    private fun dayIndex(now: Long): Long = (now + java.util.TimeZone.getDefault().getOffset(now)) / MILLIS_PER_DAY

    private fun sum(first: Long?, second: Long?): Long = when {
        first == null -> second ?: 0
        second == null -> first
        else -> first + minOf(second, Long.MAX_VALUE - first)
    }

    private companion object {
        val lock = Any()
        val revision = MutableStateFlow(0L)
        const val MILLIS_PER_DAY = 86_400_000L
        const val KEEP_DAYS = 7
        const val DAY_KEY = "d_"
        /** 账本里的汇总项，清除时与按天记录一起删除。 */
        val TOTAL_KEYS = setOf("input", "output", "total", "cached", "reasoning",
                "reported", "unreported", "requests", "auto_replies")
    }
}
