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
        assertEquals(49, WeChatFeatures.all.size)
        assertEquals(6, FeatureRegistry.of(FeatureRegistry.QQ).size)
        assertEquals(55, FeatureRegistry.all.size)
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
    fun `朋友圈转发只声明原生转发所需的素材与流程能力`() {
        val forward = WeChatFeatures.FAKE_SNS_FORWARD
        assertEquals("转发朋友圈", forward.label)
        assertTrue(forward.optionalTargets.containsAll(listOf(
                "sns_core_down_manager", "sns_core_video_service", "sns_core_acc_path",
                "sns_image_download", "sns_video_download", "sns_video_cdn_media_id",
                "sns_video_full_path", "sns_video_finished_path", "sns_video_path",
                "sns_video_thumb_path", "sns_media_file_path", "sns_big_name", "sns_string_id", "sns_forward_done"
        )))
        assertTrue(forward.optionalTargets.none { it in setOf(
                "ai_text_scene", "net_scene_queue", "scheduled_send_image", "scheduled_send_video",
                "message_identity", "display_name", "ai_contact_exclusions", "ai_contact_invisible"
        ) })
        assertEquals(listOf("sns_menu_create", "sns_delete"), forward.requiredTargets)
    }

    @Test
    fun `伪互动通讯录沿用共享读取能力且不阻断随机模式`() {
        for (feature in listOf(WeChatFeatures.FAKE_SNS_LIKE, WeChatFeatures.FAKE_SNS_COMMENT)) {
            assertEquals(listOf("sns_menu_create", "sns_delete"), feature.requiredTargets)
            assertEquals(setOf("message_identity", "ai_contact_exclusions", "ai_contact_invisible",
                    "display_name", "sns_like_tuple"),
                    feature.optionalTargets.toSet())
        }
    }

    @Test
    fun `评论防删除声明独立展示与删除目标且不阻断动态防删除`() {
        val retention = WeChatFeatures.SNS_ANTI_RECALL
        assertEquals(listOf("sns_delete"), retention.requiredTargets)
        assertTrue(retention.optionalTargets.containsAll(listOf(
                "sns_comment_read", "sns_comment_bind", "sns_comment_format", "sns_comment_delete"
        )))
        assertFalse(retention.optionalTargets.contains("sns_menu_create"))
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
