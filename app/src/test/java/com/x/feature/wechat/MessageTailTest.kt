package com.x.feature.wechat

import com.x.config.XConfig
import com.x.config.XSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 消息小尾巴的判定与来源消息 XML。 */
class MessageTailTest {

    private val label = SourceLabel("wxb1753a8e51d9d32d", "酷安")

    private fun config(enabled: Boolean, source: String = label.encoded) = FakeConfig(
            mapOf(
                    XConfig.KEY_MESSAGE_TAIL to enabled,
                    XSettings.KEY_MESSAGE_TAIL_SOURCE_LABEL to source
            )
    )

    @Test
    fun `开关或来源未就绪时不附加小尾巴`() {
        assertNull(MessageTailLogic.tail(FakeConfig()))
        assertNull(MessageTailLogic.tail(config(false)))
        assertNull(MessageTailLogic.tail(config(true, "")))
        assertNull(MessageTailLogic.tail(config(true, "only-name")))
    }

    @Test
    fun `开启后使用消息小尾巴的应用来源`() {
        val tail = MessageTailLogic.tail(config(true))
        assertNotNull(tail)
        assertEquals(label, tail)
    }

    @Test
    fun `消息尾巴来源与朋友圈小尾巴分开`() {
        val momentsOnly = FakeConfig(
                mapOf(
                        XConfig.KEY_MESSAGE_TAIL to true,
                        XSettings.KEY_MOMENTS_SOURCE_LABEL to label.encoded,
                        XSettings.KEY_MOMENTS_SOURCE_RANDOM to true
                )
        )
        assertNull(MessageTailLogic.tail(momentsOnly))
        assertEquals(
                label,
                SourceLabel.resolve(
                        FakeConfig(mapOf(XSettings.KEY_MOMENTS_SOURCE_LABEL to label.encoded)),
                        XSettings.KEY_MOMENTS_SOURCE_LABEL,
                        XSettings.KEY_MOMENTS_SOURCE_RANDOM
                )
        )
    }

    @Test
    fun `只接管普通文字发送`() {
        assertTrue(MessageTailLogic.accepts("你好", null))
        assertTrue(MessageTailLogic.accepts(" 你好 ", emptyMap<Any, Any>()))
        assertFalse(MessageTailLogic.accepts("", null))
        assertFalse(MessageTailLogic.accepts("   ", null))
        assertFalse(MessageTailLogic.accepts("/help", null))
        assertFalse(MessageTailLogic.accepts(" /help", null))
        assertFalse(MessageTailLogic.accepts("你好", mapOf("atuserlist" to "wxid_friend")))
    }

    @Test
    fun `来源卡片保留正文并附带应用名`() {
        val xml = MessageTailLogic.appMsgXml(label, "你好 <&> \"世界\"")
        assertTrue(xml.startsWith("<msg><appmsg appid=\"wxb1753a8e51d9d32d\" sdkver=\"0\">"))
        assertTrue(xml.contains("<title>你好 &lt;&amp;&gt; &quot;世界&quot;</title>"))
        assertTrue(xml.contains("<type>5</type>"))
        assertTrue(xml.contains("<url>https://weixin.qq.com/</url>"))
        assertTrue(xml.contains("<sourcedisplayname>酷安</sourcedisplayname>"))
        assertTrue(xml.contains("<thumburl></thumburl>"))
        assertTrue(xml.endsWith("</appmsg><appinfo><version>1</version><appid>wxb1753a8e51d9d32d</appid>" +
                "<appname>酷安</appname></appinfo></msg>"))
    }

    @Test
    fun `来源卡片附带发送者头像并转义地址`() {
        val avatar = " https://wx.qlogo.cn/mmhead/abc/0?x=1&y=2 "
        val xml = MessageTailLogic.appMsgXml(label, "你好", avatar)
        assertTrue(xml.contains("<thumburl>https://wx.qlogo.cn/mmhead/abc/0?x=1&amp;y=2</thumburl>"))
        assertFalse(xml.contains("https://wx.qlogo.cn/mmhead/abc/0?x=1&y=2</thumburl>"))
    }

    @Test
    fun `发送提取应用消息片段时保留应用信息`() {
        val xml = MessageTailLogic.appMsgXml(label, "你好")
        val start = xml.indexOf("<appmsg")
        val end = xml.indexOf("</appmsg>") + "</appmsg>".length
        assertTrue(start >= 0 && start < end)
        val extracted = xml.substring(start, end)
        assertFalse(extracted.contains("<appinfo>"))
        val payload = MessageTailLogic.keepAppInfo(extracted, xml)
        assertTrue(payload.startsWith("<appmsg appid=\"wxb1753a8e51d9d32d\" sdkver=\"0\">"))
        assertTrue(payload.contains("<title>你好</title>"))
        assertTrue(payload.endsWith("</appmsg><appinfo><version>1</version><appid>wxb1753a8e51d9d32d</appid>" +
                "<appname>酷安</appname></appinfo>"))
    }

    @Test
    fun `序列化结果缺少来源信息时补充`() {
        val xml = MessageTailLogic.appMsgXml(label, "你好")
        val raw = "<msg><appmsg appid=\"wxb1753a8e51d9d32d\" sdkver=\"0\"><title>你好</title></appmsg></msg>"
        assertEquals(
                "<msg><appmsg appid=\"wxb1753a8e51d9d32d\" sdkver=\"0\"><title>你好</title></appmsg>" +
                        "<appinfo><version>1</version><appid>wxb1753a8e51d9d32d</appid>" +
                        "<appname>酷安</appname></appinfo></msg>",
                MessageTailLogic.withAppInfo(raw, label)
        )
        assertEquals(xml, MessageTailLogic.withAppInfo(xml, label))
    }

    @Test
    fun `随机尾巴从应用预设中选择来源`() {
        val random = FakeConfig(
                mapOf(
                        XConfig.KEY_MESSAGE_TAIL to true,
                        XSettings.KEY_MESSAGE_TAIL_SOURCE_RANDOM to true,
                        XSettings.KEY_MESSAGE_TAIL_SOURCE_LABEL to ""
                )
        )
        val tail = MessageTailLogic.tail(random)
        assertNotNull(tail)
        assertTrue(tail in SourceLabel.presets)
        val resolve = SourceLabel.resolve(
                random, XSettings.KEY_MESSAGE_TAIL_SOURCE_LABEL, XSettings.KEY_MESSAGE_TAIL_SOURCE_RANDOM
        )
        assertNotNull(resolve)
        assertTrue(resolve in SourceLabel.presets)
    }

    @Test
    fun `正文去除 XML 不允许的控制字符`() {
        val xml = MessageTailLogic.appMsgXml(label, "你\u0001好\n第二行\u0007")
        assertTrue(xml.contains("<title>你好\n第二行</title>"))
        assertFalse(xml.contains("\u0001"))
        assertFalse(xml.contains("\u0007"))
    }
}
