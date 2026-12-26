package com.x.ui

import com.x.diagnostics.FeatureHealth
import com.x.diagnostics.HealthState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FeatureSearchTest {

    private fun FeatureUi.matchesSearch(query: String) = FeatureSearch(listOf(this)).find(query).isNotEmpty()

    @Test fun choiceSearchCombinesFieldsAndKeepsTheDefaultOptionAcrossTabs() {
        val fallback = XChoiceOverlay.Choice("", "默认")
        val friend = XChoiceOverlay.Choice("Alex", "小明", "北京", "好友")
        val group = XChoiceOverlay.Choice("team", "小明群", "北京", "群聊")
        val choices = listOf(fallback, friend, group)
        assertEquals(listOf(friend), filterChoices(choices, "小明  ALEX 北京", "全部"))
        assertEquals(listOf(fallback, group), filterChoices(choices, "", "群聊"))
        assertTrue(filterChoices(choices, "team", "好友").isEmpty())
    }

    private val feature = FeatureUi(
            id = "fake_sns_like",
            title = "朋友圈伪集赞",
            summary = "在本机动态添加虚构点赞",
            enabled = false,
            switchEnabled = true,
            badge = "已关闭",
            requiredTargets = emptyList(),
            group = FeatureGroup.MOMENTS
    )

    @Test
    fun matchesTitleAndSummary() {
        assertTrue(feature.matchesSearch("朋友圈 本机"))
        assertFalse(feature.matchesSearch("对方"))
    }

    @Test
    fun matchesNormalizedFeatureIdsAndGroup() {
        assertTrue(feature.matchesSearch("fake_sns"))
        assertTrue(feature.matchesSearch("朋友圈"))
    }

    @Test
    fun requiresEverySearchTermAndAllowsBlankQuery() {
        assertFalse(feature.matchesSearch("点赞 语音"))
        assertTrue(feature.matchesSearch("  "))
    }

    @Test
    fun unavailableReasonIsVisibleAndSearchableUntilFeatureBecomesAvailable() {
        val blocked = feature.copy(
                switchEnabled = false,
                badge = "待适配",
                blockedReason = "缺少 朋友圈详情时间"
        )
        assertTrue(blocked.listSummary().contains("缺少 朋友圈详情时间"))
        assertTrue(blocked.matchesSearch("详情时间"))
        val available = blocked.copy(switchEnabled = true, blockedReason = "")
        assertFalse(available.listSummary().contains("缺少 朋友圈详情时间"))
        assertFalse(available.matchesSearch("详情时间"))
    }

    @Test
    fun installFailureDisablesSwitchButPreservesUserChoice() {
        val enabled = feature.copy(enabled = true)
        val broken = enabled.withHealth(
                FeatureHealth(
                        id = enabled.id,
                        title = enabled.title,
                        state = HealthState.ERROR,
                        hits = 0L,
                        failures = 1L,
                        error = "资料页缺少 initView"
                ),
                ""
        )
        assertTrue(broken.enabled)
        assertFalse(broken.switchEnabled)
        assertTrue(broken.unavailable())
        assertTrue(broken.listSummary().contains("资料页缺少 initView"))
    }

    @Test
    fun issueReasonPrefersBlockedThenLimitationThenPageFallback() {
        val both = feature.copy(blockedReason = "缺少接口 A", limitationReason = "部分受限")
        assertEquals("缺少接口 A", both.issueReason("页面兜底"))
        assertEquals("部分受限", feature.copy(limitationReason = "部分受限").issueReason("页面兜底"))
        assertEquals("页面兜底", feature.issueReason("页面兜底"))
        assertEquals("", feature.issueReason())
    }

    @Test
    fun pendingReasonKeepsRuntimeBadgeWhenNothingIsMissing() {
        assertEquals("运行状态：已关闭", feature.pendingReason())
    }

    @Test
    fun partialFeatureKeepsSummaryAndReadableLimitation() {
        val partial = feature.copy(
                enabled = true,
                healthState = HealthState.PARTIAL,
                limitationReason = com.x.diagnostics.FeatureCapability.PARTIAL_CHANGED + "：朋友圈对象"
        )
        assertTrue(partial.limited())
        assertFalse(partial.unavailable())
        assertFalse(partial.listSummary().contains(com.x.diagnostics.FeatureCapability.PARTIAL_CHANGED))
        assertEquals("在本机动态添加虚构点赞", partial.listSummary())
        assertEquals("朋友圈对象", partial.limitationDetail())
        assertEquals("发送失败", partial.copy(limitationReason = "发送失败").limitationDetail())
    }

    @Test
    fun healthStateDoesNotDependOnDisplayBadge() {
        val stateOnly = feature.copy(
                switchEnabled = true,
                badge = "已关闭",
                healthState = HealthState.ERROR
        )
        assertTrue(stateOnly.hasIssue())
        assertTrue(stateOnly.unavailable())
    }

    @Test
    fun aiFeaturesStayOffTheGeneralFeatureTab() {
        assertTrue(feature.onFeatureTab())
        assertFalse(feature.copy(kind = FeatureKind.AI, group = FeatureGroup.AI).onFeatureTab())
    }

    @Test
    fun sectionTitlesGroupByUseAndAreSearchable() {
        val emoji = feature.copy(id = "emoji_save", title = "表情保存", group = FeatureGroup.CHAT)
        val chat = feature.copy(id = "plain_chat", title = "聊天消息", group = FeatureGroup.CHAT)
        assertEquals("语音与图片", emoji.sectionTitle())
        assertEquals("聊天消息", chat.sectionTitle())
        assertEquals(listOf("emoji_save"), FeatureSearch(listOf(emoji, chat)).find("语音与图片").map { it.id })
        assertEquals(listOf("emoji_save", "plain_chat"), FeatureSearch(listOf(emoji, chat)).find("聊天").map { it.id })
    }

    @Test
    fun diagnosticsStayOffTheGeneralFeatureTab() {
        val diagnostic = feature.copy(id = "host_diagnostics", kind = FeatureKind.DIAGNOSTICS, group = FeatureGroup.OTHER)
        val plus = feature.copy(id = "plus_menu", group = FeatureGroup.OTHER)
        val ai = feature.copy(id = "ai", kind = FeatureKind.AI)
        assertFalse(diagnostic.onFeatureTab())
        assertEquals(listOf(feature, plus), featureTabItems(listOf(diagnostic, feature, ai, plus)))
        assertEquals(listOf(feature), featureTabItems(listOf(diagnostic, feature, ai)))
    }
}
