package com.x.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.x.ui.XIcons
import com.x.ui.blur.BlurredBar
import com.x.ui.blur.LocalPageBlurBackdrop
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.InputField
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.preference.SliderPreference
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.basic.TextFieldDefaults
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.blur.ProgressiveBlur
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.WindowDropdownPreference
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical

/** 带滚动联动和可选模糊背景的页面顶栏。 */
@Composable
internal fun XTopBar(
        title: String,
        scrollBehavior: ScrollBehavior,
        navigationIcon: @Composable () -> Unit = {},
        actions: @Composable RowScope.() -> Unit = {}
) {
    val backdrop = LocalPageBlurBackdrop.current
    BlurredBar(backdrop, gradient = ProgressiveBlur.Top) {
        TopAppBar(
                title = title,
                largeTitle = title,
                scrollBehavior = scrollBehavior,
                navigationIcon = navigationIcon,
                actions = actions,
                color = if (backdrop != null) Color.Transparent else MiuixTheme.colorScheme.surface
        )
    }
}

@Composable
internal fun XPage(
        scrollBehavior: ScrollBehavior,
        bottomBar: (@Composable () -> Unit)? = null,
        contentBottomPadding: Dp = 0.dp,
        topInset: Dp = 0.dp,
        listState: LazyListState = rememberLazyListState(),
        content: LazyListScope.() -> Unit
) {
    val pageBackdrop = LocalPageBlurBackdrop.current
    Column(Modifier.fillMaxSize()) {
        LazyColumn(
                state = listState,
                modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .then(
                                if (pageBackdrop != null) Modifier.layerBackdrop(pageBackdrop)
                                else Modifier
                        )
                        .overScrollVertical()
                        .nestedScroll(scrollBehavior.nestedScrollConnection),
                overscrollEffect = null,
                contentPadding = PaddingValues(
                        top = 8.dp + topInset,
                        bottom = if (bottomBar != null) 16.dp else 16.dp + contentBottomPadding
                ),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                content = content
        )
        bottomBar?.invoke()
    }
}

@Composable
internal fun XBottomBar(
        primaryText: String,
        enabled: Boolean = true,
        progress: String? = null,
        secondaryText: String? = null,
        secondaryEnabled: Boolean = true,
        onSecondary: (() -> Unit)? = null,
        onPrimary: () -> Unit
) {
    Column(
            modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        if (progress != null) {
            Text(progress, modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp), style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            XProgressBar(null, Modifier.fillMaxWidth().padding(bottom = 8.dp), height = 4.dp)
        }
        if (secondaryText != null && onSecondary != null) {
            Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                TextButton(
                        text = secondaryText,
                        enabled = secondaryEnabled,
                        onClick = onSecondary,
                        modifier = Modifier.weight(1f)
                )
                TextButton(
                        text = primaryText,
                        enabled = enabled,
                        onClick = onPrimary,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.textButtonColorsPrimary()
                )
            }
        } else {
            TextButton(
                    text = primaryText,
                    enabled = enabled,
                    onClick = onPrimary,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.textButtonColorsPrimary()
            )
        }
    }
}

