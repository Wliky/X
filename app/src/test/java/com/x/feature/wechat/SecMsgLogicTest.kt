package com.x.feature.wechat

import com.x.config.XConfig
import com.x.config.XSettings
import com.x.feature.FeatureRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private class MergeFixture {
    companion object {
        @JvmStatic
        fun merge(message: String, xml: String, write: Boolean) {}

        @JvmStatic
        fun wrongReturn(message: String, xml: String, write: Boolean): Boolean = false

        @JvmStatic
        fun wrongXml(message: String, xml: Int, write: Boolean) {}

        @JvmStatic
        fun wrongWrite(message: String, xml: String, write: Int) {}

        @JvmStatic
        fun wrongCount(message: String, xml: String) {}
    }

    fun instanceMerge(message: String, xml: String, write: Boolean) {}
}

private class AntiFixture {
    class Msg

    companion object {
        @JvmStatic
        fun raw(msg: Msg): Boolean = true

        @JvmStatic
        fun full(msg: Msg): Boolean = true

        @JvmStatic
        fun fullOther(msg: Msg): Boolean = true

        @JvmStatic
        fun wrongParam(msg: String): Boolean = true

        @JvmStatic
        fun wrongReturn(msg: Msg): Int = 1
    }

    fun instanceRaw(msg: Msg): Boolean = true
}

private class ForeignAntiFixture {
    companion object {
        @JvmStatic
        fun foreign(msg: AntiFixture.Msg): Boolean = true
    }
}

/** 安全消息纯逻辑单测。 */
class SecMsgLogicTest {

    @Test
    fun `节点写入接口仅接受静态三参布尔写入方法`() {
        val merge = MergeFixture::class.java.getDeclaredMethod(
                "merge", String::class.java, String::class.java, Boolean::class.javaPrimitiveType
        )
        assertTrue(SecMsgLogic.mergeMatches(merge))
        for (name in listOf("wrongReturn", "wrongXml", "wrongWrite", "wrongCount")) {
            val method = MergeFixture::class.java.declaredMethods.single { it.name == name }
            assertFalse(name, SecMsgLogic.mergeMatches(method))
        }
        val instance = MergeFixture::class.java.getDeclaredMethod(
                "instanceMerge", String::class.java, String::class.java, Boolean::class.javaPrimitiveType
        )
        assertFalse(SecMsgLogic.mergeMatches(instance))
    }

    @Test
    fun `判定接口只接受静态单参布尔方法`() {
        val msg = AntiFixture.Msg::class.java
        val raw = AntiFixture::class.java.getDeclaredMethod("raw", msg)
        assertTrue(SecMsgLogic.rawMatches(raw))
        val instance = AntiFixture::class.java.getDeclaredMethod("instanceRaw", msg)
        assertFalse(SecMsgLogic.rawMatches(instance))
        val wrongReturn = AntiFixture::class.java.getDeclaredMethod("wrongReturn", msg)
        assertFalse(SecMsgLogic.rawMatches(wrongReturn))
    }

    @Test
    fun `反安全消息目标排除原始接口并去重`() {
        val msg = AntiFixture.Msg::class.java
        val raw = AntiFixture::class.java.getDeclaredMethod("raw", msg)
        val full = AntiFixture::class.java.getDeclaredMethod("full", msg)
        val fullOther = AntiFixture::class.java.getDeclaredMethod("fullOther", msg)
        val wrongParam = AntiFixture::class.java.getDeclaredMethod("wrongParam", String::class.java)
        val wrongReturn = AntiFixture::class.java.getDeclaredMethod("wrongReturn", msg)
        val instance = AntiFixture::class.java.getDeclaredMethod("instanceRaw", msg)
        val foreign = ForeignAntiFixture::class.java.getDeclaredMethod("foreign", msg)
        val targets = SecMsgLogic.antiTargets(
                raw,
                listOf(raw, full, fullOther, full, wrongParam, wrongReturn, instance, foreign)
        )
        assertEquals(listOf(full, fullOther), targets)
    }

    @Test
    fun `发送受总开关和发送子开关约束，反安全消息可独立开启`() {
        assertTrue(XSettings.DEFAULT_SEC_MSG_SEND)
        assertTrue(XSettings.DEFAULT_SEC_MSG_ANTI)
        val base = mapOf(
                XConfig.KEY_ENABLED to true,
                XConfig.KEY_SEC_MSG to true,
                XSettings.KEY_SEC_MSG_SEND to true,
                XSettings.KEY_SEC_MSG_ANTI to true
        )
        assertTrue(SecMsgLogic.sendEnabled(FakeConfig(base)))
        assertTrue(SecMsgLogic.antiEnabled(FakeConfig(base)))
        assertFalse(SecMsgLogic.sendEnabled(FakeConfig(base + (XConfig.KEY_ENABLED to false))))
        assertFalse(SecMsgLogic.antiEnabled(FakeConfig(base + (XConfig.KEY_ENABLED to false))))
        assertFalse(SecMsgLogic.sendEnabled(FakeConfig(base + (XConfig.KEY_SEC_MSG to false))))
        assertFalse(SecMsgLogic.antiEnabled(FakeConfig(base + (XConfig.KEY_SEC_MSG to false))))
        assertFalse(SecMsgLogic.sendEnabled(FakeConfig(base + (XSettings.KEY_SEC_MSG_SEND to false))))
        assertTrue(SecMsgLogic.antiEnabled(FakeConfig(base + (XSettings.KEY_SEC_MSG_SEND to false))))
        assertTrue(SecMsgLogic.sendEnabled(FakeConfig(base + (XSettings.KEY_SEC_MSG_ANTI to false))))
        assertFalse(SecMsgLogic.antiEnabled(FakeConfig(base + (XSettings.KEY_SEC_MSG_ANTI to false))))
        val defaults = FakeConfig(mapOf(XConfig.KEY_ENABLED to true, XConfig.KEY_SEC_MSG to true))
        assertTrue(SecMsgLogic.sendEnabled(defaults))
        assertTrue(SecMsgLogic.antiEnabled(defaults))
    }

    @Test
    fun `仅自发文本消息进入安全标记匹配`() {
        assertTrue(SecMsgLogic.isSelfText(1, 1))
        assertFalse(SecMsgLogic.isSelfText(0, 1))
        assertFalse(SecMsgLogic.isSelfText(1, 2))
    }

    @Test
    fun `功能编号配置与锚点依赖一致`() {
        val spec = FeatureRegistry.find("sec_msg")
        assertEquals("安全消息", spec?.label)
        assertEquals(WeChatFeatures.SEC_MSG.configKey, XConfig.KEY_SEC_MSG)
        assertEquals(XConfig.KEY_SEC_MSG, spec?.configKey)
        assertFalse(XConfig.DEFAULT_SEC_MSG)
        assertFalse(spec?.defaultEnabled ?: true)
        assertTrue(spec?.requiredTargets.orEmpty().containsAll(listOf(
                "ai_message_insert", "message_identity", "sec_msg_merge", "sec_msg_raw_sfn"
        )))
        assertFalse(spec?.requiredTargets.orEmpty().contains("ai_chat_plus_bind"))
        assertFalse(spec?.requiredTargets.orEmpty().contains("chat_send_click"))
        assertEquals(listOf("sec_msg_full_check"), spec?.optionalTargets)
    }
}
