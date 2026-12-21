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

    @Test fun messageDigestRetainsCompleteOrderedBusinessContractForBothVersions() {
        val bundled = load("wechat")
        assertEquals(109, bundled.rulesVersion)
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
