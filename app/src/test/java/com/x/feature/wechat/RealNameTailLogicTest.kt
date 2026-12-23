package com.x.feature.wechat

import com.x.config.ConfigSource
import com.x.config.XConfig
import com.x.config.XSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RealNameTailLogicTest {

    @Test
    fun normalizeKeepsMaskAndDropsSpaces() {
        assertEquals("*三", RealNameTailLogic.normalize(" *三 "))
        assertEquals("*张三", RealNameTailLogic.normalize("*张三"))
        assertEquals("买买提·某某", RealNameTailLogic.normalize("买买提·某某"))
        assertEquals("", RealNameTailLogic.normalize(null))
        assertEquals("", RealNameTailLogic.normalize("   "))
    }

    @Test
    fun tailKeepsLastChineseChar() {
        assertEquals("三", RealNameTailLogic.tail("张三"))
        assertEquals("明", RealNameTailLogic.tail("**明"))
        assertEquals("三", RealNameTailLogic.tail("A三"))
        assertEquals("", RealNameTailLogic.tail(""))
    }

    @Test
    fun tailRejectsStatusWords() {
        assertEquals("", RealNameTailLogic.tail("error"))
        assertEquals("", RealNameTailLogic.tail("r"))
        assertEquals("", RealNameTailLogic.tail("Mike"))
    }

    @Test
    fun acceptableKeepsHostMask() {
        assertEquals("*张三", RealNameTailLogic.acceptable("*张三"))
        assertEquals("**涛", RealNameTailLogic.acceptable("**涛"))
        assertEquals("", RealNameTailLogic.acceptable("error"))
        assertEquals("", RealNameTailLogic.acceptable("r"))
        assertEquals("", RealNameTailLogic.acceptable(null))
        assertEquals("", RealNameTailLogic.acceptable("123@chatroom"))
    }

    @Test
    fun displayKeepsMaskedValueAsIs() {
        assertEquals("*涛", RealNameTailLogic.display("*涛"))
        assertEquals("**涛", RealNameTailLogic.display("**涛"))
        assertEquals("*娜", RealNameTailLogic.display("*娜"))
    }

    @Test
    fun displayMasksBareTailAndFullName() {
        assertEquals("*涛", RealNameTailLogic.display("涛"))
        assertEquals("*涛", RealNameTailLogic.display("王涛"))
        assertEquals("**涛", RealNameTailLogic.display("王大涛"))
        assertEquals("***娜", RealNameTailLogic.display("欧阳娜娜"))
        assertEquals("", RealNameTailLogic.display(""))
        assertEquals("", RealNameTailLogic.display("error"))
        assertEquals("", RealNameTailLogic.display(null))
    }

    @Test
    fun nicknameSuffixUsesPlainMaskedName() {
        assertEquals(" (*涛)", RealNameTailLogic.nicknameSuffix("昵称", "*涛", true))
        assertEquals(" (**涛)", RealNameTailLogic.nicknameSuffix("昵称", "王大涛", true))
        assertEquals(" (*涛)", RealNameTailLogic.nicknameSuffix(StringBuilder("昵称"), "涛", true))
    }

    @Test
    fun nicknameDisplayReplacesAnyStarCountWithOnePrefix() {
        val style = RealNameTailLogic.NicknameStyle("小")
        assertEquals("小帮", RealNameTailLogic.nicknameDisplay("***帮", style))
        assertEquals("小帮", RealNameTailLogic.nicknameDisplay("**帮", style))
        assertEquals("小帮", RealNameTailLogic.nicknameDisplay("*帮", style))
        assertEquals("小帮", RealNameTailLogic.nicknameDisplay("王大帮", style))
        assertEquals("小帮", RealNameTailLogic.nicknameDisplay("帮", style))
        assertEquals(" (小帮)", RealNameTailLogic.nicknameSuffix("昵称", "***帮", true, style))
        assertEquals("", RealNameTailLogic.nicknameSuffix("昵称 (小帮)", "**帮", true, style))
        assertEquals("", RealNameTailLogic.nicknameSuffix("昵称(小帮)", "**帮", true, style))
        assertEquals("**帮", RealNameTailLogic.nicknameDisplay("**帮", RealNameTailLogic.NicknameStyle()))
        assertEquals("**帮", RealNameTailLogic.nicknameDisplay("**帮", RealNameTailLogic.NicknameStyle("  ")))
        assertEquals("小帮", RealNameTailLogic.nicknameDisplay("**帮", RealNameTailLogic.NicknameStyle(" 小 ")))
    }

    @Test
    fun nicknameSuffixNeedsNicknameAndValidCache() {
        assertEquals("", RealNameTailLogic.nicknameSuffix("", "*涛", true))
        assertEquals("", RealNameTailLogic.nicknameSuffix("  ", "*涛", true))
        for (cached in listOf(null, "", "  ", "error", "wxid_abc")) {
            assertEquals("", RealNameTailLogic.nicknameSuffix("昵称", cached, true))
        }
    }

    @Test
    fun nicknameSuffixOnlyDeduplicatesIdenticalCompleteSuffix() {
        assertEquals("", RealNameTailLogic.nicknameSuffix("昵称 (*涛)", "*涛", true))
        assertEquals("", RealNameTailLogic.nicknameSuffix("昵称(*涛)", "*涛", true))
        for (nickname in listOf("小涛", "昵称涛", "昵称*涛", "昵称 (*涛呀", "昵称（*涛）")) {
            assertEquals(" (*涛)", RealNameTailLogic.nicknameSuffix(nickname, "*涛", true))
        }
    }

    @Test
    fun nicknameSuffixIsIdempotentAcrossRepeatedBinds() {
        var nickname = "昵称"
        repeat(5) {
            nickname += RealNameTailLogic.nicknameSuffix(nickname, "*涛", true)
        }
        assertEquals("昵称 (*涛)", nickname)
    }

    @Test
    fun nicknameSwitchOffSuppressesSuffixWithoutChangingCachedDisplay() {
        assertEquals("", RealNameTailLogic.nicknameSuffix("昵称", "*涛", false))
        assertEquals("*涛", RealNameTailLogic.display("*涛"))
        assertEquals(" (*涛)", RealNameTailLogic.nicknameSuffix("昵称", "*涛", true))
    }

    @Test
    fun nicknamePolicyRequiresAllThreeSwitches() {
        for (module in listOf(false, true)) {
            for (feature in listOf(false, true)) {
                for (nickname in listOf(false, true)) {
                    assertEquals(module && feature && nickname, nicknameEnabled(module, feature, nickname))
                }
            }
        }
    }

    @Test
    fun nicknameSubSwitchDefaultsToEnabled() {
        assertTrue(XSettings.DEFAULT_REAL_NAME_GROUP_NICKNAME)
        assertTrue(nicknameEnabled(module = true, feature = true))
        assertFalse(nicknameEnabled(module = false, feature = true))
        assertFalse(nicknameEnabled(module = true, feature = false))
    }

    @Test
    fun nicknameOwnershipRequiresOriginalTextInstance() {
        val displayed = StringBuilder("昵称*涛")
        assertTrue(RealNameTailLogic.ownsNicknameText(displayed, displayed, "昵称*涛"))
        assertFalse(RealNameTailLogic.ownsNicknameText(StringBuilder("昵称*涛"), displayed, "昵称*涛"))
    }

    @Test
    fun nicknameOwnershipRejectsHostTextChangedInPlace() {
        val displayed = StringBuilder("昵称*涛")
        displayed.replace(0, displayed.length, "其他昵称")
        assertFalse(RealNameTailLogic.ownsNicknameText(displayed, displayed, "昵称*涛"))
    }

    private fun nicknameEnabled(module: Boolean, feature: Boolean, nickname: Boolean? = null): Boolean {
        val values = mutableMapOf(XConfig.KEY_ENABLED to module, XConfig.KEY_REAL_NAME_TAIL to feature)
        if (nickname != null) values[XSettings.KEY_REAL_NAME_GROUP_NICKNAME] = nickname
        val config = object : ConfigSource {
            override val origin = "test"
            override fun getBoolean(key: String, default: Boolean): Boolean = values[key] ?: default
            override fun getString(key: String, default: String): String = default
        }
        return RealNameTailLogic.groupNicknameEnabled(
                FeatureSwitch.on(config, XConfig.KEY_REAL_NAME_TAIL, XConfig.DEFAULT_REAL_NAME_TAIL),
                config.getBoolean(XSettings.KEY_REAL_NAME_GROUP_NICKNAME, XSettings.DEFAULT_REAL_NAME_GROUP_NICKNAME)
        )
    }

    @Test
    fun looksLikeNameRejectsIds() {
        assertTrue(RealNameTailLogic.looksLikeName("张三"))
        assertTrue(RealNameTailLogic.looksLikeName("*涛"))
        assertFalse(RealNameTailLogic.looksLikeName("wxid_abc"))
        assertFalse(RealNameTailLogic.looksLikeName("error"))
        assertFalse(RealNameTailLogic.looksLikeName(""))
        assertFalse(RealNameTailLogic.looksLikeName("这是一个非常非常非常长的名字超过十六个字符了"))
    }

    @Test
    fun summaryCoversEveryState() {
        assertEquals("点击查询", RealNameTailLogic.summary(RealNameTailLogic.State.Pending))
        assertEquals("查询中…", RealNameTailLogic.summary(RealNameTailLogic.State.Querying))
        assertEquals("未查到", RealNameTailLogic.summary(RealNameTailLogic.State.NotFound))
        assertEquals("查询失败，点此重试", RealNameTailLogic.summary(RealNameTailLogic.State.Failed))
        assertEquals("*涛", RealNameTailLogic.summary(RealNameTailLogic.State.Found("*涛")))
    }

    @Test
    fun noticeSharesTitlePrefix() {
        assertEquals("实名校验：*涛", RealNameTailLogic.notice("*涛"))
        assertEquals("实名校验：查询超时，稍后再试", RealNameTailLogic.notice("查询超时，稍后再试"))
    }

    @Test
    fun emptyValueFallsBackToPending() {
        assertEquals("点击查询", RealNameTailLogic.summary(""))
        assertEquals("*涛", RealNameTailLogic.summary("*涛"))
    }
}
