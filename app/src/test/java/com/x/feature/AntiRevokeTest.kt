package com.x.feature

import com.x.feature.wechat.RevokeEntrySignature
import com.x.feature.wechat.RevokeEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Method

private const val XML = "<sysmsg type=\"revokemsg\"><revokemsg><msgid>123456</msgid>" +
        "<newmsgid>789</newmsgid><replacemsg><![CDATA[你撤回了一条消息]]></replacemsg>" +
        "<content>test &amp; &lt;ok&gt;</content></revokemsg></sysmsg>"

private const val OTHER_XML = "<sysmsg><revokemsg><msgid>123456</msgid>" +
        "<newmsgid>789</newmsgid><replacemsg><![CDATA[\"昵称\" 撤回了一条消息]]></replacemsg>" +
        "</revokemsg></sysmsg>"

private val SIX = arrayOf(
        String::class.java, java.lang.Long.TYPE, Any::class.java,
        String::class.java, String::class.java, String::class.java
)

private class RevokeFixture {
    fun revoke(a: String, b: Long, c: Any?, d: String, e: String, f: String) {}
    fun intSecond(a: String, b: Int, c: Any?, d: String, e: String, f: String) {}
    fun fiveParams(a: String, b: Long, c: Any?, d: String, e: String) {}
    fun returnsInt(a: String, b: Long, c: Any?, d: String, e: String, f: String): Int = 0
    fun badFirst(a: Int, b: Long, c: Any?, d: String, e: String, f: String) {}
    fun badLast(a: String, b: Long, c: Any?, d: String, e: String, f: Int) {}
}

private class Wrapped(@JvmField val d: String)

private class Add(
        @JvmField val e: Any = Wrapped("wxid_sender"),
        @JvmField val f: String = "wxid_me",
        @JvmField val h: Any = XML,
        @JvmField val r: Long = 0L
)

private class Payload(@JvmField val a: Any = Add())

private fun fixture(name: String, vararg params: Class<*>): Method =
        RevokeFixture::class.java.getDeclaredMethod(name, *params)

/** 防撤回移植逻辑单测。 */
class AntiRevokeTest {

    /** 六参 void 撤回入口通过签名校验。 */
    @Test
    fun acceptsRevokeEntry() {
        assertTrue(RevokeEntrySignature.matches(fixture("revoke", *SIX)))
    }

    /** 第二参不是 long 时不通过。 */
    @Test
    fun rejectsWrongSecondParam() {
        val params = SIX.copyOf()
        params[1] = java.lang.Integer.TYPE
        assertFalse(RevokeEntrySignature.matches(fixture("intSecond", *params)))
    }

    /** 参数个数不是六个时不通过。 */
    @Test
    fun rejectsWrongParamCount() {
        assertFalse(RevokeEntrySignature.matches(fixture("fiveParams", *SIX.copyOfRange(0, 5))))
    }

    /** 返回类型不是 void 时不通过。 */
    @Test
    fun rejectsNonVoidReturn() {
        assertFalse(RevokeEntrySignature.matches(fixture("returnsInt", *SIX)))
    }

    /** 首参与尾参类型不符时不通过。 */
    @Test
    fun rejectsWrongStringParams() {
        val first = SIX.copyOf()
        first[0] = java.lang.Integer.TYPE
        assertFalse(RevokeEntrySignature.matches(fixture("badFirst", *first)))
        val last = SIX.copyOf()
        last[5] = java.lang.Integer.TYPE
        assertFalse(RevokeEntrySignature.matches(fixture("badLast", *last)))
    }

    /** 撤回载荷解析出全部字段并判定为自己撤回。 */
    @Test
    fun readsRevokeEvent() {
        val event = RevokeEvent.read(
                listOf("wxid_talker", 111L, Payload(), "你撤回了一条消息", "", "")
        )
        assertEquals("wxid_talker", event.talker)
        assertEquals(111L, event.svrId)
        assertEquals(123456L, event.originSvrId)
        assertEquals(789L, event.newMsgId)
        assertEquals("wxid_sender", event.from)
        assertTrue(event.self)
        assertEquals(123456L, event.eventId())
    }

    /** 对方撤回不判为自己撤回。 */
    @Test
    fun readsOtherRevoke() {
        val event = RevokeEvent.read(
                listOf("wxid_talker", 111L, Payload(Add(h = OTHER_XML)), "\"昵称\" 撤回了一条消息", "", "")
        )
        assertFalse(event.self)
    }

    /** 原生提示原文随载荷一起带出，参数缺失时回退 XML。 */
    @Test
    fun readsNativeNotice() {
        val fromArg = RevokeEvent.read(
                listOf("wxid_talker", 111L, Payload(Add(h = OTHER_XML)), "\"昵称\" 撤回了一条消息", "", "")
        )
        assertEquals("\"昵称\" 撤回了一条消息", fromArg.nativeNotice)
        val fromXml = RevokeEvent.read(listOf("wxid_talker", 111L, Payload(Add(h = OTHER_XML)), "", "", ""))
        assertEquals("\"昵称\" 撤回了一条消息", fromXml.nativeNotice)
    }

