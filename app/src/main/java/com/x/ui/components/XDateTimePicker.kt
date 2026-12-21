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

/** 日期时间选择：日期、时间两段拨轮，底部显示完整时间。 */
@Composable
internal fun XDateTimePicker(value: LocalDateTime, onChange: (LocalDateTime) -> Unit) {
    var tab by remember { mutableIntStateOf(0) }
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        XTabs(listOf("日期", "时间"), tab, { tab = it }, horizontalPadding = 0.dp)
        Row(Modifier.fillMaxWidth()) {
            if (tab == 0) {
                NumberPicker(value.year, { onChange(value.withYear(it)) }, Modifier.weight(1f),
                        range = 2011..LocalDateTime.now().year + 1, visibleItemCount = 3,
                        textStyle = MiuixTheme.textStyles.main)
                NumberPicker(value.monthValue, { onChange(value.withMonth(it)) }, Modifier.weight(1f),
                        range = 1..12, label = { "${it}月" }, visibleItemCount = 3,
                        textStyle = MiuixTheme.textStyles.main)
                NumberPicker(value.dayOfMonth, { onChange(value.withDayOfMonth(it)) }, Modifier.weight(1f),
                        range = 1..YearMonth.of(value.year, value.month).lengthOfMonth(),
                        label = { "${it}日" }, visibleItemCount = 3, textStyle = MiuixTheme.textStyles.main)
            } else {
                NumberPicker(value.hour, { onChange(value.withHour(it)) }, Modifier.weight(1f),
                        range = 0..23, label = { "${it}时" }, visibleItemCount = 3)
                NumberPicker(value.minute, { onChange(value.withMinute(it)) }, Modifier.weight(1f),
                        range = 0..59, label = { "${it}分" }, visibleItemCount = 3)
                NumberPicker(value.second, { onChange(value.withSecond(it)) }, Modifier.weight(1f),
                        range = 0..59, label = { "${it}秒" }, visibleItemCount = 3)
            }
        }
        XPickerCaption(DATE_TIME_FORMAT.format(value))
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
