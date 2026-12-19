package com.x.ui

import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.platform.LocalContext
import com.x.diagnostics.AdaptationDiagnostic
import com.x.compat.HostAdapter
import com.x.core.XLog
import com.x.diagnostics.DiagnosticsSnapshot
import com.x.diagnostics.HealthState
import com.x.host.HostVersion
import com.x.ui.components.XArrowRow
import com.x.ui.components.XBottomBar
import com.x.ui.components.XDialogForm
import com.x.ui.components.XDialogSingleAction
import com.x.ui.components.XDropdownRow
import com.x.ui.components.XExpandRow
import com.x.ui.components.XInfoRow
import com.x.ui.components.XPage
import com.x.ui.components.XSwitchRow
import com.x.ui.components.XTextRow
import com.x.ui.components.group
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.window.WindowDialog


/** 需要确认保存的功能详情页。 */
@Composable
internal fun FeatureSettingsPage(
        scrollBehavior: ScrollBehavior, topInset: Dp, contentBottomPadding: Dp,
        onBack: () -> Unit, canSave: Boolean = true, save: () -> Unit,
        content: LazyListScope.() -> Unit
) {
    XPage(scrollBehavior, topInset = topInset, contentBottomPadding = contentBottomPadding, bottomBar = {
        XBottomBar("保存设置", enabled = canSave) {
            save()
            onBack()
        }
    }, content = content)
}

internal fun LazyListScope.featureFooter(feature: FeatureUi) {
    group {
        var expanded by remember(feature.id) { mutableStateOf(false) }
        XExpandRow(title = "运行详情", summary = "状态、依赖与命中统计", icon = XIcons.Tasks,
                expanded = expanded, onClick = { expanded = !expanded })
        if (expanded) {
            XInfoRow("运行状态", feature.badge, icon = XIcons.Tasks)
            if (feature.requiredTargets.isNotEmpty()) {
                XInfoRow("依赖接口", feature.requiredTargets.joinToString("、"), wrap = true, icon = XIcons.Link)
            }
            XInfoRow("命中次数", feature.hits.toString(), icon = XIcons.Statistics)
            if (feature.lastSeen.isNotEmpty()) {
                XInfoRow("统计更新", feature.lastSeen, wrap = true, icon = XIcons.Clock)
            }
            if (feature.failures > 0L) {
                XInfoRow("失败次数", feature.failures.toString(), icon = XIcons.Warning)
            }
        }
    }
}

/** 不可用功能分组的标题，与首页「暂不可用」卡片同名，没有问题时不带计数。 */
private fun unavailableGroupTitle(features: List<FeatureUi>): String =
        if (features.isEmpty()) "暂不可用" else "暂不可用 · ${features.size} 项"

/** 功能问题清单：可用性页与版本适配页共用同一行样式。 */
@Composable
internal fun UnavailableFeatureRows(
        features: List<FeatureUi>,
        onOpenFeature: (String) -> Unit
) {
    features.forEach { feature ->
        XArrowRow(
                title = feature.title,
                summary = buildString {
                    append(feature.pendingReason())
                    append(if (feature.enabled) " · 已开启" else " · 未开启")
                },
                icon = XIcons.Warning,
                onClick = { onOpenFeature(feature.id) }
        )
    }
}

internal fun LazyListScope.unavailableNotice(feature: FeatureUi, reason: String) {
    if (feature.locked) return
    val actual = feature.issueReason(reason)
    val limited = feature.switchEnabled &&
            (feature.limitationReason.isNotBlank() || feature.healthState == HealthState.PARTIAL)
    if (feature.switchEnabled && !limited) return
    val title = when {
        limited -> "部分能力受限"
        actual.contains("缺少") -> "缺少必需接口"
        actual.contains("安装") || actual.contains("异常") || feature.healthState == HealthState.ERROR ->
            "功能安装或运行异常"
        !feature.switchEnabled -> "当前宿主版本不支持"
        else -> "当前无法使用"
    }
    val summary = buildString {
        append(actual.ifBlank { if (limited) "部分能力当前不可用" else "当前功能无法生效" })
        if (!limited && feature.enabled) append("。原开启设置已保留，当前不会生效")
    }
    group {
        XTextRow(title = title, icon = XIcons.Warning, summary = summary)
    }
}

