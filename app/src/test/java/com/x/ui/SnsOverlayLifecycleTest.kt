package com.x.ui

import org.junit.Assert.*
import org.junit.Test

class SnsOverlayLifecycleTest {
    @Test fun `正常退出先卸载再转发且重复动画回调不会重复执行`() {
        val events = ArrayList<String>()
        val scheduled = ArrayList<() -> Unit>()
        val lifecycle = SnsOverlayLifecycle(scheduled::add) { events += "detach" }
        lifecycle.close { events += "forward" }
        assertTrue(lifecycle.closing)
        assertTrue(events.isEmpty())
        lifecycle.finish()
        lifecycle.finish()
        scheduled.single()()
        assertEquals(listOf("detach", "forward"), events)
    }

    @Test fun `首次绘制前关闭没有退出回调时兜底仍释放会话并打开下一弹窗`() {
        val events = ArrayList<String>()
        var fallback: (() -> Unit)? = null
        val lifecycle = SnsOverlayLifecycle({ fallback = it }) { events += "detach" }
        lifecycle.close { events += "next" }
        assertTrue(events.isEmpty())
        requireNotNull(fallback).invoke()
        assertEquals(listOf("detach", "next"), events)
        lifecycle.finish()
        assertEquals(2, events.size)
    }

    @Test fun `快速连续打开仅交接到最新弹窗且只安排一个退出兜底`() {
        val events = ArrayList<String>()
        val scheduled = ArrayList<() -> Unit>()
        val lifecycle = SnsOverlayLifecycle(scheduled::add) { events += "detach" }
        lifecycle.close { events += "old" }
        lifecycle.close { events += "latest" }
        assertEquals(1, scheduled.size)
        scheduled.single()()
        assertEquals(listOf("detach", "latest"), events)
    }

    @Test fun `功能关闭或宿主销毁会清除排队操作`() {
        val events = ArrayList<String>()
        val scheduled = ArrayList<() -> Unit>()
        val lifecycle = SnsOverlayLifecycle(scheduled::add) { events += "detach" }
        lifecycle.close { events += "forward" }
        lifecycle.close()
        lifecycle.finish()
        scheduled.single()()
        assertEquals(listOf("detach"), events)
    }

    @Test fun `陈旧回调不会释放仍在显示或已经释放的会话`() {
        var released = 0
        var opened = 0
        val lifecycle = SnsOverlayLifecycle({}) { released++ }
        lifecycle.finish()
        assertEquals(0, released)
        lifecycle.close()
        lifecycle.finish()
        lifecycle.close { opened++ }
        lifecycle.finish()
        assertEquals(1, released)
        assertEquals(0, opened)
    }
}
