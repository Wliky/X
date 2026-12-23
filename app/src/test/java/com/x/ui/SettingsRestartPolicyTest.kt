package com.x.ui

import com.x.config.XConfig
import com.x.config.XSettings
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test

class SettingsRestartPolicyTest {
    @Test
    fun startupSettingsNeedRestart() {
        assertTrue(SettingsRestartPolicy.requiresRestart(XConfig.KEY_DISABLE_HOT_UPDATE))
        assertTrue(SettingsRestartPolicy.requiresRestart(XConfig.KEY_ENABLED))
    }

    @Test
    fun liveFeatureAndAppearanceChangesDoNotNeedRestart() {
        assertFalse(SettingsRestartPolicy.requiresRestart(XConfig.KEY_ANTI_REVOKE))
        assertFalse(SettingsRestartPolicy.requiresRestart(XConfig.KEY_MESSAGE_TIME))
        assertFalse(SettingsRestartPolicy.requiresRestart("message_time_pattern"))
        assertFalse(SettingsRestartPolicy.changed(emptyMap<String, Any>(), mapOf(XConfig.KEY_ANTI_REVOKE to true)))
    }

    @Test
    fun cachedDisplaySwitchesDoNotRequireRestart() {
        val flags = mapOf(
                XSettings.KEY_REAL_NAME_GROUP_NICKNAME to false,
                XSettings.KEY_RED_PACKET_GRAB_SELF to true,
                XSettings.KEY_SNS_COMMENT_ANTI_RECALL to true
        )
        assertTrue(flags.keys.none(SettingsRestartPolicy::requiresRestart))
        assertFalse(SettingsRestartPolicy.changed(emptyMap<String, Any>(), flags))
        assertTrue(ChatUi().realNameGroupNickname)
        assertFalse(ToolsUi().redPacketGrabSelf)
        assertFalse(MomentsUi().commentAntiRecallEnabled)
    }

    @Test
    fun explicitDefaultsAreEquivalentToAbsentSettings() {
        assertFalse(SettingsRestartPolicy.changed(emptyMap<String, Any>(), mapOf(
                XConfig.KEY_ENABLED to XConfig.DEFAULT_ENABLED,
                XConfig.KEY_DISABLE_HOT_UPDATE to XConfig.DEFAULT_DISABLE_HOT_UPDATE
        )))
    }

    @Test
    fun importDetectsStartupChangesInBothDirections() {
        val before = mapOf(XConfig.KEY_DISABLE_HOT_UPDATE to false)
        val after = mapOf(XConfig.KEY_DISABLE_HOT_UPDATE to true)
        assertTrue(SettingsRestartPolicy.changed(before, after))
        assertTrue(SettingsRestartPolicy.changed(after, before))
        assertTrue(SettingsRestartPolicy.changed(emptyMap<String, Any>(), mapOf(XConfig.KEY_ENABLED to false)))
    }

    @Test
    fun changesAcrossSettingsVisitsMergeAndRevertingRemovesOnlyThatSetting() {
        val changes = RestartChanges()
        val baseline = mapOf(XConfig.KEY_ENABLED to true, XConfig.KEY_DISABLE_HOT_UPDATE to false)
        changes.capture(baseline)
        changes.update(baseline + (XConfig.KEY_ENABLED to false))
        changes.record("cache", "缓存已删除")
        changes.capture(mapOf(XConfig.KEY_ENABLED to false))
        changes.update(mapOf(XConfig.KEY_ENABLED to false, XConfig.KEY_DISABLE_HOT_UPDATE to true))
        assertEquals(3, changes.snapshot().reasons.size)
        changes.update(baseline + (XConfig.KEY_DISABLE_HOT_UPDATE to true))
        assertEquals(setOf(XConfig.KEY_DISABLE_HOT_UPDATE, "cache"), changes.snapshot().reasons.keys)
        changes.update(baseline)
        assertEquals(mapOf("cache" to "缓存已删除"), changes.snapshot().reasons)
    }

    @Test
    fun freshProcessHasNoRestartDebtAndRecommendationIsDistinctFromRequiredChanges() {
        val changes = RestartChanges()
        changes.capture(emptyMap<String, Any>())
        assertFalse(changes.snapshot().isPending)
        changes.record("adaptation", "建议重启")
        assertTrue(changes.snapshot().suggestedOnly)
        changes.record("recovered", "恢复的功能待重启")
        assertFalse(changes.snapshot().suggestedOnly)
        changes.record("recovered", null)
        changes.record("adaptation", null)
        assertFalse(changes.snapshot().isPending)
    }
}