@Composable
internal fun SettingsScreen(
        overview: HostOverview,
        themeMode: ThemeMode,
        onThemeChange: (ThemeMode) -> Unit,
        data: DataUi,
        dataActions: DataActions,
        logLevel: XLog.Level,
        onLogLevelChange: (XLog.Level) -> Unit,
        scrollBehavior: ScrollBehavior,
        topInset: Dp,
        contentBottomPadding: Dp,
        onOpenRoute: (String) -> Unit
) {
    val confirmation = remember { DataActionConfirmationState() }
    var backupPicker by remember { mutableStateOf(false) }
    var backupChoice by remember { mutableStateOf<String?>(null) }
    var contentSamples by remember { mutableStateOf(XLog.contentSamplesEnabled) }
    val idle = data.operation.isEmpty()
    val qq = data.qq
    XPage(
            scrollBehavior,
            topInset = topInset,
            contentBottomPadding = contentBottomPadding,
            bottomBar = if (data.showInlineProgress) { { DataOperationFeedback(data) } } else null
    ) {
        group(title = "外观与个性化") {
            val modes = ThemeMode.entries
            XDropdownRow(
                    title = "主题",
                    items = modes.map { it.label },
                    selectedIndex = modes.indexOf(themeMode).coerceAtLeast(0),
                    icon = XIcons.Theme,
                    onSelectedIndexChange = { index -> onThemeChange(modes[index]) }
            )
            XArrowRow(
                    title = "个性化",
                    summary = "底栏样式、模糊效果与返回手势",
                    icon = XIcons.Tune,
                    onClick = { onOpenRoute(ROUTE_THEME) }
            )
        }
        group(title = "数据与日志") {
            XArrowRow(
                    title = "配置备份",
                    summary = if (qq) "导出或导入模块设置" else "导出或导入设置与接口配置",
                    icon = XIcons.Backup, enabled = idle,
                    onClick = { backupPicker = true }
            )
            XArrowRow(
                    title = "版本适配",
                    summary = overview.title + " · " + overview.host,
                    icon = XIcons.DeviceCheck,
                    onClick = { onOpenRoute(ROUTE_COMPATIBILITY) }
            )
            XArrowRow(
                    title = "存储与清理",
                    summary = "存储占用、运行记录与清理恢复",
                    icon = XIcons.Database,
                    onClick = { onOpenRoute(ROUTE_DATA) }
            )
            var expanded by rememberSaveable { mutableStateOf(false) }
            val logLevels = XLog.Level.entries
            XExpandRow(
                    title = "日志选项",
                    summary = "等级 ${logLevel.label} · 采样 ${if (contentSamples) "开" else "关"}",
                    icon = XIcons.ListView,
                    expanded = expanded,
                    onClick = { expanded = !expanded }
            )
            if (expanded) {
                XDropdownRow(
                        title = "日志等级",
                        summary = "选择后立即生效",
                        items = logLevels.map { it.label },
                        icon = XIcons.ListView,
                        selectedIndex = logLevels.indexOf(logLevel).coerceAtLeast(0),
                        onSelectedIndexChange = { index -> onLogLevelChange(logLevels[index]) }
                )
                XSwitchRow(
                        title = "敏感内容采样",
                        summary = "含正文与姓名，慎分享日志",
                        icon = XIcons.Lock,
                        checked = contentSamples,
                        onCheckedChange = { contentSamples = it; XLog.setContentSamples(it) }
                )
            }
        }
        group(title = "关于") {
            XArrowRow(
                    title = "项目与许可",
                    summary = "项目参考与第三方组件许可",
                    icon = XIcons.Document,
                    onClick = { onOpenRoute(ROUTE_OPEN_SOURCE) }
            )
            XArrowRow(
                    title = "更新日志",
                    summary = "v${changelogEntries.first().version} · 功能与改进记录",
                    icon = XIcons.Notes,
                    onClick = { onOpenRoute(ROUTE_CHANGELOG) }
            )
        }
    }
    WindowDialog(show = backupPicker, title = "配置备份",
            onDismissRequest = { backupPicker = false },
            onDismissFinished = {
                if (!backupPicker) {
                    val choice = backupChoice
                    backupChoice = null
                    when (choice) {
                        "export" -> if (idle) dataActions.export()
                        "import" -> if (idle) confirmation.open(ClearTarget.IMPORT)
                    }
                }
            }) {
        XDialogForm(actions = { XDialogSingleAction("取消", onClick = { backupPicker = false }) }) {
            XArrowRow(
                    title = "导出配置",
                    summary = if (qq) "导出模块设置" else "包含设置、接口参数和明文密钥，不含模型及能力路由",
                    icon = XIcons.Forward,
                    onClick = { backupChoice = "export"; backupPicker = false }
            )
            XArrowRow(
                    title = "导入配置",
                    summary = if (qq) "从备份恢复模块设置" else "覆盖备份中的设置与接口配置，导入 AI 服务后需重新选择模型与能力路由",
                    icon = XIcons.Import,
                    onClick = { backupChoice = "import"; backupPicker = false }
            )
        }
    }
    DataActionConfirmation(confirmation, data, dataActions)
}

