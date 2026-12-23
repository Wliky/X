package com.x.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import top.yukonga.miuix.kmp.basic.NumberPicker
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private val DATE_TIME_FORMAT = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")
private val TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm:ss")
private const val MIN_YEAR = 2011
private val WEEKDAYS = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")

/** 日期时间选择：日期、时间两段拨轮，日期含周几，底部显示完整时间。 */
@Composable
internal fun XDateTimePicker(value: LocalDateTime, onChange: (LocalDateTime) -> Unit) {
    var tab by remember { mutableIntStateOf(0) }
    val maxYear = maxOf(LocalDateTime.now().year + 1, value.year)
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        XTabs(listOf("日期", "时间"), tab, { tab = it }, horizontalPadding = 0.dp)
        if (tab == 0) {
            Row(Modifier.fillMaxWidth()) {
                NumberPicker(value.year, { onChange(DateTimePickerLogic.clampDate(value, year = it, maxYear = maxYear)) }, Modifier.weight(1.25f),
                        range = MIN_YEAR..maxYear, label = { "${it}年" }, visibleItemCount = 3,
                        textStyle = MiuixTheme.textStyles.main)
                NumberPicker(value.monthValue, { onChange(DateTimePickerLogic.clampDate(value, month = it, maxYear = maxYear)) }, Modifier.weight(1f),
                        range = 1..12, label = { "${it}月" }, visibleItemCount = 3,
                        textStyle = MiuixTheme.textStyles.main)
                NumberPicker(value.dayOfMonth, { onChange(DateTimePickerLogic.clampDate(value, day = it, maxYear = maxYear)) }, Modifier.weight(1f),
                        range = 1..YearMonth.of(value.year, value.month).lengthOfMonth(),
                        label = { "${it}日" }, visibleItemCount = 3, textStyle = MiuixTheme.textStyles.main)
                NumberPicker(value.dayOfWeek.value, { onChange(DateTimePickerLogic.shiftWeekday(value, it, maxYear)) }, Modifier.weight(1f),
                        range = 1..7, label = { DateTimePickerLogic.weekdayName(it) }, visibleItemCount = 3,
                        textStyle = MiuixTheme.textStyles.main)
            }
        } else {
            Row(Modifier.fillMaxWidth()) {
                NumberPicker(value.hour, { onChange(value.withHour(it)) }, Modifier.weight(1f),
                        range = 0..23, label = { "${it}时" }, visibleItemCount = 3)
                NumberPicker(value.minute, { onChange(value.withMinute(it)) }, Modifier.weight(1f),
                        range = 0..59, label = { "${it}分" }, visibleItemCount = 3)
                NumberPicker(value.second, { onChange(value.withSecond(it)) }, Modifier.weight(1f),
                        range = 0..59, label = { "${it}秒" }, visibleItemCount = 3)
            }
        }
        XPickerCaption(DateTimePickerLogic.caption(value))
    }
}

/** 日期拨轮的日期收敛与周几换算。 */
internal object DateTimePickerLogic {
    fun weekdayName(isoDayOfWeek: Int): String = WEEKDAYS[isoDayOfWeek.coerceIn(1, 7) - 1]

    fun weekdayLabel(value: LocalDateTime): String = weekdayName(value.dayOfWeek.value)

    fun caption(value: LocalDateTime): String =
            "${DATE_TIME_FORMAT.format(value)} ${weekdayLabel(value)}"

    /** 年月日变化时把日期收敛到当月天数内。 */
    fun clampDate(value: LocalDateTime, year: Int = value.year, month: Int = value.monthValue,
                  day: Int = value.dayOfMonth,
                  maxYear: Int = maxOf(LocalDateTime.now().year + 1, value.year)): LocalDateTime {
        val safeYear = year.coerceIn(MIN_YEAR, maxOf(MIN_YEAR, maxYear))
        val safeMonth = month.coerceIn(1, 12)
        val safeDay = day.coerceIn(1, YearMonth.of(safeYear, safeMonth).lengthOfMonth())
        return LocalDateTime.of(safeYear, safeMonth, safeDay, value.hour, value.minute, value.second, value.nano)
    }

    /** 以周一为一周起点，把日期调整到同一周的指定周几。 */
    fun shiftWeekday(value: LocalDateTime, weekday: Int,
                     maxYear: Int = maxOf(LocalDateTime.now().year + 1, value.year)): LocalDateTime {
        val target = value.plusDays((weekday.coerceIn(1, 7) - value.dayOfWeek.value).toLong())
        return clampDate(target, target.year, target.monthValue, target.dayOfMonth,
                maxOf(maxYear, LocalDateTime.now().year + 1, target.year))
    }
}

/** 时分秒拨轮和当前时间。 */
@Composable
internal fun XTimePicker(value: LocalTime, onChange: (LocalTime) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Row(Modifier.fillMaxWidth()) {
            NumberPicker(value.hour, { onChange(value.withHour(it)) }, Modifier.weight(1f),
                    range = 0..23, label = { "${it}时" }, visibleItemCount = 3)
            NumberPicker(value.minute, { onChange(value.withMinute(it)) }, Modifier.weight(1f),
                    range = 0..59, label = { "${it}分" }, visibleItemCount = 3)
            NumberPicker(value.second, { onChange(value.withSecond(it)) }, Modifier.weight(1f),
                    range = 0..59, label = { "${it}秒" }, visibleItemCount = 3)
        }
        XPickerCaption(TIME_FORMAT.format(value))
    }
}

@Composable
private fun XPickerCaption(text: String) {
    Text(text, modifier = Modifier.fillMaxWidth(), style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
}
