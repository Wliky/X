package com.x.ui

import com.x.compat.CompatibilityStatus
import com.x.diagnostics.AdaptationDiagnostic
import com.x.diagnostics.DiagnosticsSnapshot
import com.x.host.HostVersion

/** 首页状态：检查中、等待重启、运行正常、部分失效、版本阻断。 */
internal enum class OverviewTone { IDLE, RESTART, READY, ATTENTION, BLOCKED }

/** 当前宿主的适配结论与功能概览。 */
internal data class HostOverview(
        val host: String,
        val title: String,
        /** 标题下的一句话说明：现在是什么情况、接下来做什么。 */
        val summary: String,
        val tone: OverviewTone,
        val enabled: Int,
        val total: Int,
        /** 缺接口、安装失败或功能无法使用的功能，含未开启；开启状态只作为标注。 */
        val unavailable: List<FeatureUi>,
        /** 主功能可用、仅部分可选接口未适配的功能。 */
        val limited: List<FeatureUi> = emptyList(),
        val recorded: Boolean,
        val checkHistory: String? = null
)

private fun List<FeatureUi>.issueCounts(): String {
    val active = count { it.enabled }
    return when (active) {
        0 -> "$size 项功能异常，均未开启"
        size -> "$size 项功能异常，均已开启"
        else -> "$size 项功能异常，其中 $active 项已开启"
    }
}

internal fun deviceDescription(
        manufacturer: String,
        model: String,
        abi: String?,
        marketName: String? = null
): String {
    val maker = manufacturer.trim()
    val product = marketName?.trim()?.takeIf { it.isNotEmpty() }
            ?: model.trim().ifBlank { "未知设备" }
    val name = if (maker.isNotBlank() && !product.contains(maker, ignoreCase = true)) {
        "$maker $product"
    } else {
        product
    }
    return abi?.trim()?.takeIf { it.isNotEmpty() }?.let { "$name ($it)" } ?: name
}

internal fun hostOverview(
        version: HostVersion?,
        compatibility: CompatibilityStatus?,
        diagnostics: DiagnosticsSnapshot?,
        features: List<FeatureUi>,
        adaptationDiagnostic: AdaptationDiagnostic? = null,
        pendingRestart: PendingRestart = PendingRestart()
): HostOverview {
    val known = version?.isKnown == true
    val snapshot = diagnostics?.takeIf { known && it.isPresent && it.version == version.displayName() }
    val health = snapshot?.features.orEmpty().associateBy { it.id }
    val effective = features.map { feature ->
        val state = health[feature.id]
        if (state != null && feature.healthState == null) {
            feature.withHealth(state, feature.blockedReason)
        } else feature
    }
    val unavailable = effective.filter { it.unavailable() }.distinctBy { it.id }.sortedByDescending { it.enabled }
    val limited = effective.filter { it.limited() }.distinctBy { it.id }.sortedByDescending { it.enabled }
    val tone: OverviewTone
    val baseTitle: String
    val baseSummary: String
    when {
        !known -> {
            tone = OverviewTone.IDLE
            baseTitle = "正在检查"
            baseSummary = "正在读取宿主版本"
        }
        compatibility == null || !compatibility.allowsHostInternals() -> {
            tone = OverviewTone.BLOCKED
            baseTitle = "版本阻断"
            baseSummary = "版本未适配，功能已暂停"
        }
        adaptationDiagnostic?.issues?.any { it.id == "initialization" } == true -> {
            tone = OverviewTone.BLOCKED
            baseTitle = "适配中断"
            baseSummary = "启动解析中断，请查看诊断"
        }
        snapshot == null -> {
            tone = OverviewTone.IDLE
            baseTitle = "正在检查"
            baseSummary = "正在检查接口与功能安装"
        }
        unavailable.isNotEmpty() -> {
            tone = OverviewTone.ATTENTION
            baseTitle = if (unavailable.any { it.enabled }) "部分失效" else "功能异常"
            baseSummary = unavailable.issueCounts()
        }
        else -> {
            tone = OverviewTone.READY
            baseTitle = "运行正常"
            baseSummary = if (limited.isEmpty()) "接口与钩子已就绪，没有发现异常"
            else "接口与钩子已就绪，${limited.size} 项功能有个别子项未适配"
        }
    }
    val restartApplies = pendingRestart.isPending && tone == OverviewTone.READY
    val finalTone = if (restartApplies) OverviewTone.RESTART else tone
    val title = if (restartApplies) "等待重启" else baseTitle
    val summary = when {
        !restartApplies -> baseSummary
        pendingRestart.suggestedOnly -> "重新打开宿主后适配结果会更完整"
        else -> "重启宿主后生效"
    }
    return HostOverview(
            host = if (known) "${version.hostLabel} ${version.displayName()}" else "宿主信息未就绪",
            title = title, summary = summary, tone = finalTone,
            enabled = features.count { it.enabled }, total = features.size,
            unavailable = unavailable, limited = limited, recorded = snapshot != null,
            checkHistory = adaptationDiagnostic?.history?.display()
    )
}