/** Miuix 原生搜索框：带搜索图标与清除按钮，展开状态由调用方维护，失焦、收起键盘或返回时折叠。 */
@Composable
internal fun XSearchInput(
        query: String,
        onQueryChange: (String) -> Unit,
        label: String = "搜索",
        expanded: Boolean,
        onExpandedChange: (Boolean) -> Unit,
        onSearch: (String) -> Unit = {},
        collapseOnFocusLost: Boolean = true,
        modifier: Modifier = Modifier
) {
    val focusManager = LocalFocusManager.current
    var collapseRequested by remember { mutableStateOf(false) }
    LaunchedEffect(expanded) { if (expanded) collapseRequested = false }
    val collapse = {
        if (expanded && !collapseRequested) {
            collapseRequested = true
            focusManager.clearFocus()
            onExpandedChange(false)
        }
    }
    val navigationState = rememberNavigationEventState(NavigationEventInfo.None)
    NavigationBackHandler(
            state = navigationState,
            isBackEnabled = expanded,
            onBackCompleted = { collapse() }
    )
    val imeVisible = WindowInsets.isImeVisible
    var imeShown by remember { mutableStateOf(false) }
    LaunchedEffect(imeVisible) {
        if (imeVisible) {
            imeShown = true
        } else if (imeShown) {
            imeShown = false
            collapse()
        }
    }
    var focusedOnce by remember { mutableStateOf(false) }
    InputField(
            query = query,
            onQueryChange = { value -> if (value.isNotEmpty() || expanded) onQueryChange(value) },
            label = label,
            color = MiuixTheme.colorScheme.secondaryContainer,
            expanded = expanded,
            onExpandedChange = { value -> if (value) onExpandedChange(true) else collapse() },
            onSearch = onSearch,
            modifier = modifier.onFocusChanged { state ->
                if (state.isFocused) {
                    focusedOnce = true
                } else if (focusedOnce) {
                    focusedOnce = false
                    if (collapseOnFocusLost) collapse()
                }
            }
    )
}

internal fun LazyListScope.group(
        title: String? = null,
        key: Any? = title,
        content: @Composable ColumnScope.() -> Unit
) {
    item(key = key) {
        if (title != null) {
            SmallTitle(text = title)
        }
        Card(
                modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
        ) {
            content()
        }
    }
}

@Composable
private fun XEndValue(value: String, enabled: Boolean = true) {
    Text(
            text = value,
            style = MiuixTheme.textStyles.body2,
            color = if (enabled) MiuixTheme.colorScheme.onSurfaceVariantSummary
                    else MiuixTheme.colorScheme.disabledOnSecondaryVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
    )
}

/** 信息行：短值靠右，长值在副标题中完整展示。 */
@Composable
internal fun XInfoRow(title: String, value: String, wrap: Boolean = false, icon: ImageVector? = null) {
    val startAction: (@Composable () -> Unit)? = if (icon != null) { { XPreferenceIcon(icon) } } else null
    if (wrap) {
        BasicComponent(title = title, summary = value.ifBlank { null }, startAction = startAction)
    } else {
        BasicComponent(
                title = title,
                startAction = startAction,
                endActions = { XEndValue(value) }
        )
    }
}

@Composable
internal fun XTextRow(title: String, summary: String? = null, icon: ImageVector? = null) {
    val startAction: (@Composable () -> Unit)? = if (icon != null) { { XPreferenceIcon(icon) } } else null
    BasicComponent(title = title, summary = summary, startAction = startAction)
}

