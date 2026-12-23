package com.x.feature.wechat

import org.junit.Assert.*
import org.junit.Test

class SnsMenuDispatchTest {
    private class Fixture {
        val posted = ArrayList<() -> Unit>()
        val opened = ArrayList<Pair<SnsMenuDispatch.Action, String?>>()
        val failures = ArrayList<Throwable>()
        var proceeded = 0
        val dispatch = SnsMenuDispatch<String>(posted::add, { action, target -> opened += action to target }, failures::add)
        fun click(item: Any?, id: Int, fallback: () -> String? = { "fallback" }): Any? =
                dispatch.run(item, id, fallback) { proceeded++; "host" }
        fun drain() { posted.toList().also { posted.clear() }.forEach { it() } }
    }

    @Test fun `转发集赞评论都异步派发各自绑定的动态且不进入宿主分支`() {
        val fixture = Fixture()
        SnsMenuDispatch.Action.entries.forEach { action ->
            val item = Any()
            fixture.dispatch.bind(item, action.name)
            assertNull(fixture.click(item, action.itemId))
            assertTrue(fixture.opened.isEmpty())
        }
        fixture.drain()
        assertEquals(SnsMenuDispatch.Action.entries.map { it to it.name }, fixture.opened)
        assertEquals(0, fixture.proceeded)
        assertTrue(fixture.failures.isEmpty())
    }

    @Test fun `相同菜单项重复回调只打开一次且重新绑定后可再次打开`() {
        val fixture = Fixture()
        val item = Any()
        val id = SnsMenuDispatch.Action.LIKE.itemId
        fixture.dispatch.bind(item, "first")
        fixture.click(item, id)
        fixture.click(item, id)
        fixture.drain()
        assertEquals(listOf(SnsMenuDispatch.Action.LIKE to "first"), fixture.opened)
        fixture.dispatch.bind(item, "second")
        fixture.click(item, id)
        fixture.drain()
        assertEquals("second", fixture.opened.last().second)
        assertEquals(2, fixture.opened.size)
    }

    @Test fun `旧菜单项仍使用旧绑定而非最新长按快照`() {
        val fixture = Fixture()
        val first = Any()
        val second = Any()
        fixture.dispatch.bind(first, "first-moment")
        fixture.dispatch.bind(second, "second-moment")
        fixture.click(first, SnsMenuDispatch.Action.COMMENT.itemId) { "latest-moment" }
        fixture.drain()
        assertEquals("first-moment", fixture.opened.single().second)
    }

    @Test fun `普通宿主项原样放行且不触发弹窗`() {
        val fixture = Fixture()
        assertEquals("host", fixture.click(Any(), 42))
        assertEquals(1, fixture.proceeded)
        assertTrue(fixture.posted.isEmpty())
    }

    @Test fun `没有菜单对象时仍按编号派发且失效目标交由入口提示`() {
        val fixture = Fixture()
        fixture.click(null, SnsMenuDispatch.Action.FORWARD.itemId) { null }
        fixture.drain()
        assertEquals(listOf(SnsMenuDispatch.Action.FORWARD to null), fixture.opened)
        assertEquals(0, fixture.proceeded)
    }

    @Test fun `回滚清理会取消已经投递但尚未打开的弹窗`() {
        val fixture = Fixture()
        fixture.click(Any(), SnsMenuDispatch.Action.LIKE.itemId)
        fixture.dispatch.clear()
        fixture.drain()
        assertTrue(fixture.opened.isEmpty())
        fixture.click(Any(), SnsMenuDispatch.Action.COMMENT.itemId)
        fixture.drain()
        assertEquals(1, fixture.opened.size)
    }

    @Test fun `解析目标投递和弹窗入口异常都统一报告且不进入宿主分支`() {
        val failures = ArrayList<Throwable>()
        val error = IllegalStateException("open failed")
        val resolve = SnsMenuDispatch<String>({ it() }, { _, _ -> fail("must not open") }, failures::add)
        assertNull(resolve.run(null, SnsMenuDispatch.Action.LIKE.itemId, { throw error }) { fail("must not proceed") })
        val post = SnsMenuDispatch<String>({ throw error }, { _, _ -> fail("must not open") }, failures::add)
        assertNull(post.run(null, SnsMenuDispatch.Action.COMMENT.itemId, { null }) { fail("must not proceed") })
        val open = SnsMenuDispatch<String>({ it() }, { _, _ -> throw error }, failures::add)
        assertNull(open.run(null, SnsMenuDispatch.Action.FORWARD.itemId, { null }) { fail("must not proceed") })
        assertEquals(listOf(error, error, error), failures)
    }
}
