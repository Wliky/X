package com.x.ui

import org.junit.Assert.*
import org.junit.Test

class ContactSelectionTest {
    private val alice = XChoiceOverlay.Choice("alice", "Alice", "北京", "好友")
    private val team = XChoiceOverlay.Choice("team@chatroom", "研发群", "北京", "群聊")
    private val bob = XChoiceOverlay.Choice("bob", "Bob", "上海", "好友")
    private val family = XChoiceOverlay.Choice("family@chatroom", "家人群", "上海", "群聊")
    private val choices = listOf(alice, team, bob, family)

    @Test fun `联系人多选将保存的选择置顶且两组各自保持原序`() {
        val selected = linkedSetOf(family.id, bob.id)
        assertEquals(listOf(bob, family, alice, team), selectionChoices(choices, selected, true))
        assertEquals(choices, selectionChoices(choices, emptySet(), true))
        assertEquals(choices, selectionChoices(choices, choices.map { it.id }.toSet(), true))
        assertEquals(listOf(bob, family, alice, team), selectionChoices(choices + bob, selected, true))
    }

    @Test fun `分类和搜索仅在当前结果中显示已选优先`() {
        val options = selectionChoices(choices, setOf(bob.id, family.id), true)
        assertEquals(listOf(bob, alice), filterChoices(options, "", "好友"))
        assertEquals(listOf(family, team), filterChoices(options, "", "群聊"))
        assertEquals(listOf(bob, family), filterChoices(options, "上海", "全部"))
        assertEquals(listOf(alice, team), filterChoices(options, "北京", "全部"))
        assertEquals(listOf(family), filterChoices(options, "上海 群", "群聊"))
        assertEquals(listOf(alice), filterChoices(options, "ALICE 北京", "好友"))
        assertTrue(filterChoices(options, "Bob", "群聊").isEmpty())
    }

    @Test fun `过滤不修改完整选择集合且清除搜索可恢复隐藏选项`() {
        val selectedAtOpen = linkedSetOf(bob.id, family.id)
        val options = selectionChoices(choices, selectedAtOpen, true)
        val initialDraft = selectedAtOpen.intersect(options.map { it.id }.toSet())
        assertEquals(listOf(bob), filterChoices(options, "Bob", "好友"))
        assertEquals(setOf(bob.id, family.id), initialDraft)
        assertTrue(filterChoices(options, "不存在的搜索", "群聊").isEmpty())
        assertEquals(setOf(bob.id, family.id), initialDraft)
        assertEquals(listOf(family, team), filterChoices(options, "", "群聊"))
        assertEquals(listOf(bob, family, alice, team), filterChoices(options, "", "全部"))
    }

    @Test fun `本次打开沿用保存时顺序而重开使用新选择排序`() {
        val selectedAtOpen = setOf(bob.id, family.id)
        val options = selectionChoices(choices, selectedAtOpen, true)
        val changed = selectedAtOpen - bob.id + alice.id
        assertEquals(listOf(bob, family, alice, team), options)
        assertEquals(listOf(bob, alice), filterChoices(options, "", "好友"))
        assertEquals(listOf(alice, family, team, bob), selectionChoices(choices, changed, true))
    }

    @Test fun `失效联系人补为已选置顶选项并支持分类搜索和取消`() {
        val staleFriend = "removed"
        val staleGroup = "removed@chatroom"
        val selected = linkedSetOf(staleFriend, bob.id, staleGroup)
        val options = selectionChoices(choices, selected, true)
        assertEquals(listOf(bob.id, staleFriend, staleGroup, alice.id, team.id, family.id), options.map { it.id })
        val friend = options.single { it.id == staleFriend }
        val group = options.single { it.id == staleGroup }
        assertEquals("好友", friend.group)
        assertEquals("群聊", group.group)
        assertTrue(friend.summary.contains("可取消选择"))
        assertEquals(listOf(friend), filterChoices(options, "removed", "好友"))
        assertEquals(listOf(group), filterChoices(options, "removed", "群聊"))
        val existingFallback = XChoiceOverlay.Choice(staleFriend, "旧联系人", "可取消", "好友")
        assertEquals(existingFallback, selectionChoices(choices + existingFallback, selected, true).single { it.id == staleFriend })
        val reopened = selectionChoices(choices, selected - staleFriend - staleGroup, true)
        assertEquals(listOf(bob, alice, team, family), reopened)
    }