/** 页面内展开的完整使用说明。 */
@Composable
internal fun XHelpContent(text: String, summary: String = "查看使用方式", title: String = "使用说明") {
    var expanded by rememberSaveable { mutableStateOf(false) }
    XExpandRow(title, summary, XIcons.Info, expanded) { expanded = !expanded }
    if (expanded) Text(text, modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
            style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
}

@Composable
internal fun XArrowRow(
        title: String,
        summary: String? = null,
        value: String? = null,
        state: Boolean? = null,
        icon: ImageVector? = null,
        enabled: Boolean = true,
        onClick: () -> Unit
) {
    val startAction: (@Composable () -> Unit)? = if (icon != null) {
        { XPreferenceIcon(icon, enabled) }
    } else null
    val endValue = state?.let { if (it) "已开启" else "已关闭" } ?: value
    if (endValue == null) {
        ArrowPreference(
                title = title,
                summary = summary,
                onClick = onClick,
                enabled = enabled,
                startAction = startAction
        )
    } else {
        ArrowPreference(
                title = title,
                summary = summary,
                onClick = onClick,
                enabled = enabled,
                startAction = startAction,
                endActions = { XEndValue(endValue, enabled) }
        )
    }
}

/** 滑杆设置行：标题与当前值同排，下方拖动选择。 */
@Composable
internal fun XSliderRow(
        title: String,
        summary: String? = null,
        valueText: String,
        value: Float,
        valueRange: ClosedFloatingPointRange<Float>,
        steps: Int = 0,
        icon: ImageVector? = null,
        enabled: Boolean = true,
        onValueChange: (Float) -> Unit,
        onValueChangeFinished: () -> Unit = {}
) {
    SliderPreference(
            title = title, summary = summary, enabled = enabled,
            startAction = icon?.let { image -> { XPreferenceIcon(image, enabled) } },
            value = value, valueText = valueText, valueRange = valueRange, steps = steps,
            onValueChange = onValueChange, onValueChangeFinished = onValueChangeFinished
    )
}

/** 可展开行：右侧箭头随展开状态切换朝向。 */
@Composable
internal fun XExpandRow(
        title: String,
        summary: String? = null,
        icon: ImageVector? = null,
        expanded: Boolean,
        onClick: () -> Unit
) {
    val startAction: (@Composable () -> Unit)? = if (icon != null) { { XPreferenceIcon(icon) } } else null
    BasicComponent(
            title = title,
            summary = summary,
            startAction = startAction,
            endActions = {
                Icon(
                        imageVector = if (expanded) XIcons.ExpandLess else XIcons.ExpandMore,
                        contentDescription = if (expanded) "收起" else "展开",
                        tint = MiuixTheme.colorScheme.onSurfaceVariantActions,
                        modifier = Modifier.size(20.dp)
                )
            },
            onClick = onClick
    )
}

@Composable
internal fun XArrowSwitchRow(
        title: String,
        summary: String,
        checked: Boolean,
        switchEnabled: Boolean,
        icon: ImageVector? = null,
        onCheckedChange: (Boolean) -> Unit,
        onClick: () -> Unit
) {
    val direction = LocalLayoutDirection.current
    val startAction: (@Composable () -> Unit)? = if (icon != null) { { XPreferenceIcon(icon) } } else null
    BasicComponent(
            onClick = onClick,
            startAction = startAction,
            endActions = {
                Switch(
                        checked = checked,
                        onCheckedChange = onCheckedChange,
                        modifier = Modifier.padding(end = 8.dp).semantics {
                            contentDescription = "$title 开关"
                        },
                        enabled = switchEnabled
                )
                Icon(
                        imageVector = XIcons.ArrowRight,
                        contentDescription = null,
                        tint = MiuixTheme.colorScheme.onSurfaceVariantActions,
                        modifier = Modifier.align(Alignment.CenterVertically)
                                .padding(end = 12.dp)
                                .size(width = 10.dp, height = 16.dp)
                                .wrapContentSize(unbounded = true)
                                .size(width = 12.dp, height = 32.dp)
                                .graphicsLayer { scaleX = if (direction == LayoutDirection.Rtl) -1f else 1f }
                )
            }
    ) {
        Text(
                text = title,
                style = MiuixTheme.textStyles.headline1,
                fontWeight = FontWeight.Medium,
                color = if (switchEnabled) MiuixTheme.colorScheme.onBackground else MiuixTheme.colorScheme.disabledOnSurface
        )
        Text(
                text = summary,
                style = MiuixTheme.textStyles.body2,
                color = if (switchEnabled) MiuixTheme.colorScheme.onSurfaceVariantSummary
                        else MiuixTheme.colorScheme.disabledOnSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
        )
    }
}

/** 带语义图标的设置开关。 */
@Composable
internal fun XSwitchRow(
        title: String,
        summary: String? = null,
        icon: ImageVector? = null,
        checked: Boolean,
        enabled: Boolean = true,
        onCheckedChange: (Boolean) -> Unit
) {
    val startAction: (@Composable () -> Unit)? = icon?.let { image -> { XPreferenceIcon(image, enabled) } }
    BasicComponent(
            startAction = startAction,
            endActions = {
                Switch(
                        checked = checked,
                        onCheckedChange = onCheckedChange,
                        modifier = Modifier.padding(end = 16.dp).semantics {
                            contentDescription = "$title 开关"
                        },
                        enabled = enabled
                )
            }
    ) {
        Text(
                text = title,
                style = MiuixTheme.textStyles.headline1,
                fontWeight = FontWeight.Medium,
                color = if (enabled) MiuixTheme.colorScheme.onBackground else MiuixTheme.colorScheme.disabledOnSurface
        )
        if (!summary.isNullOrBlank()) {
            Text(
                    text = summary,
                    style = MiuixTheme.textStyles.body2,
                    color = if (enabled) MiuixTheme.colorScheme.onSurfaceVariantSummary
                            else MiuixTheme.colorScheme.disabledOnSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/** 可点击进入且右侧带开关的设置行：点击行与开关各自响应；可点击时带进入箭头，不可点击时文字置灰、不显示箭头，开关仍可操作。 */
@Composable
internal fun XSwitchArrowRow(
        title: String,
        summary: String? = null,
        icon: ImageVector? = null,
        checked: Boolean,
        enabled: Boolean = true,
        switchEnabled: Boolean = true,
        onCheckedChange: (Boolean) -> Unit,
        onClick: () -> Unit
) {
    val startAction: (@Composable () -> Unit)? = icon?.let { image -> { XPreferenceIcon(image, enabled) } }
    val endActions: @Composable RowScope.() -> Unit = {
        RowSwitch(title, checked, switchEnabled, if (enabled) 8.dp else 16.dp, onCheckedChange)
    }
    if (enabled) {
        ArrowPreference(title = title, summary = summary, onClick = onClick, startAction = startAction, endActions = endActions)
    } else {
        BasicComponent(startAction = startAction, endActions = endActions) {
            Text(
                    text = title,
                    style = MiuixTheme.textStyles.headline1,
                    fontWeight = FontWeight.Medium,
                    color = MiuixTheme.colorScheme.disabledOnSurface
            )
            if (!summary.isNullOrBlank()) {
                Text(
                        text = summary,
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.disabledOnSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun RowSwitch(title: String, checked: Boolean, enabled: Boolean, endPadding: Dp, onCheckedChange: (Boolean) -> Unit) {
    Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.padding(end = endPadding).semantics {
                contentDescription = "$title 开关"
            },
            enabled = enabled
    )
}

/** 封顶高度尚未测得时按每行估高，测得后改用实际高度。 */
private val RowEstimate = 72.dp

/** 行列表：不超过 maxRows 行时按实际高度完整显示；超过时按前 maxRows 行的高度封顶，在列表内滚动。 */
@Composable
internal fun XBoundedRows(
        maxRows: Int,
        rows: List<@Composable () -> Unit>,
        modifier: Modifier = Modifier,
        spacing: Dp = 12.dp,
        footer: (@Composable () -> Unit)? = null
) {
    val heights = remember(maxRows) { mutableStateListOf(*Array(maxRows) { 0 }) }
    val density = LocalDensity.current
    val limit = if (rows.size <= maxRows) null else {
        val gap = with(density) { spacing.roundToPx() }
        if (heights.all { it > 0 }) heights.sum() + gap * (maxRows - 1)
        else with(density) { (RowEstimate * maxRows + spacing * (maxRows - 1)).roundToPx() }
    }
    val scroll = if (limit == null) Modifier else Modifier.heightIn(max = with(density) { limit.toDp() })
            .verticalScroll(rememberScrollState())
    Column(modifier.fillMaxWidth().then(scroll)) {
        rows.forEachIndexed { index, row ->
            key(index) {
                Box(Modifier.fillMaxWidth()
                        .padding(top = if (index > 0) spacing else 0.dp)
                        .onSizeChanged { if (index < maxRows && heights[index] != it.height) heights[index] = it.height }) {
                    row()
                }
            }
        }
        footer?.let { Box(Modifier.padding(top = if (rows.isEmpty()) 0.dp else spacing)) { it() } }
    }
}

/** 带语义图标的下拉设置项。 */
@Composable
internal fun XDropdownRow(
        title: String,
        summary: String? = null,
        icon: ImageVector? = null,
        items: List<String>,
        selectedIndex: Int,
        enabled: Boolean = true,
        onSelectedIndexChange: (Int) -> Unit
) {
    WindowDropdownPreference(title = title, summary = summary, enabled = enabled,
            startAction = icon?.let { image -> { XPreferenceIcon(image, enabled) } },
            items = items, selectedIndex = selectedIndex, onSelectedIndexChange = onSelectedIndexChange)
}

/** 设置行的语义图标。 */
@Composable
internal fun XPreferenceIcon(icon: ImageVector, enabled: Boolean = true) {
    Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (enabled) MiuixTheme.colorScheme.onSurface
                    else MiuixTheme.colorScheme.disabledOnSurface,
            modifier = Modifier.padding(end = 8.dp).size(24.dp)
    )
}

internal data class XTemplateVariable(val token: String, val label: String)

/** 与配置值同步的文本输入状态。 */
@Composable
private fun rememberXInputState(value: String, onValueChange: (String) -> Unit): TextFieldState {
    val state = rememberTextFieldState(value)
    val currentValue by rememberUpdatedState(value)
    val currentOnValueChange by rememberUpdatedState(onValueChange)
    LaunchedEffect(value) {
        if (value != state.text.toString()) state.setTextAndPlaceCursorAtEnd(value)
    }
    LaunchedEffect(state) {
        snapshotFlow { state.text.toString() }.collect { text ->
            if (text != currentValue) currentOnValueChange(text)
        }
    }
    return state
}

@Composable
internal fun XInput(
        value: String,
        onValueChange: (String) -> Unit,
        placeholder: String = "",
        singleLine: Boolean = false,
        minLines: Int = 1,
        keyboardType: KeyboardType = KeyboardType.Text,
        inputTransformation: InputTransformation? = null,
        secret: Boolean = false,
        enabled: Boolean = true,
        maxHeight: Dp = 170.dp,
        leadingIcon: (@Composable () -> Unit)? = null,
        trailingIcon: (@Composable () -> Unit)? = null
) {
    XInput(
            state = rememberXInputState(value, onValueChange),
            placeholder = placeholder,
            singleLine = singleLine,
            minLines = minLines,
            keyboardType = keyboardType,
            inputTransformation = inputTransformation,
            secret = secret,
            enabled = enabled,
            maxHeight = maxHeight,
            leadingIcon = leadingIcon,
            trailingIcon = trailingIcon
    )
}

@Composable
internal fun XInput(
        state: TextFieldState,
        placeholder: String = "",
        singleLine: Boolean = false,
        minLines: Int = 1,
        keyboardType: KeyboardType = KeyboardType.Text,
        inputTransformation: InputTransformation? = null,
        secret: Boolean = false,
        enabled: Boolean = true,
        maxHeight: Dp = 170.dp,
        leadingIcon: (@Composable () -> Unit)? = null,
        trailingIcon: (@Composable () -> Unit)? = null
) {
    TextField(
            state = state,
            enabled = enabled,
            label = placeholder,
            useLabelAsPlaceholder = true,
            cornerRadius = TextFieldDefaults.CornerRadius,
            textStyle = MiuixTheme.textStyles.main,
            lineLimits = if (singleLine) {
                TextFieldLineLimits.SingleLine
            } else {
                TextFieldLineLimits.MultiLine(minHeightInLines = minLines)
            },
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
            inputTransformation = inputTransformation,
            outputTransformation = if (secret) OutputTransformation { replace(0, length, "•".repeat(length)) } else null,
            insideMargin = DpSize(16.dp, 12.dp),
            leadingIcon = leadingIcon,
            trailingIcon = trailingIcon,
            modifier = Modifier.heightIn(max = maxHeight)
    )
}

@Composable
internal fun XTextFieldRow(
        title: String,
        summary: String? = null,
        icon: ImageVector? = null,
        value: String,
        placeholder: String? = null,
        singleLine: Boolean = true,
        minLines: Int = 1,
        keyboardType: KeyboardType = KeyboardType.Text,
        inputTransformation: InputTransformation? = null,
        secret: Boolean = false,
        maxHeight: Dp = 170.dp,
        trailingIcon: (@Composable () -> Unit)? = null,
        supportingText: (String) -> String? = { null },
        enabled: Boolean = true,
        onValueChange: (String) -> Unit
) {
    var revealed by remember { mutableStateOf(false) }
    val state = rememberXInputState(value, onValueChange)
    BasicComponent(title = title, summary = summary, enabled = enabled,
            startAction = icon?.let { image -> { XPreferenceIcon(image, enabled) } },
            bottomAction = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    XInput(state = state, placeholder = placeholder.orEmpty(), singleLine = singleLine,
                            minLines = minLines,
                            keyboardType = keyboardType, inputTransformation = inputTransformation,
                            secret = secret && !revealed, enabled = enabled, maxHeight = maxHeight,
                            trailingIcon = trailingIcon ?: if (secret) ({
                                IconButton(onClick = { revealed = !revealed }, enabled = enabled) {
                                    Icon(if (revealed) XIcons.Hide else XIcons.Show,
                                            if (revealed) "隐藏密钥" else "显示密钥")
                                }
                            }) else null)
                    supportingText(state.text.toString())?.takeIf { it.isNotBlank() }?.let {
                        XDialogHint(it, modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp))
                    }
                }
            })
}

@Composable
internal fun XChip(
        onClick: () -> Unit,
        modifier: Modifier = Modifier,
        selected: Boolean? = null,
        minWidth: Dp = 64.dp,
        minHeight: Dp = 40.dp,
        insideMargin: PaddingValues = PaddingValues(horizontal = 8.dp),
        content: @Composable () -> Unit
) {
    Button(
            onClick = onClick,
            modifier = modifier.semantics {
                if (selected != null) {
                    role = Role.RadioButton
                    this.selected = selected
                }
            },
            minWidth = minWidth,
            minHeight = minHeight,
            colors = if (selected == true) ButtonDefaults.buttonColorsPrimary() else ButtonDefaults.buttonColors(),
            insideMargin = insideMargin
    ) {
        content()
    }
}

/** 模板变量插入按钮。 */
@Composable
internal fun XVariableChip(label: String, enabled: Boolean = true, onClick: () -> Unit) {
    Button(
            onClick = onClick,
            enabled = enabled,
            cornerRadius = 14.dp,
            minWidth = 0.dp,
            minHeight = 28.dp,
            colors = ButtonDefaults.buttonColors(),
            insideMargin = PaddingValues(horizontal = 10.dp)
    ) {
        Text(
                text = label,
                style = MiuixTheme.textStyles.footnote1,
                color = if (enabled) MiuixTheme.colorScheme.onSecondaryVariant
                else MiuixTheme.colorScheme.disabledOnSecondaryVariant
        )
    }
}

@Composable
internal fun XVariableTextFieldRow(
        title: String,
        summary: String? = null,
        icon: ImageVector? = null,
        value: String,
        variables: List<XTemplateVariable>,
        placeholder: String? = null,
        enabled: Boolean = true,
        onValueChange: (String) -> Unit
) {
    val state = rememberXInputState(value, onValueChange)
    BasicComponent(title = title, summary = summary, enabled = enabled,
            startAction = icon?.let { image -> { XPreferenceIcon(image, enabled) } },
            bottomAction = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    XInput(state = state, placeholder = placeholder.orEmpty(), enabled = enabled)
                    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        variables.forEach { variable ->
                            XVariableChip(label = variable.label, enabled = enabled, onClick = {
                                val start = state.selection.min.coerceIn(0, state.text.length)
                                val end = state.selection.max.coerceIn(start, state.text.length)
                                state.edit { replace(start, end, variable.token); selection = TextRange(start + variable.token.length) }
                            })
                        }
                    }
                }
            })
}

@Composable
internal fun XBackButton(onClick: () -> Unit, contentDescription: String = "返回") {
    IconButton(onClick = onClick, minWidth = 48.dp, minHeight = 48.dp) {
        Icon(
                imageVector = XIcons.Back,
                contentDescription = contentDescription,
                tint = MiuixTheme.colorScheme.onSurface,
                modifier = Modifier.size(24.dp)
        )
    }
}

/** 可滚动的弹窗正文和固定的操作区。 */
@Composable
internal fun XDialogForm(
        contentSpacing: Dp = 16.dp,
        actionsSpacing: Dp = 24.dp,
        actionRowSpacing: Dp = 8.dp,
        actions: @Composable ColumnScope.() -> Unit,
        content: @Composable ColumnScope.() -> Unit
) {
    Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(actionsSpacing)
    ) {
        Column(
                modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(contentSpacing)
        ) {
            content()
        }
        Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(actionRowSpacing)
        ) {
            actions()
        }
    }
}

