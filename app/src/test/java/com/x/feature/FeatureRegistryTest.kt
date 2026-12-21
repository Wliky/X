package com.x.feature

import com.x.feature.qq.QqFeatures
import com.x.feature.wechat.WeChatFeatures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 功能清单按宿主拆分的单测。 */
class FeatureRegistryTest {

    @Test
    fun `每个宿主的清单数量固定`() {
        assertEquals(47, WeChatFeatures.all.size)
        assertEquals(6, FeatureRegistry.of(FeatureRegistry.QQ).size)
        assertEquals(53, FeatureRegistry.all.size)
    }

    @Test
    fun `编号不重复且归属正确`() {
        val items = FeatureRegistry.all
        assertEquals(items.size, items.map { it.id }.toSet().size)
        assertTrue(WeChatFeatures.all.all { it.hostId == FeatureRegistry.WECHAT })
        assertTrue(QqFeatures.all.all { it.hostId == FeatureRegistry.QQ })
    }

    @Test
    fun `微信清单覆盖全部设置页分组`() {
        assertEquals(
                setOf("CHAT", "MOMENTS", "ADS", "PAYMENT", "OTHER", "AI"),
                WeChatFeatures.all.map { it.group }.toSet()
        )
    }

    @Test
    fun `防撤回共用宿主配置键`() {
        assertEquals("anti_revoke", WeChatFeatures.ANTI_REVOKE.configKey)
        assertFalse(WeChatFeatures.ANTI_REVOKE.defaultEnabled)
        assertTrue(WeChatFeatures.ANTI_REVOKE.requiresHostApis)
    }

    @Test
    fun `加号菜单入口可关闭，设置页入口必开`() {
        assertFalse(WeChatFeatures.PLUS_MENU.locked)
        assertTrue(WeChatFeatures.SETTINGS_ENTRY.locked)
        assertTrue(WeChatFeatures.PLUS_MENU.defaultEnabled)
        assertTrue(WeChatFeatures.SETTINGS_ENTRY.defaultEnabled)
    }

    @Test
    fun `除加号菜单外可切换功能默认关闭`() {
        val toggleable = (WeChatFeatures.all + QqFeatures.all)
                .filter { it.toggleable && !it.locked && it.id != WeChatFeatures.PLUS_MENU.id }
        assertTrue(toggleable.all { !it.defaultEnabled })
    }

    @Test
    fun `收藏语音并入语音转发保存`() {
        assertNull(FeatureRegistry.find("favorite_voice"))
        assertTrue(WeChatFeatures.VOICE_FORWARD.toggleable)
    }

    @Test
    fun `按编号查功能`() {
        assertNotNull(FeatureRegistry.find("message_time"))
        assertEquals("消息时间", FeatureRegistry.find("message_time")?.label)
        assertNull(FeatureRegistry.find("missing"))
    }

    @Test
    fun `默认值跟随宿主行为`() {
        assertFalse(WeChatFeatures.MESSAGE_TIME.defaultEnabled)
        assertFalse(WeChatFeatures.SNS_ANTI_RECALL.defaultEnabled)
        assertTrue(WeChatFeatures.HOST_DIAGNOSTICS.defaultEnabled)
        assertTrue(QqFeatures.HOST_DIAGNOSTICS.defaultEnabled)
    }

    @Test
    fun `两个宿主的启动诊断各自独立`() {
        assertEquals("host_diagnostics", WeChatFeatures.HOST_DIAGNOSTICS.id)
        assertEquals("qq_host_diagnostics", QqFeatures.HOST_DIAGNOSTICS.id)
        assertEquals(
                WeChatFeatures.HOST_DIAGNOSTICS.configKey,
                QqFeatures.HOST_DIAGNOSTICS.configKey
        )
        assertEquals("OTHER", QqFeatures.HOST_DIAGNOSTICS.group)
    }
}
