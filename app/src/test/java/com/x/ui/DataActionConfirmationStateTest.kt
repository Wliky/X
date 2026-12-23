package com.x.ui

import org.junit.Assert.*
import org.junit.Test

class DataActionConfirmationStateTest {
    @Test fun `评论清理入口允许已知零原文但仍阻止未知数量与忙碌状态`() {
        assertTrue(recordActionEnabled(ClearTarget.COMMENT_ARCHIVE, 0, idle = true))
        assertTrue(recordActionEnabled(ClearTarget.COMMENT_ARCHIVE, 2, idle = true))
        assertFalse(recordActionEnabled(ClearTarget.COMMENT_ARCHIVE, null, idle = true))
        assertFalse(recordActionEnabled(ClearTarget.COMMENT_ARCHIVE, -1, idle = true))
        for (count in listOf(null, 0, 2)) {
            assertFalse(recordActionEnabled(ClearTarget.COMMENT_ARCHIVE, count, idle = false))
        }
    }

    @Test fun `其他记录入口仍要求已知正数且空闲`() {
        for (target in listOf(ClearTarget.DELETED, ClearTarget.FAKE_LIKES, ClearTarget.FAKE_COMMENTS,
                ClearTarget.TIME_OVERRIDES, ClearTarget.FAILED, ClearTarget.REAL_NAME)) {
            assertFalse(target.name, recordActionEnabled(target, null, idle = true))
            assertFalse(target.name, recordActionEnabled(target, 0, idle = true))
            assertTrue(target.name, recordActionEnabled(target, 1, idle = true))
            assertFalse(target.name, recordActionEnabled(target, 1, idle = false))
        }
    }

    @Test fun `取消或返回不执行数据操作且退出前保留目标`() {
        val state = DataActionConfirmationState()
        state.open(ClearTarget.DELETED)
        val request = requireNotNull(state.request)
        assertNull(state.finish(request))
        state.dismiss()
        assertSame(request, state.request)
        assertFalse(request.visible)
        assertNull(state.finish(request))
        assertNull(state.request)
    }

    @Test fun `确认只在退出完成后交付一次且期间不被新目标覆盖`() {
        val state = DataActionConfirmationState()
        state.open(ClearTarget.TIME_OVERRIDES)
        val request = requireNotNull(state.request)
        state.confirm()
        state.confirm()
        state.open(ClearTarget.DELETED)
        assertSame(request, state.request)
        assertEquals(ClearTarget.TIME_OVERRIDES, state.finish(request))
        assertNull(state.finish(request))
    }

    @Test fun `评论历史归档与时间显示使用独立确认目标且取消不清理`() {
        val state = DataActionConfirmationState()
        state.open(ClearTarget.COMMENT_ARCHIVE)
        val archive = requireNotNull(state.request)
        state.dismiss()
        assertNull(state.finish(archive))
        state.open(ClearTarget.TIME_OVERRIDES)
        val time = requireNotNull(state.request)
        state.confirm()
        assertEquals(ClearTarget.TIME_OVERRIDES, state.finish(time))
        state.open(ClearTarget.COMMENT_ARCHIVE)
        val retry = requireNotNull(state.request)
        state.confirm()
        assertEquals(ClearTarget.COMMENT_ARCHIVE, state.finish(retry))
        assertNull(state.finish(retry))
    }

    @Test fun `旧窗口完成回调不关闭后来打开的确认且取消后点击无效`() {
        val state = DataActionConfirmationState()
        state.open(ClearTarget.IMPORT)
        val previous = requireNotNull(state.request)
        state.dismiss()
        state.confirm()
        assertNull(state.finish(previous))
        state.open(ClearTarget.DEX_CACHE)
        val current = requireNotNull(state.request)
        assertNull(state.finish(previous))
        assertSame(current, state.request)
        state.confirm()
        assertEquals(ClearTarget.DEX_CACHE, state.finish(current))
    }
}
