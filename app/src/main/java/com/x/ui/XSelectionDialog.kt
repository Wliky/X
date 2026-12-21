package com.x.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import com.x.ui.components.XDialogActions
import com.x.ui.components.XDialogSingleAction
import com.x.ui.components.XDialogSummary
import com.x.ui.components.XTabs
import com.x.ui.components.XSearchInput
import top.yukonga.miuix.kmp.preference.RadioButtonLocation
import top.yukonga.miuix.kmp.preference.RadioButtonPreference
import top.yukonga.miuix.kmp.preference.CheckboxPreference
import top.yukonga.miuix.kmp.window.WindowDialog

/** 选择窗顶部的分类标签，与 [XChoiceOverlay.Choice.group] 对应。 */
private val categories = listOf("全部", "好友", "群聊")

/** Miuix可搜索单选与多选对话框。 */
@Composable
internal fun XSelectionDialog(
        show: Boolean, title: String, choices: List<XChoiceOverlay.Choice>, selected: Set<String>,
        multiple: Boolean = false, limit: Int = 50, searchable: Boolean = true,
        onSelect: (Set<String>) -> Unit, onDismiss: () -> Unit, onDismissFinished: () -> Unit
) {
    WindowDialog(show = show, title = title, onDismissRequest = onDismiss, onDismissFinished = onDismissFinished) {
        XSelectionContent(choices, selected, multiple, limit, searchable, onSelect, onDismiss)
    }
}

/** 搜索与选择的弹窗正文。 */
@Composable
internal fun XSelectionContent(
        choices: List<XChoiceOverlay.Choice>, selected: Set<String>, multiple: Boolean = false,
        limit: Int = 50, searchable: Boolean = true, onSelect: (Set<String>) -> Unit, onDismiss: () -> Unit,
        onBack: (() -> Unit)? = null, onCancel: (() -> Unit)? = null
) {
    var query by remember { mutableStateOf("") }
    var focused by remember { mutableStateOf(false) }
    val options = remember(choices) { choices.distinctBy { it.id } }
    var draft by remember { mutableStateOf(selected.intersect(options.map { it.id }.toSet())) }
    var warning by remember { mutableStateOf("") }
    var category by remember { mutableStateOf("全部") }
    val categorized = remember(options) { options.any { it.group == "好友" || it.group == "群聊" } }
    val keyboard = LocalSoftwareKeyboardController.current
    val listState = rememberLazyListState()
    val results = remember(query, options, category) { filterChoices(options, query, category) }
    LaunchedEffect(query, category) { listState.requestScrollToItem(0) }
    fun close() { keyboard?.hide(); onDismiss() }
    Column(Modifier.heightIn(max = 520.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        if (multiple) XDialogSummary(if (limit == Int.MAX_VALUE) "已选择 ${draft.size} 项" else "已选择 ${draft.size} / $limit")
        if (searchable) XSearchInput(query = query, onQueryChange = { query = it }, label = "搜索",
                expanded = focused, onExpandedChange = { focused = it }, onSearch = { keyboard?.hide() })
        if (categorized) XTabs(categories, categories.indexOf(category),
                onSelected = { category = categories[it] }, horizontalPadding = 0.dp)
        LazyColumn(Modifier.weight(1f, fill = false), state = listState) {
            if (results.isEmpty()) item { XDialogSummary("没有匹配项") }
            items(results, key = { it.id }) { choice ->
                if (multiple) CheckboxPreference(title = choice.title, summary = choice.summary.ifBlank { null }, checked = choice.id in draft,
                        onCheckedChange = { checked ->
                            if (checked && draft.size >= limit) warning = "最多选择 $limit 项"
                            else { draft = if (checked) draft + choice.id else draft - choice.id; warning = "" }
                        })
                else {
                    val select = { draft = setOf(choice.id); onSelect(draft); close() }
                    RadioButtonPreference(title = choice.title, summary = choice.summary.ifBlank { null },
                            selected = choice.id in draft, radioButtonLocation = RadioButtonLocation.End,
                            onClick = select)
                }
            }
        }
        if (warning.isNotEmpty()) XDialogSummary(warning)
        if (multiple) XDialogActions("确定", onPrimary = { onSelect(draft.toSet()); close() }, onClose = ::close)
        else if (onBack != null) XDialogActions("返回", onPrimary = onBack, onClose = onCancel ?: ::close, closeText = "取消")
        else XDialogSingleAction("取消", onClick = ::close)
    }
}

internal fun filterChoices(
        choices: List<XChoiceOverlay.Choice>, query: String, category: String
): List<XChoiceOverlay.Choice> {
    val terms = query.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (terms.isEmpty() && category == "全部") return choices
    return choices.filter { choice ->
        (category == "全部" || choice.group == category || choice.id.isEmpty()) &&
                terms.all { term ->
                    choice.title.contains(term, ignoreCase = true) ||
                            choice.id.contains(term, ignoreCase = true) ||
                            choice.summary.contains(term, ignoreCase = true)
                }
    }
}
