package com.x.feature.wechat

import android.view.View
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertEquals
import org.junit.Test

/** 聊天行复用后的消息绑定。 */
class ChatBindingTest {
    @Test
    fun recycledRowDropsItsMessageWhenTheNewPositionIsMissing() {
        val binding = ChatBinding()
        val message = Any()
        val adapter = Adapter(listOf(Item(message)))
        val holder = Holder()
        binding.remember(adapter, holder, 0)
        assertSame(message, binding.messageOf(holder.itemView))

        binding.remember(adapter, holder, 1)
        assertNull(binding.messageOf(holder.itemView))
        binding.remember(adapter, holder, 0)
        assertSame(message, binding.messageOf(holder.itemView))
        binding.remember(null, holder, 0)
        assertNull(binding.messageOf(holder.itemView))
    }

    @Test
    fun rebindingTheSameRowReplacesThePreviousMessage() {
        val binding = ChatBinding()
        val first = Any()
        val second = Any()
        val adapter = Adapter(listOf(Item(first), Item(second)))
        val holder = Holder()
        binding.remember(adapter, holder, 0)
        binding.remember(adapter, holder, 1)
        assertSame(second, binding.messageOf(holder.itemView))
        binding.remember(adapter, holder, -1)
        assertNull(binding.messageOf(holder.itemView))
    }

    private class Holder(@JvmField val itemView: View = View(null))
    private class TimedMessage(private val at: Long) {
        fun getCreateTime(): Long = at
        fun getType(): Int = 1
    }

    private class TimedTalker(private val at: Long) {
        @JvmField val field_talker: String = "wxid_test"
        @JvmField val field_msgId: Long = 77L
        fun getCreateTime(): Long = at
        fun getType(): Int = 44
    }

    @Test fun `消息快照保留毫秒用于上线与清空边界`() {
        val info = ChatBinding().read(TimedMessage(1_800_000_000_456L))!!
        assertEquals(1_800_000_000L, info.createTimeSeconds)
        assertEquals(1_800_000_000_456L, info.createTimeMillis)
    }

    @Test fun `消息时间只读时间类型和会话字段`() {
        val empty = ChatBinding().timeOf(Any())
        assertNull(empty?.talker)
        assertEquals(0L, empty?.createTimeSeconds)
        val info = ChatBinding().timeOf(TimedTalker(1_800_000_000_456L))!!
        assertEquals(1_800_000_000L, info.createTimeSeconds)
        assertEquals(44, info.type)
        assertEquals("wxid_test", info.talker)
        assertEquals(77L, info.msgId)
    }
    private class Adapter(items: List<Item>) { @JvmField val I = Items(items) }
    private class Items(@JvmField val o: List<Item>)
    private class Item(message: Any) { @JvmField val d = Wrapper(message) }
    private class Wrapper(@JvmField val b: Any)
}
