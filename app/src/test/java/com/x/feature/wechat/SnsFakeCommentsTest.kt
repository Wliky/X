package com.x.feature.wechat

import org.junit.Assert.*
import org.junit.Test

class SnsFakeCommentsTest {
    private val friends = arrayOf(arrayOf("alice", "同名"), arrayOf("bob", "同名"))

    @Test fun `好友不足时评论补足到100且每个虚构身份都有昵称`() {
        val comments = SnsFakeComments.generate(friends, emptyList(), "", (1..100).joinToString("\n") { "评论$it" })
        assertEquals(100, comments.size)
        assertEquals(100, comments.map { it.authorWxId }.toSet().size)
        assertEquals(100, comments.map { it.id }.toSet().size)
        assertEquals(2, comments.count { !SnsFakePersonas.isFake(it.authorWxId) })
        assertTrue(comments.all { it.authorName.isNotBlank() && it.authorName != "微信用户" })
        assertTrue(comments.filter { SnsFakePersonas.isFake(it.authorWxId) }.all { it.authorName.length in 2..3 })
    }

    @Test fun `空好友池和越界输入仍有界生成且手填昵称逐行保留`() {
        val comments = SnsFakeComments.generate(emptyArray(), emptyList(), "自定义甲\n\n自定义乙",
                "第一条\n第二条\n第三条", now = 1000)
        assertEquals(listOf("第一条", "第二条", "第三条"), comments.map { it.content })
        assertEquals("自定义甲", comments[0].authorName)
        assertEquals("自定义乙", comments[2].authorName)
        assertTrue(comments.all { SnsFakePersonas.isFake(it.authorWxId) })
        assertEquals(listOf(1000L, 1001L, 1002L), comments.map { it.createTimeMillis })
        assertEquals(100, SnsFakeComments.generate(emptyArray(), emptyList(), "", "内容\n".repeat(200)).size)
        assertTrue(SnsFakeComments.generate(friends, emptyList(), "", " \n\n").isEmpty())
    }

    @Test fun `搜索多选身份生成时不混入未选好友并复用单条评论`() {
        val comments = SnsFakeComments.generate(friends + arrayOf(arrayOf("carl", "丙")), emptyList(),
                "不使用此昵称", "共同内容", setOf("alice", "bob"))
        assertEquals(listOf("alice", "bob"), comments.map { it.authorWxId })
        assertEquals(listOf("同名", "同名"), comments.map { it.authorName })
        assertTrue(comments.all { it.content == "共同内容" })
        assertTrue(SnsFakeComments.generate(friends, comments, "", "共同内容", setOf("alice", "bob")).isEmpty())
        val changed = SnsFakeComments.generate(friends, comments, "", "新内容甲\n新内容乙", setOf("alice", "bob"))
        assertEquals(listOf("新内容甲", "新内容乙"), changed.map { it.content })
        assertEquals(2, changed.size)
    }

    @Test fun `已用真人按身份去重而非昵称且无效选集不退回随机`() {
        val existing = listOf(SnsFakeStore.Comment("old", "alice", "旧昵称", "旧内容", 1))
        val random = SnsFakeComments.generate(friends, existing, "", "一\n二")
        assertEquals("bob", random[0].authorWxId)
        assertTrue(SnsFakePersonas.isFake(random[1].authorWxId))
        assertTrue(SnsFakeComments.generate(friends, existing, "", "一", setOf("不存在")).isEmpty())
        assertTrue(SnsFakeComments.generate(arrayOf(friends[0]), existing, "", "共同内容", setOf("alice", "bob")).isEmpty())
        assertTrue(SnsFakeComments.generate(friends, existing, "", "一\n二\n三", setOf("alice", "bob")).isEmpty())
    }

    @Test fun `重复好友及脏行不会重复消耗真实身份`() {
        val malformed = friends + arrayOf(arrayOf("alice", "重复"), emptyArray(), arrayOf(""), arrayOf("room@chatroom", "群"))
        val comments = SnsFakeComments.generate(malformed, emptyList(), "", "一\n二\n三")
        assertEquals(3, comments.size)
        assertEquals(setOf("alice", "bob"), comments.filter { !SnsFakePersonas.isFake(it.authorWxId) }.map { it.authorWxId }.toSet())
    }
}