    /** 原生提示里的昵称支持三种引号写法与无引号写法。 */
    @Test
    fun readsNoticeName() {
        assertEquals("昵称", RevokeEvent.noticeName("\"昵称\" 撤回了一条消息"))
        assertEquals("昵称", RevokeEvent.noticeName("“昵称”撤回了一条消息"))
        assertEquals("昵称", RevokeEvent.noticeName("「昵称」撤回了一条消息"))
        assertEquals("昵称", RevokeEvent.noticeName("昵称撤回了一条消息"))
        assertEquals("", RevokeEvent.noticeName("你撤回了一条消息"))
        assertEquals("", RevokeEvent.noticeName(""))
        assertEquals("", RevokeEvent.noticeName(null))
    }

    /** 表情正文里的 fromusername 能取出发送者。 */
    @Test
    fun readsFromUserNameAttribute() {
        val xml = "<msg><emoji fromusername=\"wxid_member\" tousername=\"1@chatroom\"/></msg>"
        assertEquals("wxid_member", RevokeEvent.xmlAttribute(xml, "fromusername"))
        assertEquals("", RevokeEvent.xmlAttribute(xml, "missing"))
        assertEquals("", RevokeEvent.xmlAttribute(null, "fromusername"))
    }

    /** 去重键在 originSvrId 缺失时回退到入口 svrId。 */
    @Test
    fun eventIdFallsBackToSvrId() {
        val event = RevokeEvent.read(listOf("t", 222L, null, "", "", ""))
        assertEquals(222L, event.eventId())
    }

    /** XML 里的 newmsgid 缺失时回退到载荷的 r 字段。 */
    @Test
    fun newMsgIdFallsBackToPayload() {
        val xml = "<revokemsg><msgid>42</msgid></revokemsg>"
        val add = Add(h = xml, r = 555L)
        val event = RevokeEvent.read(listOf("t", 1L, Payload(add), "", "", ""))
        assertEquals(42L, event.originSvrId)
        assertEquals(555L, event.newMsgId)
    }

    /** XML 标签内容解出 CDATA 与实体转义。 */
    @Test
    fun readsXmlTag() {
        assertEquals("你撤回了一条消息", RevokeEvent.xmlTag(XML, "replacemsg"))
        assertEquals("test & <ok>", RevokeEvent.xmlTag(XML, "content"))
        assertEquals("", RevokeEvent.xmlTag(XML, "missing"))
        assertEquals("", RevokeEvent.xmlTag(null, "msgid"))
    }

    /** XML 长整数非法时返回零。 */
    @Test
    fun readsXmlLong() {
        assertEquals(123456L, RevokeEvent.xmlLong(XML, "msgid"))
        assertEquals(0L, RevokeEvent.xmlLong("<msgid>abc</msgid>", "msgid"))
        assertEquals(0L, RevokeEvent.xmlLong("", "msgid"))
    }

    /** 自撤回文案的三种写法都能识别。 */
    @Test
    fun detectsSelfRecallText() {
        assertTrue(RevokeEvent.startsWithSelf("你撤回了一条消息"))
        assertTrue(RevokeEvent.startsWithSelf("\"你\"撤回了一条消息"))
        assertTrue(RevokeEvent.startsWithSelf("“你”撤回了一条消息"))
        assertFalse(RevokeEvent.startsWithSelf("\"昵称\" 撤回了一条消息"))
        assertFalse(RevokeEvent.startsWithSelf(null))
    }

    /** 包装字段通过 d 取到字符串。 */
    @Test
    fun readsWrappedStringField() {
        assertEquals("wxid_sender", RevokeEvent.stringField(Add(), "e"))
        assertEquals("wxid_me", RevokeEvent.stringField(Add(), "f"))
        assertEquals("", RevokeEvent.stringField(Add(), "missing"))
    }

    /** 缺少必需锚点时列出缺失项。 */
    @Test
    fun reportsMissingTargets() {
        val spec = FeatureRegistry.find("anti_revoke")!!
        assertEquals(listOf("revoke_entry"), FeatureManager.missingTargets(spec, emptyMap()))
        val present = mapOf("revoke_entry" to fixture("revoke", *SIX))
        assertTrue(FeatureManager.missingTargets(spec, present).isEmpty())
    }

    /** 功能清单登记了已迁移的功能。 */
    @Test
    fun registersBuiltinFeatures() {
        val spec = FeatureRegistry.find("anti_revoke")
        assertTrue(spec != null)
        assertEquals("防撤回", spec?.label)
        assertEquals(43, FeatureRegistry.of("wechat").size)
        assertTrue(FeatureRegistry.find("block_typing_report") != null)
        assertTrue(FeatureRegistry.find("fake_voice_duration") != null)
        assertTrue(FeatureRegistry.find("remove_moments_ads") != null)
        assertTrue(FeatureRegistry.find("fake_scan_camera") != null)
        assertTrue(FeatureRegistry.find("red_packet_details") != null)
        assertTrue(FeatureRegistry.find("auto_original_image") != null)
    }
}
