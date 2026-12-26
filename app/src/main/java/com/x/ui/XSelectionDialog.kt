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

/** Miuix可搜索单选与多选对话框。 */
@Composable
internal fun XSelectionDialog(
        show: Boolean, title: String, choices: List<XChoiceOverlay.Choice>, selected: Set<String>,
        multiple: Boolean = false, limit: Int = 50, searchable: Boolean = true,
        onSelect: (Set<String>) -> Unit, onDismiss: () -> Unit, onDismissFinished: () -> Unit,
        friendsOnly: Boolean = false
) {
    WindowDialog(show = show, title = title, onDismissRequest = onDismiss, onDismissFinished = onDismissFinished) {
        XSelectionContent(choices, selected, multiple, limit, searchable, onSelect, onDismiss, friendsOnly = friendsOnly)
    }
}

/** 搜索与选择的弹窗正文。 */
@Composable
internal fun XSelectionContent(
        choices: List<XChoiceOverlay.Choice>, selected: Set<String>, multiple: Boolean = false,
        limit: Int = 50, searchable: Boolean = true, onSelect: (Set<String>) -> Unit, onDismiss: () -> Unit,
        onBack: (() -> Unit)? = null, onCancel: (() -> Unit)? = null, friendsOnly: Boolean = false
) {
    var query by remember { mutableStateOf("") }
    var focused by remember { mutableStateOf(false) }
    val selectedAtOpen = remember { selected.toSet() }
    val options = remember(choices, multiple, friendsOnly) { selectionChoices(choices, selectedAtOpen, multiple, friendsOnly) }
    var draft by remember { mutableStateOf(selectedAtOpen.intersect(options.map { it.id }.toSet())) }
    var warning by remember { mutableStateOf("") }
    var category by remember { mutableStateOf("全部") }
    val tabs = remember(options, friendsOnly) { selectionCategories(options, friendsOnly) }
    val keyboard = LocalSoftwareKeyboardController.current
    val listState = rememberLazyListState()
    val results = remember(query, options, category) { filterChoices(options, query, category) }
    val allSelected = results.isNotEmpty() && results.all { it.id in draft }
    LaunchedEffect(query, category) { listState.requestScrollToItem(0) }
    fun close() { keyboard?.hide(); onDismiss() }
    Column(Modifier.heightIn(max = 520.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        if (multiple) XDialogSummary(if (limit == Int.MAX_VALUE) "已选择 ${draft.size} 项" else "已选择 ${draft.size} / $limit")
        if (searchable) XSearchInput(query = query, onQueryChange = { query = it }, label = "搜索",
                expanded = focused, onExpandedChange = { focused = it }, onSearch = { keyboard?.hide() })
        if (tabs.isNotEmpty()) XTabs(tabs, tabs.indexOf(category),
                onSelected = { category = tabs[it] }, horizontalPadding = 0.dp)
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
        if (multiple) XDialogActions(
                "确定",
                onPrimary = { onSelect(draft.toSet()); close() },
                onClose = ::close,
                secondaryText = when {
                    results.isEmpty() -> null
                    allSelected -> "取消全选"
                    else -> "全选"
                },
                onSecondary = {
                    if (allSelected) {
                        draft = draft - results.map { it.id }.toSet()
                        warning = ""
                    } else {
                        val (next, truncated) = toggleSelectionAll(results, draft, limit)
                        draft = next
                        warning = if (truncated) "最多选择 $limit 项" else ""
                    }
                })
        else if (onBack != null) XDialogActions("返回", onPrimary = onBack, onClose = onCancel ?: ::close, closeText = "取消")
        else XDialogSingleAction("取消", onClick = ::close)
    }
}

internal fun selectionCategories(choices: List<XChoiceOverlay.Choice>, friendsOnly: Boolean = false): List<String> {
    if (friendsOnly) return emptyList()
    val groups = choices.map { it.group }.filter { it.isNotBlank() }.distinct()
    if (groups.isEmpty()) return emptyList()
    if (groups.size == 1 && groups[0] == "好友") return emptyList()
    val ordered = listOf("好友", "群聊").filter { it in groups } + groups.filter { it != "好友" && it != "群聊" }
    return listOf("全部") + ordered
}

internal fun toggleSelectionAll(
        choices: List<XChoiceOverlay.Choice>, selected: Set<String>, limit: Int
): Pair<Set<String>, Boolean> {
    val additions = choices.filter { it.id !in selected }
    val room = if (limit == Int.MAX_VALUE) Int.MAX_VALUE else (limit - selected.size).coerceAtLeast(0)
    val accepted = additions.take(room)
    return selected + accepted.map { it.id } to (additions.size > accepted.size)
}

internal fun selectionChoices(
        choices: List<XChoiceOverlay.Choice>, selectedAtOpen: Set<String>, multiple: Boolean,
        friendsOnly: Boolean = false
): List<XChoiceOverlay.Choice> {
    val options = choices.filter { !friendsOnly || it.group == "好友" && it.id.isNotBlank() && !it.id.endsWith("@chatroom") }
            .distinctBy { it.id }
    if (friendsOnly) {
        if (!multiple) return options
        val (selected, unselected) = options.partition { it.id in selectedAtOpen }
        return selected + unselected
    }
    if (!multiple || options.none { it.group == "好友" || it.group == "群聊" }) return options
    val known = options.map { it.id }.toSet()
    val missing = (selectedAtOpen - known).filter(String::isNotBlank).map {
        XChoiceOverlay.Choice(it, it, "当前通讯录不可用，可取消选择", if (it.endsWith("@chatroom")) "群聊" else "好友")
    }
    val (selected, unselected) = (options + missing).partition { it.id in selectedAtOpen }
    return selected + unselected
}

/** 多选打开时把已选项排在前面，其余保持原顺序。 */
internal fun selectedFirstChoices(
        choices: List<XChoiceOverlay.Choice>, selected: Set<String>
): List<XChoiceOverlay.Choice> {
    val options = choices.distinctBy { it.id }
    val (chosen, rest) = options.partition { it.id in selected }
    return chosen + rest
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
