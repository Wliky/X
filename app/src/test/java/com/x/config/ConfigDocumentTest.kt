package com.x.config

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class ConfigDocumentTest {
    private fun input(settings: String, host: String = "wechat", version: Int = 3) =
            """{"version":$version,"host":"$host","settings":$settings}""".toByteArray()
    private fun rejected(bytes: ByteArray, host: String = "wechat") =
            assertTrue(runCatching { ConfigDocument.decode(bytes, host) }.isFailure)

    @Test fun `引用复读手势仅随微信配置导入导出`() {
        val flags = mapOf(XSettings.KEY_SWIPE_QUOTE to true, XSettings.KEY_SWIPE_REPEAT to false)
        assertEquals(flags, ConfigDocument.decode(ConfigDocument.encode(flags, "wechat"), "wechat"))
        assertEquals(emptyMap<String, Any>(), ConfigDocument.decode(ConfigDocument.encode(flags, "qq"), "qq"))
    }

    @Test fun `实名后缀自己红包与评论防删开关随微信备份`() {
        val keys = listOf(XSettings.KEY_REAL_NAME_GROUP_NICKNAME,
                XSettings.KEY_RED_PACKET_GRAB_SELF, XSettings.KEY_SNS_COMMENT_ANTI_RECALL)
        for (enabled in listOf(true, false)) {
            val settings = keys.associateWith { enabled }
            assertEquals(settings, ConfigDocument.decode(ConfigDocument.encode(settings, "wechat"), "wechat"))
            assertTrue(ConfigDocument.decode(ConfigDocument.encode(settings, "qq"), "qq").isEmpty())
        }
        for (key in keys) {
            rejected(input("""{"$key":"true"}"""))
            rejected(input("""{"$key":true}""", "qq"), "qq")
        }
    }

    @Test fun `安全消息子开关随微信备份`() {
        val keys = listOf(XSettings.KEY_SEC_MSG_SEND, XSettings.KEY_SEC_MSG_ANTI)
        for (enabled in listOf(true, false)) {
            val settings = keys.associateWith { enabled }
            assertEquals(settings, ConfigDocument.decode(ConfigDocument.encode(settings, "wechat"), "wechat"))
            assertTrue(ConfigDocument.decode(ConfigDocument.encode(settings, "qq"), "qq").isEmpty())
        }
        for (key in keys) {
            rejected(input("""{"$key":"true"}"""))
            rejected(input("""{"$key":true}""", "qq"), "qq")
        }
    }

    @Test fun `群昵称掩码替换前缀随微信备份且限制长度`() {
        val settings = mapOf(XSettings.KEY_REAL_NAME_MASK_REPLACEMENT to "小")
        assertEquals(settings, ConfigDocument.decode(ConfigDocument.encode(settings, "wechat"), "wechat"))
        assertTrue(ConfigDocument.decode(ConfigDocument.encode(settings, "qq"), "qq").isEmpty())
        rejected(input("""{"real_name_mask_replacement":"${"a".repeat(XSettings.MAX_REAL_NAME_MASK_LENGTH + 1)}"}"""))
        rejected(input("""{"real_name_nick_prefix":""}"""))
    }

    @Test fun `评论删除标记随微信备份且限制长度`() {
        val settings = mapOf(XSettings.KEY_SNS_COMMENT_DELETED_MARK to "已删")
        assertEquals(settings, ConfigDocument.decode(ConfigDocument.encode(settings, "wechat"), "wechat"))
        assertTrue(ConfigDocument.decode(ConfigDocument.encode(settings, "qq"), "qq").isEmpty())
        val max = "a".repeat(XSettings.MAX_SNS_COMMENT_DELETED_MARK_LENGTH)
        assertEquals(mapOf(XSettings.KEY_SNS_COMMENT_DELETED_MARK to max),
                ConfigDocument.decode(input("""{"sns_comment_deleted_mark":"$max"}"""), "wechat"))
        rejected(input("""{"sns_comment_deleted_mark":"${max}a"}"""))
        rejected(input("""{"sns_comment_deleted_mark":"已删"}""", "qq"), "qq")
        rejected(input("""{"sns_comment_deleted_mark":true}"""))
    }

    @Test fun `导出只包含当前宿主的用户配置`() {
        val bytes = ConfigDocument.encode(mapOf("module_enabled" to true, "ui_theme" to "dark",
                "tablet_pad_entries" to "cache", "diag_status" to "ready", XConfig.KEY_QQ_SPLASH_AD to true), "wechat")
        assertEquals(mapOf("module_enabled" to true, "ui_theme" to "dark"), ConfigDocument.decode(bytes, "wechat"))
    }

    @Test fun `接口配置由独立段落导出且不进入模块设置`() {
        val secret = "mimo-private-key"
        val ai = Json.parseToJsonElement("""{"providers":[{"id":"mimo","key":"$secret"}]}""").jsonObject
        val api = Json.parseToJsonElement("""{"profiles":[{"id":"general"}]}""").jsonObject
        val bytes = ConfigDocument.encode(mapOf(
                "api_profiles" to "{\"secret\":\"$secret\"}",
                "api_active_profile" to "mimo",
                "capability_routes" to "{\"CHAT\":\"mimo\"}"), "wechat", ai, api)

        val document = ConfigDocument.read(bytes, "wechat")
        assertEquals(emptyMap<String, Any>(), document.settings)
        assertEquals(ai, document.ai)
        assertEquals(api, document.api)
        assertTrue(bytes.toString(Charsets.UTF_8).contains(secret))
    }

    @Test fun `QQ 导出只保留 QQ 配置且可省略接口段`() {
        val bytes = ConfigDocument.encode(mapOf(
                XConfig.KEY_ANTI_REVOKE to true,
                "ui_theme" to "dark",
                XSettings.KEY_GAME_EMOJI_MODE to "dice",
                XConfig.KEY_QQ_SPLASH_AD to true), "qq")
        val document = ConfigDocument.read(bytes, "qq")
        assertEquals(mapOf(XConfig.KEY_ANTI_REVOKE to true, "ui_theme" to "dark",
                XConfig.KEY_QQ_SPLASH_AD to true), document.settings)
        assertNull(document.ai)
        assertNull(document.api)
    }

    @Test fun `宿主版本及格式错误整体拒绝`() {
        rejected(input("{}", "qq"))
        rejected(input("{}", version = 1))
        rejected(input("{}", version = 2))
        rejected(input("{}", version = 4))
        rejected("[]".toByteArray())
        rejected(input("{\"module_enabled\":\"true\"}"))
        rejected(input("{\"module_enabled\":true,\"ui_theme\":1}"))
        rejected(input("{\"diag_status\":\"ready\"}"))
    }

    @Test fun `步数规则随微信备份且不包含当日进度`() {
        val settings = mapOf(XSettings.KEY_WECHAT_STEP_AUTO_STEP to "100",
                XSettings.KEY_WECHAT_STEP_AUTO_STOP to "15000",
                XSettings.KEY_WECHAT_STEP_QUIET_START to "22:00",
                XSettings.KEY_WECHAT_STEP_QUIET_END to "07:00")
        val values = settings + ("wechat_step_boost" to "500")
        assertEquals(settings, ConfigDocument.decode(ConfigDocument.encode(values, "wechat"), "wechat"))
        assertTrue(ConfigDocument.decode(ConfigDocument.encode(values, "qq"), "qq").isEmpty())
        rejected(input("""{"wechat_step_auto_step":"-10"}"""))
        rejected(input("""{"wechat_step_quiet_end":"25:00"}"""))
    }

    @Test fun `双宿主消息排版拒绝无穷和非法尺寸并允许默认值`() {
        for (host in listOf("wechat", "qq")) {
            for (invalid in listOf("NaN", "Infinity", "-5", "0", "1e30")) {
                rejected(input("""{"message_time_text_size":"$invalid"}""", host), host)
            }
            val valid = input("""{"message_time_text_size":"12.5","message_time_margin_h":"0","message_time_margin_v":""}""", host)
            assertEquals(3, ConfigDocument.decode(valid, host).size)
        }
    }

    @Test fun `超大文件及长值拒绝`() {
        rejected(ByteArray(ConfigDocument.MAX_BYTES + 1))
        rejected(input("{\"ui_theme\":\"${"a".repeat(16385)}\"}"))
    }
}
