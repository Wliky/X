package com.x.ui

import com.x.diagnostics.AdaptationDiagnostic
import com.x.diagnostics.AdaptationIssue
import com.x.diagnostics.DiagnosticsSnapshot
import com.x.diagnostics.FeatureHealth
import com.x.diagnostics.HealthState
import com.x.diagnostics.isIssue
import java.util.Locale

/** 问题归属：功能级问题与首页功能行一一对应，接口级问题只在这里出现。 */
internal enum class DiagnosticsIssueKind { FEATURE, INTERFACE }

/** 启动诊断中的合并问题。 */
internal data class DiagnosticsIssue(
        val title: String,
        val detail: String,
        val kind: DiagnosticsIssueKind = DiagnosticsIssueKind.FEATURE
)

/** 启动诊断中的功能状态明细；`attention` 让异常项在展开列表里也能一眼分辨。 */
internal data class DiagnosticsFeatureDetail(
        val title: String,
        val summary: String,
        val attention: Boolean = false
)

internal fun diagnosticsIssues(snapshot: DiagnosticsSnapshot): List<DiagnosticsIssue> =
        diagnosticsFeatureIssues(snapshot) + diagnosticsInterfaceIssues(snapshot)

/** 功能问题清单；与首页、功能列表使用同一套健康状态，按功能只出现一次。 */
internal fun diagnosticsFeatureIssues(snapshot: DiagnosticsSnapshot): List<DiagnosticsIssue> = buildList {
    snapshot.features.forEach { health ->
        val blocked = snapshot.blocked[health.id].orEmpty().trim()
        if (!health.state.isIssue() && blocked.isEmpty()) return@forEach
        val detail = buildList {
            if (health.state.isIssue()) add(health.state.label())
            if (health.error.isNotBlank()) add(health.error.trim())
            if (blocked.isNotEmpty()) add(blocked)
        }.distinct().joinToString("；")
        add(DiagnosticsIssue(
                health.title + if (health.state == HealthState.DISABLED) "（未开启）" else "",
                detail
        ))
    }
    snapshot.unknownBlocked().forEach { (id, reason) -> add(DiagnosticsIssue(id, reason)) }
}

/** 接口明细：只记录命中之外的原始结果，不参与功能是否可用的判定。 */
internal fun diagnosticsInterfaceIssues(snapshot: DiagnosticsSnapshot): List<DiagnosticsIssue> = buildList {
    if (snapshot.targetDrift > 0) {
        add(DiagnosticsIssue(
                "接口变化",
                "接口解析结果与旧记录不同",
                DiagnosticsIssueKind.INTERFACE
        ))
    }
    if (snapshot.optionalMissing.isNotBlank()) {
        add(DiagnosticsIssue("未命中接口", snapshot.optionalMissing, DiagnosticsIssueKind.INTERFACE))
    }
}

/**
 * 启动诊断的问题来源：当前记录优先；本轮环境失败覆盖旧记录。
 * 可选缺失不进入问题清单，只保留在接口明细。
 */
internal fun diagnosticsProblems(
        snapshot: DiagnosticsSnapshot?,
        diagnostic: AdaptationDiagnostic?
): List<DiagnosticsIssue> {
    val runtime = snapshot?.takeIf { it.isPresent }?.let(::diagnosticsFeatureIssues).orEmpty()
    val live = diagnostic?.issues.orEmpty()
            .filterNot { it.expected }
            .filter { issue ->
                issue.id.startsWith("environment_") ||
                        com.x.feature.FeatureRegistry.find(issue.id) != null
            }
            .map(::adaptationProblem)
    return (live + runtime).distinctBy { it.title }
}

private fun adaptationProblem(issue: AdaptationIssue): DiagnosticsIssue = DiagnosticsIssue(
        title = issue.name.ifBlank { issue.id },
        detail = listOf(issue.state, issue.detail)
                .filter(String::isNotBlank).joinToString(" · ")
)

/** 功能安装概况：已装 / 降级 / 关闭 / 失败。 */
internal fun diagnosticsInstallSummary(diagnostic: AdaptationDiagnostic?): String? =
        diagnostic?.facts?.rows
                ?.firstOrNull { it.title == "功能安装" }
                ?.value?.trim()?.ifBlank { null }

internal fun diagnosticsFeatureSummary(features: List<FeatureHealth>): String {
    if (features.isEmpty()) return "尚无运行记录"
    val counts = features.groupingBy { health ->
        when (health.state) {
            HealthState.READY, HealthState.TRIGGERED -> "正常"
            HealthState.DISABLED -> "已关闭"
            HealthState.UNRECORDED -> "未记录"
            else -> "需关注"
        }
    }.eachCount()
    return listOf("正常", "需关注", "已关闭", "未记录").mapNotNull { title ->
        counts[title]?.let { "$title $it 项" }
    }.joinToString(" · ")
}

internal fun diagnosticsFeatureDetails(snapshot: DiagnosticsSnapshot): List<DiagnosticsFeatureDetail> =
        buildList {
            snapshot.features.forEach { health ->
                val blocked = snapshot.blocked[health.id].orEmpty().trim()
                val summary = buildList {
                    add(health.state.label())
                    if (health.hits > 0L) add("命中 ${health.hits} 次")
                    if (health.failures > 0L) add("历史失败 ${health.failures} 次")
                    if (health.error.isNotBlank()) add(health.error.trim())
                    if (blocked.isNotEmpty()) add(blocked)
                    if (health.procs.isNotEmpty()) add("进程 ${health.procs.joinToString("、")}")
                }.distinct().joinToString(" · ")
                add(DiagnosticsFeatureDetail(
                        health.title,
                        summary,
                        attention = health.state.isIssue() || blocked.isNotEmpty()
                ))
            }
            snapshot.unknownBlocked().forEach { (id, reason) ->
                add(DiagnosticsFeatureDetail(id, "缺少：$reason", attention = true))
            }
        }

/** 没有对应运行记录、但被写入阻塞原因的功能。 */
private fun DiagnosticsSnapshot.unknownBlocked(): List<Pair<String, String>> {
    val knownIds = features.mapTo(hashSetOf()) { it.id }
    return blocked.mapNotNull { (id, reason) ->
        reason.trim().takeIf { it.isNotEmpty() && id !in knownIds }?.let { id to it }
    }
}

internal fun diagnosticsTargets(snapshot: DiagnosticsSnapshot): List<String> =
        snapshot.targets.split(" | ").map(String::trim).filter(String::isNotEmpty)

/** 解析耗时：不足 1 秒用毫秒，否则一位小数秒；有卡顿时追加帧数。 */
internal fun parseCostText(millis: Long, slowFrames: Int): String {
    if (millis <= 0L) return "未记录"
    val cost = if (millis < 1_000L) "$millis 毫秒"
    else String.format(Locale.ROOT, "%.1f 秒", millis / 1000.0)
    return if (slowFrames > 0) "$cost · 卡顿 $slowFrames 帧" else cost
}