private fun LazyListScope.diagnosticsSummaryRows(snapshot: DiagnosticsSnapshot?) {
    group(title = "启动摘要") {
        if (snapshot == null || !snapshot.isPresent) {
            XTextRow(
                    title = "等待检查结果",
                    icon = XIcons.Notes,
                    summary = "当前版本尚未完成接口与功能安装检查，完成后再显示摘要。"
            )
        } else {
            XTextRow(
                    title = "宿主版本",
                    icon = XIcons.Tag,
                    summary = snapshot.version.ifBlank { "未记录" }
            )
            XTextRow(
                    title = "适配状态",
                    icon = XIcons.Shield,
                    summary = listOf(
                            snapshot.status.ifBlank { "适配状态暂无记录" },
                            "解析来源 ${snapshot.source.label()}"
                    ).joinToString(" · ")
            )
            XTextRow(
                    title = "启动耗时",
                    icon = XIcons.Stopwatch,
                    summary = listOf(
                            parseCostText(snapshot.parseCostMs, snapshot.slowFrames),
                            snapshot.checkedAt.ifBlank { "时间未记录" }
                    ).joinToString(" · ")
            )
        }
    }
}

/** 启动检查只给一个功能问题入口，接口原始记录收在下面的折叠明细里。 */
private fun LazyListScope.diagnosticsProblemRows(
        unavailable: Int,
        problems: List<DiagnosticsIssue>,
        recorded: Boolean,
        interfaceChanged: Boolean,
        onOpenAvailability: () -> Unit
) {
    val normal = recorded && unavailable == 0 && problems.isEmpty() && !interfaceChanged
    val title = when {
        unavailable > 0 -> "$unavailable 项功能暂不可用"
        problems.isNotEmpty() -> "启动检查发现问题"
        interfaceChanged -> "启动检查发现接口变化"
        !recorded -> "等待检查结果"
        else -> "启动检查正常"
    }
    val summary = when {
        unavailable > 0 -> "逐个功能查看缺少什么、哪部分能力受限。"
        problems.isNotEmpty() -> "本轮解析或安装失败，进入功能页查看真实原因。"
        interfaceChanged -> "接口定位结果与同版本旧记录不同，查看原始明细。"
        !recorded -> "本轮检查尚未完成，不提前显示成功。"
        else -> "接口与钩子已就绪，未发现当前异常。"
    }
    group(title = "功能可用性") {
        if (normal) {
            XTextRow(title = title, summary = summary, icon = XIcons.Ok)
        } else {
            XArrowRow(
                    title = title,
                    summary = summary,
                    icon = if (!recorded && problems.isEmpty()) XIcons.Notes else XIcons.Warning,
                    onClick = onOpenAvailability
            )
        }
    }
}

@Composable
internal fun DiagnosticsDetailScreen(
        diagnostics: DiagnosticsSnapshot?,
        adaptationDiagnostic: AdaptationDiagnostic?,
        unavailable: Int,
        scrollBehavior: ScrollBehavior,
        topInset: Dp,
        contentBottomPadding: Dp,
        onOpenAvailability: () -> Unit
) {
    val context = LocalContext.current
    val currentVersion = remember(context) {
        HostVersion.read(context, context.packageName).displayName()
    }
    val recorded = diagnostics?.let { it.isPresent && it.version == currentVersion } == true
    val current = diagnostics?.takeIf { recorded }
    val problems = remember(current, adaptationDiagnostic) {
        diagnosticsProblems(current, adaptationDiagnostic)
    }
    val copyText = remember(current, adaptationDiagnostic) { diagnosticText(current, adaptationDiagnostic) }
    var statesExpanded by remember(current) { mutableStateOf(false) }
    var interfacesExpanded by remember(current, adaptationDiagnostic) { mutableStateOf(false) }
    XPage(scrollBehavior, topInset = topInset, contentBottomPadding = contentBottomPadding) {
        group(title = "运行方式") {
            XTextRow(
                    title = "启动诊断",
                    summary = "常驻开启，记录摘要、功能状态与接口解析。",
                    icon = XIcons.Diagnostics
            )
        }
        diagnosticsSummaryRows(current)
        diagnosticsProblemRows(
                unavailable,
                problems,
                recorded,
                interfaceChanged = (current?.targetDrift ?: 0) > 0,
                onOpenAvailability = onOpenAvailability
        )
        diagnosticsStateRows(
                current,
                diagnosticsInstallSummary(adaptationDiagnostic),
                statesExpanded,
                onExpandedChange = { statesExpanded = it }
        )
        diagnosticsInterfaceRows(
                current,
                adaptationDiagnostic,
                interfacesExpanded,
                onExpandedChange = { interfacesExpanded = it }
        )
        if (copyText.isNotBlank()) {
            group {
                XArrowRow(
                        title = "复制诊断",
                        summary = "复制启动摘要、问题、功能状态与接口解析",
                        icon = XIcons.Copy,
                        onClick = { copyDiagnostic(context, copyText) }
                )
            }
        }
    }
}

