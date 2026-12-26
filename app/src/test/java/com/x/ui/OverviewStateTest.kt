package com.x.ui

import com.x.compat.CompatibilityStatus
import com.x.diagnostics.AdaptationDiagnostic
import com.x.diagnostics.AdaptationFacts
import com.x.diagnostics.AdaptationIssue
import com.x.diagnostics.DiagnosticsSnapshot
import com.x.diagnostics.FeatureHealth
import com.x.diagnostics.HealthState
import com.x.host.HostVersion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OverviewStateTest {
    private val version = HostVersion(3220, "8.0.65", "", "微信")
    private val feature = FeatureUi(
            id = "example", title = "示例功能", summary = "", enabled = true,
            switchEnabled = true, badge = "就绪", requiredTargets = emptyList(),
            group = FeatureGroup.CHAT
    )

    private fun health(state: HealthState, failures: Long = 0) =
            FeatureHealth(feature.id, feature.title, state, 0, failures, "")

    private fun snapshot(state: HealthState = HealthState.READY) = DiagnosticsSnapshot(
            version = version.displayName(), status = CompatibilityStatus.AUTO.label(),
            features = listOf(health(state))
    )

    @Test fun missingOrOldSnapshotDoesNotClaimHealthy() {
        for (diagnostics in listOf(null, snapshot().copy(version = "8.0.64(3200)"))) {
            val state = hostOverview(version, CompatibilityStatus.AUTO, diagnostics, listOf(feature))
            assertEquals(OverviewTone.IDLE, state.tone)
            assertFalse(state.recorded)
            assertEquals("正在检查", state.title)
        }
    }

    @Test fun missingHostDoesNotClaimHealthyEvenWithRecords() {
        val state = hostOverview(null, null, snapshot(), listOf(feature))
        assertEquals(OverviewTone.IDLE, state.tone)
        assertFalse(state.recorded)
    }

    @Test fun enabledErrorsAndUnavailableFeaturesNeedAttention() {
        val blocked = feature.copy(id = "blocked", switchEnabled = false, blockedReason = "缺少 朋友圈详情时间")
        val state = hostOverview(version, CompatibilityStatus.PARTIAL,
                snapshot(HealthState.ERROR), listOf(feature, blocked))
        assertEquals(OverviewTone.ATTENTION, state.tone)
        assertEquals(listOf("example", "blocked"), state.unavailable.map { it.id })
        assertEquals(2, state.enabled)
    }

    @Test fun lockedFeatureWithRealFailureNeedsAttention() {
        val locked = feature.copy(locked = true, switchEnabled = false)
        val state = hostOverview(version, CompatibilityStatus.AUTO, snapshot(HealthState.ERROR), listOf(locked))
        assertEquals(OverviewTone.ATTENTION, state.tone)
        assertEquals(feature.id, state.unavailable.single().id)
    }

    @Test fun lockedFeatureIsNotCountedAsUnavailable() {
        val locked = feature.copy(id = "settings_entry", switchEnabled = false, locked = true)
        val state = hostOverview(version, CompatibilityStatus.AUTO, snapshot(), listOf(feature, locked))
        assertTrue(state.unavailable.isEmpty())
        assertEquals(OverviewTone.READY, state.tone)
    }

    @Test fun disabledFeatureProblemsStillAppearOnceWithAnnotation() {
        val state = hostOverview(version, CompatibilityStatus.PARTIAL,
                snapshot(HealthState.ERROR), listOf(feature.copy(enabled = false, switchEnabled = false)))
        assertEquals(listOf("example"), state.unavailable.map { it.id })
        assertFalse(state.unavailable.single().enabled)
        assertEquals(0, state.enabled)
    }

    @Test fun historicalFailuresDoNotBecomeCurrentErrors() {
        val diagnostics = snapshot().copy(features = listOf(health(HealthState.READY, failures = 12)))
        val state = hostOverview(version, CompatibilityStatus.AUTO, diagnostics, listOf(feature))
        assertTrue(state.unavailable.isEmpty())
        assertEquals(OverviewTone.READY, state.tone)
    }

    @Test fun currentInitializationFailureOverridesHealthySameVersionRecord() {
        val failure = AdaptationDiagnostic("适配未完成", AdaptationFacts.EMPTY,
                listOf(AdaptationIssue("initialization", "未完成", "初始化失败")))
        val state = hostOverview(version, CompatibilityStatus.AUTO, snapshot(), listOf(feature), failure)
        assertEquals(OverviewTone.BLOCKED, state.tone)
        assertEquals("适配中断", state.title)
        assertTrue(state.recorded)
    }

    @Test fun optionalLiveIssueDoesNotOverrideHealthyRecord() {
        val diagnostic = AdaptationDiagnostic("适配通过", AdaptationFacts.EMPTY,
                listOf(AdaptationIssue("optional", "缺失", "可选接口", expected = true)))
        val state = hostOverview(version, CompatibilityStatus.AUTO, snapshot(), listOf(feature), diagnostic)
        assertEquals(OverviewTone.READY, state.tone)
    }

    @Test fun fullInterfaceHitsCountAsReadyOnAnyVersion() {
        val state = hostOverview(version, CompatibilityStatus.AUTO,
                snapshot().copy(status = CompatibilityStatus.AUTO.label()), listOf(feature))
        assertEquals(OverviewTone.READY, state.tone)
        assertEquals("运行正常", state.title)
        assertTrue(state.unavailable.isEmpty())
    }

    @Test fun disabledFeatureProblemsNeedHomeAttention() {
        val state = hostOverview(version, CompatibilityStatus.AUTO,
                snapshot(HealthState.ERROR), listOf(feature.copy(enabled = false)))
        assertEquals(OverviewTone.ATTENTION, state.tone)
        assertEquals("功能异常", state.title)
        assertEquals("1 项功能异常，均未开启", state.summary)
        assertFalse(state.unavailable.single().enabled)
        assertEquals(1, state.unavailable.size)
    }

    @Test fun restartOutranksReadyButNotIssues() {
        val ready = hostOverview(version, CompatibilityStatus.AUTO,
                snapshot().copy(status = CompatibilityStatus.AUTO.label()), listOf(feature),
                pendingRestart = PendingRestart(mapOf("adaptation" to "适配结果已更新")))
        assertEquals(OverviewTone.RESTART, ready.tone)
        assertEquals("等待重启", ready.title)

        val blocked = hostOverview(version, null, snapshot(), listOf(feature),
                pendingRestart = PendingRestart(mapOf("adaptation" to "适配结果已更新")))
        assertEquals(OverviewTone.BLOCKED, blocked.tone)
        assertEquals("版本阻断", blocked.title)
    }

    @Test fun homeStatusPrefersIssuesThenRestartThenSuccess() {
        val restart = PendingRestart(mapOf("settings" to "已修改"))
        val ready = hostOverview(version, CompatibilityStatus.AUTO, snapshot(), listOf(feature))
        assertEquals("运行正常", ready.title)
        assertEquals("接口与钩子已就绪，没有发现异常", ready.summary)
        assertEquals("等待重启",
                hostOverview(version, CompatibilityStatus.AUTO, snapshot(), listOf(feature),
                        pendingRestart = restart).title)

        val issue = hostOverview(version, CompatibilityStatus.PARTIAL, snapshot(HealthState.ERROR), listOf(feature),
                pendingRestart = restart)
        assertEquals("部分失效", issue.title)
        assertEquals("1 项功能异常，均已开启", issue.summary)
        val unsupported = hostOverview(version, null, snapshot(), listOf(feature))
        assertEquals("版本阻断", unsupported.title)
        assertEquals("等待重启",
                hostOverview(version, CompatibilityStatus.AUTO, snapshot(), listOf(feature),
                        pendingRestart = PendingRestart(mapOf("adaptation" to "适配结果已更新"))).title)
    }

    @Test fun partialFeatureStaysUsableAndIsListedSeparately() {
        val partialHealth = FeatureHealth(
                feature.id, feature.title, HealthState.PARTIAL, 0, 0,
                "部分接口已变化，待适配：应用上下文"
        )
        val state = hostOverview(version, CompatibilityStatus.AUTO,
                DiagnosticsSnapshot(
                        version = version.displayName(),
                        status = CompatibilityStatus.AUTO.label(),
                        features = listOf(partialHealth)
                ),
                listOf(feature))
        assertEquals(OverviewTone.READY, state.tone)
        assertEquals("运行正常", state.title)
        assertTrue(state.unavailable.isEmpty())
        assertEquals(listOf("example"), state.limited.map { it.id })
        assertEquals("接口与钩子已就绪，1 项功能有个别子项未适配", state.summary)
        assertFalse(state.limited.single().unavailable())
    }

    @Test fun unavailableListDeduplicatesByFeatureAndAnnotatesNoActionItems() {
        val healthy = feature
        val broken = feature.copy(id = "broken", title = "功能b", blockedReason = "缺少 会话列表")
        val disabled = feature.copy(id = "disabled", enabled = false, blockedReason = "缺少 会话列表")
        val overview = hostOverview(version, CompatibilityStatus.AUTO, snapshot(),
                listOf(healthy, disabled, broken, broken))
        assertEquals("2 项功能异常，其中 1 项已开启", overview.summary)
        assertEquals(listOf("broken", "disabled"), overview.unavailable.map { it.id })
        assertEquals("缺少 会话列表", overview.unavailable.first().pendingReason())
        assertTrue(overview.unavailable.first().enabled)
        assertFalse(overview.unavailable.last().enabled)
    }

    @Test fun pendingRestartDoesNotTurnWaitingRecordIntoSuccess() {
        val state = hostOverview(version, CompatibilityStatus.AUTO, null, listOf(feature),
                pendingRestart = PendingRestart(mapOf("settings" to "已修改")))
        assertEquals(OverviewTone.IDLE, state.tone)
        assertEquals("正在检查", state.title)
        assertFalse(state.recorded)
    }

    @Test fun deviceDescriptionTrimsMarketNameAndAvoidsCaseInsensitiveMakerDuplication() {
        assertEquals("XIAOMI 13 (arm64-v8a)",
                deviceDescription(" Xiaomi ", "2211133C", " arm64-v8a ", " XIAOMI 13 "))
        assertEquals("Xiaomi 13", deviceDescription("Xiaomi", "2211133C", null, "13"))
    }

    @Test fun unavailableMarketNameFallsBackToFinalModelDescription() {
        for (marketName in listOf(null, "", "   ")) {
            assertEquals("Xiaomi 2211133C (arm64-v8a)",
                    deviceDescription("Xiaomi", "2211133C", "arm64-v8a", marketName))
        }
        assertEquals("Pixel 9", deviceDescription("", " Pixel 9 ", " "))
    }

    @Test fun deviceDescriptionIncludesModelAndAbiWithoutDuplicatingMaker() {
        assertEquals("Xiaomi 13 (arm64-v8a)", deviceDescription("Xiaomi", "13", "arm64-v8a"))
        assertEquals("Xiaomi 13 (arm64-v8a)", deviceDescription("Xiaomi", "Xiaomi 13", "arm64-v8a"))
        assertEquals("Xiaomi 13 (arm64-v8a)",
                deviceDescription("Xiaomi", "2211133C", "arm64-v8a", "Xiaomi 13"))
        assertEquals("未知设备", deviceDescription("", "", null))
    }

}
