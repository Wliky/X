package com.x.feature.wechat

import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

class SnsFakeGenerationTest {
    @Test fun `空好友池仍补足100个不同身份和昵称`() {
        val people = SnsFakeGeneration.likes(emptyArray(), emptySet(), 100, random = Random(1),
            newId = { "x_fake_same" }, newName = { "林晨" })
        assertEquals(100, people.size)
        assertEquals(100, people.map { it.wxId }.toSet().size)
        assertEquals(100, people.map { it.displayName }.toSet().size)
        assertTrue(people.all { SnsFakePersonas.isFake(it.wxId) })
    }

    @Test fun `好友不足及重复脏行都补足且不复用已有身份`() {
        val pool = arrayOf(arrayOf("a", "好友甲"), arrayOf("a", "重复"), arrayOf("b", "好友乙"),
            arrayOf("old", "已有"), emptyArray(), arrayOf(" "), arrayOf("c"))
        val people = SnsFakeGeneration.likes(pool, setOf("old", "x_fake_same"), 100,
            random = Random(2), newId = { "x_fake_same" })
        assertEquals(100, people.size)
        assertEquals(100, people.map { it.wxId }.toSet().size)
        assertFalse(people.any { it.wxId == "old" || it.wxId == "x_fake_same" })
        assertEquals(setOf("a", "b", "c"), people.filterNot { SnsFakePersonas.isFake(it.wxId) }.map { it.wxId }.toSet())
        assertEquals("好友甲", people.first { it.wxId == "a" }.displayName)
        assertEquals("c", people.first { it.wxId == "c" }.displayName)
    }

    @Test fun `手选按用户名仅加入当前好友不受随机人数影响`() {
        val people = SnsFakeGeneration.likes(arrayOf(arrayOf("a", "同名"), arrayOf("b", "同名"), arrayOf("c", "丙")),
            setOf("a"), 100, setOf("a", "b", "missing"))
        assertEquals(listOf("b"), people.map { it.wxId })
        assertEquals("同名", people.single().displayName)
    }

    @Test fun `随机与手选单次均不超过100且非正数量不生成`() {
        val pool = Array(150) { arrayOf("friend_$it", "昵称$it") }
        assertEquals(100, SnsFakeGeneration.likes(pool, emptySet(), Int.MAX_VALUE).size)
        assertEquals(100, SnsFakeGeneration.likes(pool, emptySet(), 1, pool.map { it[0] }.toSet()).size)
        assertTrue(SnsFakeGeneration.likes(pool, emptySet(), -1).isEmpty())
        assertTrue(SnsFakeGeneration.likes(emptyArray(), emptySet(), 0).isEmpty())
    }

    @Test fun `重复随机提交会跳过已经添加的真实和虚构用户`() {
        val pool = Array(2) { arrayOf("friend_$it", "昵称$it") }
        val first = SnsFakeGeneration.likes(pool, emptySet(), 100)
        val existing = first.mapTo(hashSetOf()) { it.wxId }
        val second = SnsFakeGeneration.likes(pool, existing, 100)
        assertEquals(100, second.size)
        assertTrue(second.none { it.wxId in existing })
    }
}