/** 功能可用性和各项问题详情。 */
@Composable
internal fun AvailabilityScreen(
        overview: HostOverview,
        pendingRestart: PendingRestart,
        data: DataUi,
        issues: List<DiagnosticsIssue>,
        scrollBehavior: ScrollBehavior,
        topInset: Dp,
        contentBottomPadding: Dp,
        onOpenFeature: (String) -> Unit,
        onRestart: () -> Unit,
        onData: () -> Unit
) {
    XPage(scrollBehavior, topInset = topInset, contentBottomPadding = contentBottomPadding) {
        val unavailable = overview.unavailable
        group(title = unavailableGroupTitle(unavailable)) {
            when {
                unavailable.isNotEmpty() -> UnavailableFeatureRows(unavailable, onOpenFeature)
                !overview.recorded -> XTextRow(
                        title = "等待检查结果",
                        summary = "本轮接口和功能安装检查尚未完成，不提前判断正常或缺失。",
                        icon = XIcons.Notes
                )
                else -> XTextRow(
                        title = "没有暂不可用的功能",
                        summary = "当前记录里接口与钩子已就绪，实际效果仍以运行验证为准。",
                        icon = XIcons.Ok
                )
            }
        }
        if (pendingRestart.isPending || data.failedBackups != null) {
            group(key = "availability_notes") {
                PendingNoteRows(pendingRestart, data, onRestart, onData)
            }
        }
        val interfaceIssues = issues.filter { it.kind == DiagnosticsIssueKind.INTERFACE }
        if (interfaceIssues.isNotEmpty()) {
            group(title = "接口记录") {
                interfaceIssues.forEach { issue ->
                    XTextRow(title = issue.title, summary = issue.detail, icon = XIcons.Link)
                }
            }
        }
    }
}

/** 功能运行状态：一行汇总，展开后逐项。 */
private fun LazyListScope.diagnosticsStateRows(
        snapshot: DiagnosticsSnapshot?,
        installSummary: String?,
        expanded: Boolean,
        onExpandedChange: (Boolean) -> Unit
) {
    if (snapshot?.isPresent != true) return
    val features = diagnosticsFeatureDetails(snapshot)
    group(title = "运行状态") {
        XExpandRow(
                title = "逐项运行",
                summary = listOfNotNull(installSummary, diagnosticsFeatureSummary(snapshot.features))
                        .joinToString(" · "),
                icon = XIcons.Tasks,
                expanded = expanded,
                onClick = { onExpandedChange(!expanded) }
        )
        if (expanded) {
            if (features.isEmpty()) {
                XTextRow(title = "尚无运行记录", icon = XIcons.Notes)
            } else {
                features.forEach { detail ->
                    XTextRow(
                            title = detail.title,
                            summary = detail.summary,
                            icon = if (detail.attention) XIcons.Warning else XIcons.Tasks
                    )
                }
            }
        }
    }
}

