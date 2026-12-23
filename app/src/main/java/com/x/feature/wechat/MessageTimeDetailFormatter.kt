@file:Suppress("DEPRECATION")

package com.x.feature.wechat

import android.content.Context
import android.text.format.DateFormat as AndroidDateFormat
import android.text.format.DateUtils
import android.text.format.Time
import java.text.DateFormat as JavaDateFormat
import java.util.Date
import java.util.Locale

/** 微信时间条详情态的格式标记。 */
internal object MessageTimeDetailFormat

/** 微信时间条点击后显示的详情时间文本。 */
internal object MessageTimeDetailFormatter {
    private const val ONE_HOUR_MILLIS = 3_600_000L
    private const val SAME_YEAR_24 = "M月d日 %skk:mm"
    private const val SAME_YEAR_12 = "M月d日 %shh:mm"
    private const val CROSS_YEAR_24 = "yyyy年M月d日 %skk:mm"
    private const val CROSS_YEAR_12 = "yyyy年M月d日 %shh:mm"

    fun format(millis: Long, context: Context, period: (Context, Int) -> String): String? {
        if (millis <= 0L || millis < ONE_HOUR_MILLIS) return null
        val system = Locale.getDefault()
        if (!isSimplifiedChinese(system)) {
            val locale = if (system.language.trim() == "en") Locale.ENGLISH
            else system
            return JavaDateFormat.getDateTimeInstance(3, 3, locale).format(Date(millis))
        }
        val locale = context.resources.configuration.locales.let {
            if (it.isEmpty) Locale.getDefault() else it[0]
        }
        val target = Time().apply { set(millis) }
        val now = Time().apply { setToNow() }
        val weekday = formatPattern("E ", target)
        val is24Hour = AndroidDateFormat.is24HourFormat(context)
        val sameYear = target.year == now.year
        val template = when {
            sameYear && is24Hour -> SAME_YEAR_24
            sameYear -> SAME_YEAR_12
            is24Hour -> CROSS_YEAR_24
            else -> CROSS_YEAR_12
        }
        val argument = when {
            !is24Hour -> weekday + period(context, target.hour)
            sameYear -> weekday
            else -> ""
        }
        val formatted = String.format(locale, template, argument)
        return formatPattern(formatted, target)
    }

    private fun isSimplifiedChinese(locale: Locale): Boolean {
        if (locale.language.trim() != "zh") return false
        val script = locale.script.trim()
        if (script.equals("Hans", ignoreCase = true)) return true
        if (script.equals("Hant", ignoreCase = true)) return false
        val country = locale.country.trim().uppercase(Locale.ROOT)
        if (country == "TW" || country == "HK" || country == "MO") return false
        return country == "CN"
    }

    private fun formatPattern(pattern: CharSequence, time: Time): String {
        val out = StringBuilder(pattern.length + 8)
        var index = 0
        while (index < pattern.length) {
            val char = pattern[index]
            if (char == '\'') {
                index++
                if (index < pattern.length && pattern[index] == '\'') {
                    out.append('\'')
                    index++
                } else {
                    while (index < pattern.length && pattern[index] != '\'') {
                        out.append(pattern[index++])
                    }
                    if (index < pattern.length) index++
                }
                continue
            }
            if (!isToken(char)) {
                out.append(char)
                index++
                continue
            }
            var run = 1
            while (index + run < pattern.length && pattern[index + run] == char) run++
            out.append(token(char, run, time))
            index += run
        }
        return out.toString()
    }

    private fun isToken(char: Char): Boolean = when (char) {
        'A', 'E', 'a', 'd', 'h', 'k', 'm', 's', 'L', 'M', 'y', 'z' -> true
        else -> false
    }

    private fun token(char: Char, run: Int, time: Time): String = when (char) {
        'E' -> DateUtils.getDayOfWeekString(time.weekDay + 1, if (run >= 4) 10 else 20)
        'M', 'L' -> when {
            run >= 4 -> DateUtils.getMonthString(time.month, 10)
            run == 3 -> DateUtils.getMonthString(time.month, 20)
            else -> pad(time.month + 1, run)
        }
        'd' -> pad(time.monthDay, run)
        'y' -> if (run > 2) time.year.toString() else pad(time.year % 100, 2)
        'h' -> {
            var hour = if (time.hour == 0) 12 else time.hour
            if (hour > 12) hour -= 12
            hour.toString()
        }
        'k' -> pad(time.hour, run)
        'm' -> pad(time.minute, run)
        's' -> pad(time.second, run)
        'A', 'a' -> DateUtils.getAMPMString(if (time.hour < 12) 0 else 1)
        else -> ""
    }

    private fun pad(value: Int, width: Int): String =
            value.toString().padStart(width.coerceAtLeast(1), '0')
}