    @Test fun `分类只展示实际存在的分组而仅好友候选隐藏整个分类栏`() {
        assertEquals(listOf("全部", "好友", "群聊"), selectionCategories(choices))
        assertTrue(selectionCategories(listOf(alice)).isEmpty())
        assertTrue(selectionCategories(listOf(alice, bob)).isEmpty())
        assertEquals(listOf("全部", "群聊"), selectionCategories(listOf(team, family)))
        val models = listOf(XChoiceOverlay.Choice("model-a", "A", group = "模型"), XChoiceOverlay.Choice("model-b", "B", group = "模型"))
        assertEquals(listOf("全部", "模型"), selectionCategories(models))
        assertTrue(selectionCategories(choices, friendsOnly = true).isEmpty())
        assertTrue(selectionCategories(listOf(alice), friendsOnly = true).isEmpty())
        assertTrue(selectionCategories(emptyList()).isEmpty())
        assertTrue(selectionCategories(listOf(XChoiceOverlay.Choice("model", "模型"))).isEmpty())
    }

    @Test fun `全选按当前可见结果加入并受上限截断`() {
        val (all, truncated) = toggleSelectionAll(choices, emptySet(), 50)
        assertEquals(listOf(alice.id, team.id, bob.id, family.id), all.toList())
        assertFalse(truncated)
        val (limited, capped) = toggleSelectionAll(choices, setOf(bob.id), 2)
        assertEquals(setOf(bob.id, alice.id), limited)
        assertTrue(capped)
        val (unchanged, stillCapped) = toggleSelectionAll(choices, setOf(bob.id, alice.id), 2)
        assertEquals(setOf(bob.id, alice.id), unchanged)
        assertTrue(stillCapped)
        val favorites = filterChoices(choices, "", "好友")
        val (filtered, filterCapped) = toggleSelectionAll(favorites, emptySet(), 50)
        assertEquals(setOf(alice.id, bob.id), filtered)
        assertFalse(filterCapped)
    }

    @Test fun `仅好友模式剔除群聊和历史身份且当前好友仍已选置顶`() {
        val selected = linkedSetOf(family.id, "self", "removed", bob.id)
        val options = selectionChoices(choices, selected, true, friendsOnly = true)
        assertEquals(listOf(bob, alice), options)
        assertEquals(setOf(bob.id), selected.intersect(options.map { it.id }.toSet()))
        assertTrue(filterChoices(options, "", "群聊").isEmpty())
        assertEquals(listOf(bob), filterChoices(options, "Bob", "全部"))
        assertEquals(listOf(bob, alice), filterChoices(options, "", "全部"))
        assertTrue(selectionChoices(emptyList(), selected, true, friendsOnly = true).isEmpty())
        assertEquals(listOf(alice, bob), selectionChoices(choices, selected, false, friendsOnly = true))
    }

    @Test fun `仅好友模式不会把群聊或空身份误标成好友后重新加入`() {
        val mislabeled = team.copy(group = "好友")
        val blank = XChoiceOverlay.Choice("", "空", group = "好友")
        val other = XChoiceOverlay.Choice("model", "模型")
        assertEquals(listOf(alice), selectionChoices(listOf(mislabeled, blank, other, alice, alice),
                setOf(team.id, "", "model", "removed"), true, friendsOnly = true))
    }

    @Test fun `非联系人多选打开时把已选项排在前面`() {
        val switches = listOf(XChoiceOverlay.Choice("a", "A"), XChoiceOverlay.Choice("b", "B"), XChoiceOverlay.Choice("c", "C"))
        assertEquals(listOf("b", "a", "c"), selectedFirstChoices(switches, setOf("b")).map { it.id })
        assertEquals(listOf("b", "c", "a"), selectedFirstChoices(switches, setOf("b", "c")).map { it.id })
        assertEquals(listOf("a", "b", "c"), selectedFirstChoices(switches, emptySet()).map { it.id })
        assertEquals(listOf("a", "b", "c"), selectedFirstChoices(switches + switches[0], setOf("a")).map { it.id })
        assertEquals(listOf("a", "b", "c"), selectionChoices(switches, setOf("b"), true).map { it.id })
    }

    @Test fun `单选与非联系人多选保持原序且不合成无关缺失选项`() {
        val selected = setOf(bob.id, family.id, "removed")
        assertEquals(choices, selectionChoices(choices, selected, false))
        val models = listOf(XChoiceOverlay.Choice("model-a", "A"), XChoiceOverlay.Choice("model-b", "B"))
        assertEquals(models, selectionChoices(models, setOf("model-b", "removed"), true))
        val profiles = models.map { it.copy(group = "接口") }
        assertEquals(profiles, selectionChoices(profiles, setOf("model-b"), true))
        assertTrue(selectionChoices(emptyList(), setOf("removed"), true).isEmpty())
    }
}