@Composable
internal fun XDialogActions(
        primaryText: String,
        onPrimary: () -> Unit,
        onClose: (() -> Unit)? = null,
        closeText: String? = "取消",
        secondaryText: String? = null,
        onSecondary: (() -> Unit)? = null,
        enabled: Boolean = true,
        primaryEnabled: Boolean = true
) {
    Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (secondaryText != null && onSecondary != null) {
            // 上方取消与次要动作并排，下方主操作独占一行。
            Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(20.dp)
            ) {
                if (closeText != null && onClose != null) {
                    TextButton(text = closeText, enabled = enabled, onClick = onClose, modifier = Modifier.weight(1f))
                }
                TextButton(
                        text = secondaryText,
                        enabled = enabled,
                        onClick = onSecondary,
                        modifier = Modifier.weight(1f)
                )
            }
            TextButton(
                    text = primaryText,
                    enabled = enabled && primaryEnabled,
                    onClick = onPrimary,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.textButtonColorsPrimary()
            )
        } else {
            Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(20.dp)
            ) {
                if (closeText != null && onClose != null) {
                    TextButton(text = closeText, enabled = enabled, onClick = onClose, modifier = Modifier.weight(1f))
                }
                TextButton(
                        text = primaryText,
                        enabled = enabled && primaryEnabled,
                        onClick = onPrimary,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.textButtonColorsPrimary()
                )
            }
        }
    }
}

