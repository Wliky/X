package com.x.feature.wechat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** 好友删除检测纯逻辑单测。 */
class FriendCheckLogicTest {

    @Test
    fun `明确非好友文案判为已删除`() {
        assertEquals(
                FriendCheckLogic.Verdict.DELETED,
                FriendCheckLogic.classify(2, "对方不是收款方好友，请确认", null).first
        )
        assertEquals(
                FriendCheckLogic.Verdict.DELETED,
                FriendCheckLogic.classify(-1, "收款方不是你好友，无法发起转账", null).first
        )
        assertEquals(
                FriendCheckLogic.Verdict.DELETED,
                FriendCheckLogic.classify(-1, "对方不是你的好友，请先添加好友再转账", null).first
        )
    }

    @Test
    fun `关系异常但不确认删除的文案判为疑删除`() {
        assertEquals(
                FriendCheckLogic.Verdict.SUSPECT,
                FriendCheckLogic.classify(-1, "请确认你和对方的好友关系是否正常", null).first
        )
        assertEquals(
                FriendCheckLogic.Verdict.SUSPECT,
                FriendCheckLogic.classify(2, "请确认你和他(她)的好友关系是否正常", null).first
        )
        assertEquals(
                FriendCheckLogic.Verdict.SUSPECT,
                FriendCheckLogic.classify(2, "对方已将你加入黑名单，无法完成转账", null).first
        )
    }

    @Test
    fun `正常回包带 req_key 判为正常`() {
        assertEquals(
                FriendCheckLogic.Verdict.NORMAL,
                FriendCheckLogic.classify(0, "", "req-key").first
        )
        assertEquals(
                FriendCheckLogic.Verdict.NORMAL,
                FriendCheckLogic.classify(2, "", "req-key").first
        )
    }

    @Test
    fun `其他回包判为检测失败`() {
        assertEquals(
                FriendCheckLogic.Verdict.FAILED,
                FriendCheckLogic.classify(0, "", "").first
        )
        assertEquals(
                FriendCheckLogic.Verdict.FAILED,
                FriendCheckLogic.classify(-1, "系统繁忙", null).first
        )
    }

    @Test
    fun `好友过滤排除自身群聊公众号与系统号`() {
        assertTrue(FriendCheckLogic.usableFriendId("wxid_abc", "wxid_me"))
        assertFalse(FriendCheckLogic.usableFriendId("wxid_me", "wxid_me"))
        assertFalse(FriendCheckLogic.usableFriendId("123@chatroom", "wxid_me"))
        assertFalse(FriendCheckLogic.usableFriendId("gh_123", "wxid_me"))
        assertFalse(FriendCheckLogic.usableFriendId("filehelper", "wxid_me"))
        assertFalse(FriendCheckLogic.usableFriendId(" ", "wxid_me"))
    }

    @Test
    fun `标签 ID 串解析去掉尾随空字符`() {
        assertEquals(listOf("1", "2"), FriendCheckLogic.splitLabelIds("1,2\u0000"))
        assertEquals(listOf("3", "4"), FriendCheckLogic.splitLabelIds(" 3 , 4 , 3 "))
        assertTrue(FriendCheckLogic.splitLabelIds("").isEmpty())
        assertTrue(FriendCheckLogic.splitLabelIds(null).isEmpty())
    }

    @Test
    fun `发送间隔随机落在区间内`() {
        val random = Random(42)
        repeat(100) {
            val delay = FriendCheckLogic.nextInterval(random)
            assertTrue(delay in FriendCheckLogic.MIN_INTERVAL_MS..FriendCheckLogic.MAX_INTERVAL_MS)
        }
    }

    @Test
    fun `标签名清洗去空白并限制长度`() {
        assertEquals("单向好友", FriendCheckLogic.cleanLabelName("  单向好友  "))
        assertEquals(30, FriendCheckLogic.cleanLabelName("a".repeat(60)).length)
    }

    @Test
    fun `统计与批量目标排除已移除好友并分开检测失败`() {
        val results = listOf(
                FriendCheckLogic.Result("a", "甲", FriendCheckLogic.Verdict.DELETED, ""),
                FriendCheckLogic.Result("b", "乙", FriendCheckLogic.Verdict.DELETED, "", deleted = true),
                FriendCheckLogic.Result("c", "丙", FriendCheckLogic.Verdict.SUSPECT, ""),
                FriendCheckLogic.Result("d", "丁", FriendCheckLogic.Verdict.FAILED, ""),
                FriendCheckLogic.Result("e", "戊", FriendCheckLogic.Verdict.NORMAL, "")
        )
        assertEquals(listOf("a"), FriendCheckLogic.deletedTargets(results).map { it.wxid })
        assertEquals(listOf("a", "c"), FriendCheckLogic.labelTargets(results).map { it.wxid })
        assertEquals(listOf("d"), FriendCheckLogic.failedTargets(results).map { it.wxid })
        assertEquals(FriendCheckLogic.Summary(deleted = 1, suspect = 1, failed = 1),
                FriendCheckLogic.summary(results))
    }
}
