package com.x.compat.qq

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/** 内核 JSON 灰条插入方法按参数形状匹配的兼容测试。 */
class QqGrayTipInsertTest {

    class FakeContact

    class FakeElement

    class FakeInfo

    interface FakeCallback

    class PlainService {
        @Suppress("unused")
        fun addLocalJsonGrayTipMsg(
                contact: FakeContact,
                element: FakeElement,
                store: Boolean,
                refresh: Boolean,
                callback: FakeCallback
        ) {
        }
    }

    class InfoService {
        @Suppress("unused")
        fun r1(
                contact: FakeContact,
                element: FakeElement,
                info: FakeInfo?,
                store: Boolean,
                refresh: Boolean,
                callback: FakeCallback
        ) {
        }
    }

    class ExtService {
        @Suppress("unused")
        fun r1(
                contact: FakeContact,
                info: FakeInfo?,
                element: FakeElement,
                store: Boolean,
                refresh: Boolean,
                callback: FakeCallback
        ) {
        }
    }

    private val loader = QqGrayTipInsertTest::class.java.classLoader!!

    private fun layout(service: Any): Int? =
            QqAccess.jsonGrayInsert(
                    loader, service, FakeElement::class.java, FakeContact::class.java, FakeCallback::class.java
            )?.second

    @Test
    fun plainFiveParamMatches() {
        assertEquals(0, layout(PlainService()))
        assertNotNull(
                QqAccess.jsonGrayInsert(
                        loader, PlainService(), FakeElement::class.java, FakeContact::class.java, FakeCallback::class.java
                )
        )
    }

    @Test
    fun infoAfterElementMatches() {
        assertEquals(1, layout(InfoService()))
    }

    @Test
    fun infoBeforeElementMatches() {
        assertEquals(2, layout(ExtService()))
    }

    @Test
    fun unrelatedShapeIgnored() {
        assertEquals(null, layout(object {
            @Suppress("unused")
            fun addLocalJsonGrayTipMsg(contact: FakeContact, element: FakeElement, callback: FakeCallback) {
            }
        }))
    }
}