/** 只有一个出口的弹窗动作行：整行一个按钮，点了才算结束。 */
@Composable
internal fun XDialogSingleAction(text: String, enabled: Boolean = true, onClick: () -> Unit) {
    TextButton(
            text = text,
            enabled = enabled,
            onClick = onClick,
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.textButtonColorsPrimary()
    )
}

@Composable
internal fun XDialogSummary(text: String, emptyText: String? = null) {
    val shown = text.ifBlank { emptyText ?: return }
    Text(
            text = shown,
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            maxLines = 4,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth().heightIn(max = 96.dp)
    )
}

@Composable
internal fun XDialogHint(
        text: String,
        modifier: Modifier = Modifier,
        color: Color = MiuixTheme.colorScheme.onSurfaceVariantSummary
) {
    Text(text = text, style = MiuixTheme.textStyles.footnote1, color = color, modifier = modifier)
}

@Composable
internal fun XFieldLabel(text: String, topPadding: Dp = 0.dp, bottomPadding: Dp = 6.dp) {
    Text(
            text = text,
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurface,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(start = 4.dp, top = topPadding, bottom = bottomPadding)
    )
}

@Composable
internal fun XLabeledInput(
        label: String,
        value: String,
        onValueChange: (String) -> Unit,
        placeholder: String = "",
        singleLine: Boolean = false,
        minLines: Int = 1,
        keyboardType: KeyboardType = KeyboardType.Text,
        labelTopPadding: Dp = 0.dp
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        XFieldLabel(text = label, topPadding = labelTopPadding, bottomPadding = 6.dp)
        XInput(
                value = value,
                onValueChange = onValueChange,
                placeholder = placeholder,
                singleLine = singleLine,
                minLines = minLines,
                keyboardType = keyboardType
        )
    }
}
