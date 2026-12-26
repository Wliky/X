package com.x.compat.qq

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/** 气泡 ViewHolder 取消息项的反射兼容测试。 */
class QqBubbleAccessTest {

    private class FakeMessage(val text: String) {
        @Suppress("unused")
        fun getMsgRecord(): Any = text
    }

    private class HolderWithGetter(val message: FakeMessage)

    private class HolderWithField(private val item: FakeMessage)

    /** 方法返回类型带 getMsgRecord 时直接按方法取消息项。 */
    @Test
    fun bubbleMessagePrefersGetterByReturnType() {
        val message = FakeMessage("method")
        val holder = HolderWithGetter(message)
        assertSame(message, QqAccess.bubbleMessage(holder))
        assertEquals("method", QqAccess.msgRecord(FakeMessage::class.java.classLoader!!, QqAccess.bubbleMessage(holder)))
    }

    /** 方法取不到时按字段类型回退到消息项字段。 */
    @Test
    fun bubbleMessageFallsBackToField() {
        val message = FakeMessage("field")
        val holder = HolderWithField(message)
        assertSame(message, QqAccess.bubbleMessage(holder))
    }
}
