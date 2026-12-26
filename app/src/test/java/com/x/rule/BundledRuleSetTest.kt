package com.x.rule

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 内置规则集必须能被运行时解析器接受。 */
class BundledRuleSetTest {

    private fun load(hostId: String): RuleSet {
        val file = File("src/main/assets/anchors/$hostId.json")
        assertTrue("缺少 $hostId 规则文件", file.exists())
        return RuleSetParser.parse(file.readText(), "asset")
    }

    @Test
    fun wechatRuleSetParses() {
        val rules = load("wechat").rules
        assertTrue(rules.size > 60)
        assertTrue(rules.all { it.usable() })
    }

    @Test
    fun anyOfParses() {
        val rule = RuleSetParser.parse(
                """{"hostId":"wechat","rulesVersion":1,"rules":[{"id":"t","name":"测试","classStrings":["a"],"anyOf":[{"methodName":"Y"},{"methodName":"Z"}]}]}""",
                "inline"
        ).rules.single()
        assertEquals(2, rule.anyOf.size)
    }

    @Test
    fun qqRuleSetParses() {
        val rules = load("qq").rules
        assertEquals(6, rules.size)
        assertTrue(rules.all { it.usable() })
    }

    @Test fun momentsSourceTargetsMatchBundledRules() {
        val rules = load("wechat").selectForVersion(3240L)
        assertTrue(rules.conflictIds.isEmpty())
        assertEquals(setOf("source_commit", "source_sdk_id", "source_sdk_name"),
                rules.ruleSet.rules.map { it.id }.filter { it.startsWith("source_") }.toSet())
    }

    @Test fun scheduledSendAnchorsMatchBothHostVersions() {
        val bundled = load("wechat")
        val ids = setOf("scheduled_send_image", "scheduled_send_video", "scheduled_send_file")
        for (version in listOf(3220L, 3240L)) {
            val rules = bundled.filterByVersion(version).rules.map { it.id }.toSet()
            assertTrue(rules.containsAll(ids))
        }
    }

    @Test fun chatTimeFormatUsesNativeTimeUtilForBothHostVersions() {
        val bundled = load("wechat")
        for (version in listOf(3220L, 3240L)) {
            val rule = bundled.filterByVersion(version).rules.single { it.id == "chat_time_format" }
            assertEquals(listOf("MicroMsg.TimeUtil"), rule.classStrings)
            assertEquals(listOf("android.content.Context", "long", "boolean", "boolean"), rule.paramTypes)
            assertEquals("java.lang.CharSequence", rule.returnType)
        }
    }

    @Test fun batchForwardCompletionIsNativeAndSingleTargetForBothVersions() {
        val bundled = load("wechat")
        for (version in listOf(3220L, 3240L)) {
            val rule = bundled.filterByVersion(version).rules.single { it.id == "sns_forward_done" }
            assertEquals("com.tencent.mm.ui.transmit.MsgRetransmitUI", rule.methodShape?.declaredClass?.value)
            assertEquals(listOf("sendResult", "SendMsgUsernames"), rule.strings)
            assertTrue(rule.exactStrings)
            assertEquals(listOf("java.lang.String"), rule.paramTypes)
            assertEquals("void", rule.returnType)
        }
    }

    @Test fun commentRetentionAnchorsCoverBindingFormattingAndDeletionForBothVersions() {
        val bundled = load("wechat")
        for (version in listOf(3220L, 3240L)) {
            val selection = bundled.selectForVersion(version)
            assertTrue(selection.conflictIds.isEmpty())
            val rules = selection.ruleSet.rules.associateBy { it.id }
            val read = rules.getValue("sns_comment_read")
            assertEquals(listOf("com.tencent.mm.plugin.sns.storage.SnsInfo"), read.paramTypes)
            assertEquals("com.tencent.mm.protocal.protobuf.SnsObject", read.returnType)
            assertEquals(listOf("getMergeSnsObject", "com.tencent.mm.plugin.sns.model.SnsInfoStorageLogic"),
                    read.strings)
            assertTrue(read.exactStrings)
            val bind = rules.getValue("sns_comment_bind")
            assertEquals(10, bind.paramCount)
            assertEquals(listOf("snsInfoToSnsStruct", "com.tencent.mm.plugin.sns.data.SnsUtil",
                    "mSnsInfo is null, why?"), bind.strings)
            assertTrue(bind.exactStrings)
            val format = rules.getValue("sns_comment_format")
            assertEquals(listOf("com.tencent.mm.plugin.sns.ui.widget.SnsCommentUtil"), format.classStrings)
            assertEquals(9, format.paramCount)
            assertEquals("java.lang.CharSequence", format.returnType)
            assertEquals(listOf("android.content.Context", null, null, "int", "java.lang.String",
                    "int", "boolean", "boolean", "com.tencent.mm.plugin.sns.storage.SnsInfo"),
                    format.methodShape?.params?.positional?.map { it.type?.value })
            val delete = rules.getValue("sns_comment_delete")
            assertEquals(listOf("long", "long", "int"), delete.paramTypes)
            assertEquals("boolean", delete.returnType)
            assertTrue(delete.exactStrings)
            assertTrue(listOf(read, bind, format, delete).none { it.all })
        }
    }

    @Test fun messageDigestRetainsCompleteOrderedBusinessContractForBothVersions() {
        val bundled = load("wechat")
        assertEquals(125, bundled.rulesVersion)
        for (version in listOf(3200L, 3220L)) {
            val digest = bundled.filterByVersion(version).rules.single { it.id == "message_digest" }
            assertEquals(5, digest.paramCount)
            assertEquals("java.lang.String", digest.returnType)
            val params = requireNotNull(digest.methodShape?.params)
            assertEquals(5..5, params.count)
            assertEquals(5, params.positional.size)
            assertEquals(listOf("[setRevokeContent] msgId=%d, revokeContent=%s"),
                    params.positional[0].typeShape?.usingStrings?.map { it.value })
            assertEquals(listOf("com.tencent.mm.pointers.PString", "com.tencent.mm.pointers.PString",
                    "com.tencent.mm.pointers.PInt", "boolean"),
                    params.positional.drop(1).map { it.type?.value })
            assertEquals("message_identity", digest.derive?.from)
            assertEquals("invokeReturnType", digest.derive?.use)
        }
    }
}
