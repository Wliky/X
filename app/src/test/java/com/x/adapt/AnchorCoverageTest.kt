package com.x.adapt

import com.x.feature.wechat.WeChatFeatures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 功能层引用的目标 id 必须能在对应宿主的规则集里找到规则。 */
class AnchorCoverageTest {

    /** 每个功能引用到的目标都要有规则，否则该功能只能靠自身的反射兜底。 */
    @Test
    fun everyReferencedTargetHasRule() {
        val problems = ArrayList<String>()
        for (host in HOSTS) {
            val root = featureRoot(host)
            if (!root.isDirectory) continue
            val rules = ruleIds(host)
            if (rules.isEmpty()) continue
            val referenced = LinkedHashMap<String, String>()
            root.walkTopDown()
                    .filter { it.isFile && it.extension == "kt" }
                    .forEach { file ->
                        for (match in CALL.findAll(file.readText())) {
                            referenced.putIfAbsent(match.groupValues[1], file.name)
                        }
                    }
            for ((id, file) in referenced) {
                if (id in rules || id in REFLECTION_ONLY) continue
                problems.add("$host:$id($file)")
            }
        }
        assertTrue("功能引用了规则集里不存在的目标: $problems", problems.isEmpty())
    }

    /** 每条规则都要有功能在用，没人读的规则每轮仍会占一次解析。 */
    @Test
    fun everyRuleIsConsumed() {
        val sources = sourceText()
        assertTrue("缺少主源码目录", sources.isNotEmpty())
        val problems = ArrayList<String>()
        for (host in HOSTS) {
            for (id in ruleIds(host)) {
                if (!sources.contains("\"$id\"")) problems.add("$host:$id")
            }
        }
        assertTrue("规则没有被任何功能引用: $problems", problems.isEmpty())
    }

    /** 微信规则表是主数据源，不允许被截断或清空。 */
    @Test
    fun wechatRulesStayComplete() {
        val rules = ruleIds("wechat")
        assertTrue("微信规则集条目过少: ${rules.size}", rules.size >= MIN_WECHAT_RULES)
    }

    /** 资料页功能声明全部实际消费的目标。 */
    @Test
    fun profileFeaturesDeclareRequiredTargets() {
        val expected = linkedMapOf(
                WeChatFeatures.PROFILE_ID to setOf(
                        "profile_contact_init", "profile_contact_click",
                        "profile_chatroom_init", "profile_chatroom_click"
                ),
                WeChatFeatures.REAL_NAME_TAIL to setOf("profile_contact_init", "profile_contact_click"),
                WeChatFeatures.GROUP_MEMBER_INVITER to setOf(
                        "profile_contact_init", "profile_contact_click", "message_identity"
                ),
                WeChatFeatures.GROUP_MEMBER_HISTORY to setOf(
                        "profile_contact_init", "profile_contact_click", "group_member_record_page"
                )
        )
        val rules = ruleIds("wechat")
        expected.forEach { (spec, targets) ->
            assertEquals(spec.id, targets, spec.requiredTargets.toSet())
            assertTrue("${spec.id} 缺少规则", rules.containsAll(targets))
        }
    }

    /** 规则必须带可定位条件，否则注册表会丢掉它，功能只能靠反射兜底。 */
    @Test
    fun everyRuleCanBeRegistered() {
        val problems = ArrayList<String>()
        for (host in HOSTS) {
            for ((id, block) in ruleBlocks(host)) {
                if (MATCHABLE.any { it.containsMatchIn(block) }) continue
                problems.add("$host:$id")
            }
        }
        assertTrue("规则缺少可定位条件: $problems", problems.isEmpty())
    }

    /** 规则里不允许写死名兜底，也不允许按版本号登记生效范围。 */
    @Test
    fun rulesHaveNoStaticFallbackOrVersionRegistry() {
        for (host in HOSTS) {
            val file = listOf(
                    File("src/main/assets/anchors/$host.json"),
                    File("app/src/main/assets/anchors/$host.json")
            ).firstOrNull { it.isFile } ?: continue
            val text = file.readText()
            for (key in listOf("staticName", "verifiedVersions", "trialVersions")) {
                assertFalse("$host 规则里不允许出现 $key", Regex("\"$key\"\\s*:").containsMatchIn(text))
            }
        }
    }

    /** 主源码全文，用来核对规则 id 是否有引用。 */
    private fun sourceText(): String {
        val root = listOf(
                File("src/main/java/com/x"),
                File("app/src/main/java/com/x")
        ).firstOrNull { it.isDirectory } ?: return ""
        val text = StringBuilder()
        root.walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .forEach { text.append(it.readText()).append('\n') }
        return text.toString()
    }

    /** 功能源码目录。 */
    private fun featureRoot(host: String): File =
            listOf(
                    File("src/main/java/com/x/feature/$host"),
                    File("app/src/main/java/com/x/feature/$host")
            ).firstOrNull { it.isDirectory } ?: File("src/main/java/com/x/feature/$host")

    /** 逐条拆出规则块，用于检查字段。 */
    private fun ruleBlocks(host: String): List<Pair<String, String>> {
        val file = listOf(
                File("src/main/assets/anchors/$host.json"),
                File("app/src/main/assets/anchors/$host.json")
        ).firstOrNull { it.isFile } ?: return emptyList()
        return file.readText().split("\n    {").drop(1).mapNotNull { block ->
            val id = RULE_ID.find(block)?.groupValues?.get(1) ?: return@mapNotNull null
            id to block
        }
    }

    /** 规则集里声明的目标 id。 */
    private fun ruleIds(host: String): Set<String> {
        val file = listOf(
                File("src/main/assets/anchors/$host.json"),
                File("app/src/main/assets/anchors/$host.json")
        ).firstOrNull { it.isFile } ?: return emptySet()
        return RULE_ID.findAll(file.readText()).map { it.groupValues[1] }.toSet()
    }

    private companion object {

        val HOSTS = listOf("wechat", "qq")

        /** 功能里取目标的方式。 */
        val CALL = Regex("\\.(?:target|targetClass|targetList)\\(\\s*\"([^\"]+)\"")

        /** 规则条目里的 id 字段。 */
        val RULE_ID = Regex("\"id\"\\s*:\\s*\"([^\"]+)\"")

        /** 功能自带反射兜底、规则缺失不影响可用的目标。 */
        val REFLECTION_ONLY = setOf("message_storage", "message_update", "service_locator")

        /** 微信规则集规模下限；新增或删除目标时同步调整。 */
        const val MIN_WECHAT_RULES = 58

        /** 能让锚点独立定位的条件；完整形状与派生条件同样能独立成立。 */
        val MATCHABLE = listOf(
                Regex("\"strings\"\\s*:\\s*\\[\\s*\"[^\"]+\""),
                Regex("\"classStrings\"\\s*:\\s*\\[\\s*\"[^\"]+\""),
                Regex("\"invokes\"\\s*:\\s*\\[\\s*\"[^\"]+\""),
                Regex("\"methodName\"\\s*:\\s*\"[^\"]+\""),
                Regex("\"methodShape\"\\s*:\\s*\\{"),
                Regex("\"classShape\"\\s*:\\s*\\{"),
                Regex("\"derive\"\\s*:\\s*\\{")
        )
    }
}
