package com.x.feature.wechat

import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test

class SnsFakeCodecTest {
    class Node {
        private var bytes = byteArrayOf()
        fun parseFrom(value: ByteArray): Node { bytes = value; return this }
        fun toByteArray(): ByteArray = bytes
    }
    class SnsObject {
        @JvmField val LikeUserList = arrayListOf<Node>()
        @JvmField val CommentUserList = arrayListOf<Node>()
        @JvmField var LikeCount = 0
        @JvmField var LikeUserListCount = 0
        @JvmField var CommentCount = 0
        @JvmField var CommentUserListCount = 0
        fun toByteArray(): ByteArray = ByteArrayOutputStream().also { out ->
            out.write("$LikeCount,$LikeUserListCount,$CommentCount,$CommentUserListCount".toByteArray())
            (LikeUserList + CommentUserList).forEach { out.write(it.toByteArray()) }
        }.toByteArray()
    }

    @Test fun `100人合成节点保留各自用户名和中文昵称`() {
        val entry = SnsFakeStore.Entry()
        SnsFakeGeneration.likes(emptyArray(), emptySet(), 100).forEach {
            entry.likes.add(SnsFakeStore.Like(it.wxId, it.displayName))
        }
        val sns = SnsObject()
        val result = merge(sns, entry)
        assertTrue(result.success)
        assertEquals(100, sns.LikeCount)
        assertEquals(100, sns.LikeUserListCount)
        assertEquals(100, sns.LikeUserList.map { SnsFakeCodec.username(it) }.toSet().size)
        for ((index, node) in sns.LikeUserList.withIndex()) {
            val nickname = entry.likes[index].displayName.toByteArray()
            assertTrue(contains(node.toByteArray(), byteArrayOf(0x12, nickname.size.toByte()) + nickname))
        }
    }

    @Test fun `已有真实赞与重复账本不会重复注入且二次合并数量不增长`() {
        val sns = SnsObject()
        sns.LikeUserList.add(Node().parseFrom(SnsFakeCodec.buildNode("real", "真实好友", "", 1, 1, 1)))
        sns.LikeCount = 1
        sns.LikeUserListCount = 1
        val entry = SnsFakeStore.Entry().apply {
            likes.add(SnsFakeStore.Like("real", "真实好友"))
            likes.add(SnsFakeStore.Like("x_fake_one", "林晨"))
            likes.add(SnsFakeStore.Like("x_fake_one", "重复昵称"))
        }
        assertTrue(merge(sns, entry).success)
        assertEquals(2, sns.LikeCount)
        assertEquals(2, sns.LikeUserList.size)
        assertTrue(merge(sns, entry).success)
        assertEquals(2, sns.LikeCount)
        assertEquals(2, sns.LikeUserList.size)
        assertTrue(merge(sns, SnsFakeStore.Entry()).success)
        assertEquals(listOf("real"), sns.LikeUserList.map { SnsFakeCodec.username(it) })
        assertEquals(1, sns.LikeCount)
    }

    @Test fun `同一个评论记录只注入一次且允许同一用户不同评论`() {
        val sns = SnsObject()
        val entry = SnsFakeStore.Entry().apply {
            comments.add(SnsFakeStore.Comment("a", "x_fake_one", "林晨", "赞", 1000))
            comments.add(SnsFakeStore.Comment("a", "x_fake_one", "林晨", "赞", 1000))
            comments.add(SnsFakeStore.Comment("b", "x_fake_one", "林晨", "好看", 2000))
        }
        assertTrue(merge(sns, entry).success)
        assertEquals(2, sns.CommentCount)
        assertTrue(merge(sns, entry).success)
        assertEquals(2, sns.CommentUserList.size)
    }

    @Test fun `没有可用节点类型明确失败而非成功生成零人`() {
        val entry = SnsFakeStore.Entry().apply { likes.add(SnsFakeStore.Like("x_fake_one", "林晨")) }
        val source = byteArrayOf(1)
        val result = SnsFakeCodec.mergeObject(SnsObject(), null, null, source, entry)
        assertFalse(result.success)
        assertArrayEquals(source, result.bytes)
    }

    @Test fun `协议读取不依赖混淆字段名且损坏长度不越界`() {
        val node = Node().parseFrom(SnsFakeCodec.buildNode("x_fake_abc", "林晨", "好看", 2, 10, 20))
        assertEquals("x_fake_abc", SnsFakeCodec.username(node))
        assertEquals("", SnsFakeCodec.username(Node().parseFrom(byteArrayOf(0x0a, 0x7f, 1))))
    }

    private fun merge(sns: SnsObject, entry: SnsFakeStore.Entry): SnsFakeCodec.Result =
        SnsFakeCodec.mergeObject(sns, Node::class.java, Node::class.java, sns.toByteArray(), entry)

    private fun contains(bytes: ByteArray, sequence: ByteArray): Boolean =
        (0..bytes.size - sequence.size).any { index -> sequence.indices.all { bytes[index + it] == sequence[it] } }
}