/** 接口：解析统计与逐项结果只在这一处展示。 */
private fun LazyListScope.diagnosticsInterfaceRows(
        snapshot: DiagnosticsSnapshot?,
        diagnostic: AdaptationDiagnostic?,
        expanded: Boolean,
        onExpandedChange: (Boolean) -> Unit
) {
    val recorded = snapshot?.takeIf { it.isPresent }
    val statistics = recorded?.targetSummary?.trim().orEmpty()
    val targets = recorded?.let(::diagnosticsTargets).orEmpty()
    val optionalMissing = recorded?.optionalMissing?.trim().orEmpty()
    val featureRows = diagnostic?.facts?.rows.orEmpty().filter { it.title.startsWith("功能 ·") }
    if (statistics.isEmpty() && optionalMissing.isEmpty() && featureRows.isEmpty() && targets.isEmpty()) return
    group(title = "接口") {
        XExpandRow(
                title = "逐项接口",
                summary = listOfNotNull(
                        statistics.ifBlank { null },
                        if (featureRows.isNotEmpty()) "${featureRows.size} 项功能" else null
                ).joinToString(" · "),
                icon = XIcons.Link,
                expanded = expanded,
                onClick = { onExpandedChange(!expanded) }
        )
        if (expanded) {
            when {
                featureRows.isNotEmpty() -> featureRows.forEach { row ->
                    XTextRow(row.title.removePrefix("功能 · "), row.value, XIcons.Link)
                }
                targets.isNotEmpty() -> targets.forEachIndexed { index, target ->
                    XTextRow("接口 ${index + 1}", target, XIcons.Link)
                }
                optionalMissing.isEmpty() -> XTextRow(
                        title = "尚无接口记录",
                        summary = "本轮启动没有保存已解析的接口。",
                        icon = XIcons.Notes
                )
            }
            if (optionalMissing.isNotEmpty()) {
                XTextRow(title = "未命中接口", summary = optionalMissing, icon = XIcons.Link)
            }
        }
    }
}

/** 版本适配：与首页同一结论、同一份需要处理清单，再往下是版本档位与维护操作。 */
@Composable
internal fun CompatibilityDetailScreen(
        overview: HostOverview,
        onOpenFeature: (String) -> Unit,
        hostVersion: HostVersion?,
        hostAdapter: HostAdapter?,
        data: DataUi,
        actions: DataActions,
        scrollBehavior: ScrollBehavior,
        topInset: Dp,
        contentBottomPadding: Dp
) {
    val confirmation = remember { DataActionConfirmationState() }
    LaunchedEffect(Unit) { actions.refresh() }
    XPage(
            scrollBehavior, topInset = topInset, contentBottomPadding = contentBottomPadding,
            bottomBar = if (data.showInlineProgress) { { DataOperationFeedback(data) } } else null
    ) {
        val affected = overview.unavailable
        if (affected.isNotEmpty()) {
            group(title = unavailableGroupTitle(affected)) {
                UnavailableFeatureRows(affected, onOpenFeature)
            }
        }
        group(title = "当前版本") {
            XTextRow(
                    title = hostVersion?.hostLabel ?: "宿主",
                    summary = hostVersion.displayText(),
                    icon = XIcons.Info
            )
            XTextRow(title = "适配状态", summary = hostAdapter.statusLabel(hostVersion), icon = XIcons.Tasks)
            overview.checkHistory?.let { XTextRow("最近检查", it, icon = XIcons.Clock) }
        }
        adaptationActionRows(data, actions) { confirmation.open(ClearTarget.DEX_CACHE) }
    }
    DataActionConfirmation(confirmation, data, actions)
}


@Composable
internal fun ThemeConfigScreen(
        navPrefs: XNavPrefs,
        onNavPrefsChange: (XNavPrefs) -> Unit,
        scrollBehavior: ScrollBehavior,
        topInset: Dp,
        contentBottomPadding: Dp
) {
    XPage(scrollBehavior, topInset = topInset, contentBottomPadding = contentBottomPadding) {
        group(title = "界面效果") {
            XSwitchRow(
                    title = "悬浮底栏",
                    icon = XIcons.FloatingBar,
                    summary = "使用图标下方带标题的悬浮玻璃底栏",
                    checked = navPrefs.floatingBar,
                    onCheckedChange = {
                        onNavPrefsChange(navPrefs.copy(floatingBar = it))
                    }
            )
            XSwitchRow(
                    title = "顶栏与底栏模糊",
                    icon = XIcons.Blur,
                    summary = "开关控制顶栏渐变模糊及玻璃底栏取景；关闭后使用清晰文字和可读底色",
                    checked = navPrefs.blur,
                    onCheckedChange = {
                        onNavPrefsChange(navPrefs.copy(blur = it))
                    }
            )
        }
        group(title = "返回手势") {
            XSwitchRow(
                    title = "横移返回手势",
                    icon = XIcons.Back,
                    summary = "从屏幕边缘横移返回上一页",
                    checked = navPrefs.swipeBack,
                    onCheckedChange = {
                        onNavPrefsChange(navPrefs.copy(swipeBack = it))
                    }
            )
        }
    }
}
