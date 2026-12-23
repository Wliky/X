package com.x.ui

import org.junit.Assert.*
import org.junit.Test

class SnsFriendChoicesTest {
    @Test fun `朋友圈多选复用联系人搜索并在重新打开时保留已选顺序`() {
        val choices = snsFriendChoices(arrayOf(arrayOf("a", "小甲"), arrayOf("b", "小乙"), arrayOf("c", "小丙")))
        val selected = setOf("a", "c")
        val reopened = selectionChoices(choices, selected, true, friendsOnly = true)
        assertEquals(listOf("a", "c", "b"), reopened.map { it.id })
        assertEquals(listOf("c"), filterChoices(reopened, "小丙", "好友").map { it.id })
        assertEquals(setOf("a", "c"), selected.intersect(reopened.map { it.id }.toSet()))
        assertEquals(listOf("b", "a", "c"), selectionChoices(choices, setOf("b"), true, friendsOnly = true).map { it.id })
    }

    @Test fun `好友池暂不可用时不补历史身份且验证后的选择可保存为空`() {
        val saved = setOf("a", "b", "old@chatroom", "self", "filehelper", "hidden_friend", "nonfriend")
        val choices = snsFriendChoices(emptyArray())
        assertTrue(selectionChoices(choices, saved, true, friendsOnly = true).isEmpty())
        assertTrue(snsFriendSelection(choices, saved).isEmpty())
    }

    @Test fun `仅保留当前真实好友的初始选择并可回写持久化`() {
        val saved = linkedSetOf("b", "old@chatroom", "self", "filehelper", "hidden_friend", "nonfriend", "a", "x_fake_old", "")
        val choices = snsFriendChoices(arrayOf(arrayOf("a", "甲"), arrayOf("b", "乙"), arrayOf("c", "丙")))
        val validated = snsFriendSelection(choices, saved)
        assertEquals(listOf("b", "a"), validated.toList())
        assertEquals(listOf("a", "b", "c"), selectionChoices(choices, saved, true, friendsOnly = true).map { it.id })
        val preferences = com.x.diagnostics.MemoryPreferences()
        val selection = com.x.feature.wechat.SnsFakeSelection { preferences }
        assertTrue(selection.write("self", "moment", true, validated))
        assertEquals(setOf("a", "b"), selection.read("self", "moment", true))
    }

    @Test fun `初始好友选择遵守单次生成上限`() {
        val friends = (1..120).map { arrayOf("friend-$it", "好友$it") }.toTypedArray()
        val saved = friends.mapTo(linkedSetOf()) { it[0] }
        assertEquals(saved.take(100), snsFriendSelection(snsFriendChoices(friends), saved).toList())
    }

    @Test fun `已有乙再选择甲时表单明确按生成端原始好友顺序映射评论`() {
        val friends = arrayOf(arrayOf("a", "甲"), arrayOf("b", "乙"), arrayOf("c", "丙"))
        val choices = snsFriendChoices(friends)
        val pickerChoices = selectionChoices(choices, setOf("b"), true, friendsOnly = true)
        assertEquals(listOf("b", "a", "c"), pickerChoices.map { it.id })
        val selected = linkedSetOf("b", "a")
        val displayedOrder = snsCommentOrder(choices, selected)
        val comments = com.x.feature.wechat.SnsFakeComments.generate(friends, emptyList(), "", "给甲\n给乙", selected)
        assertEquals(listOf("a", "b"), displayedOrder.map { it.id })
        assertEquals(displayedOrder.map { it.id }, comments.map { it.authorWxId })
        assertEquals(listOf("给甲", "给乙"), comments.map { it.content })
    }

    @Test fun `好友候选丢弃空行群聊和重复身份且缺失昵称显示身份`() {
        val choices = snsFriendChoices(arrayOf(emptyArray(), arrayOf(" ", "空"), arrayOf("a", "小甲"),
                arrayOf("a", "重复"), arrayOf(" room@chatroom ", "群"), arrayOf("x_fake_friend", "假人"), arrayOf(" b ", " ")))
        assertEquals(listOf("a", "b"), choices.map { it.id })
        assertEquals(listOf("小甲", "b"), choices.map { it.title })
        assertTrue(choices.all { it.group == "好友" })
        assertEquals(listOf("b"), filterChoices(choices, "b", "好友").map { it.id })
    }
}
