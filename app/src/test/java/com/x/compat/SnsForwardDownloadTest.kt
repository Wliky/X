package com.x.compat

import org.junit.Assert.*
import org.junit.Test

class SnsForwardDownloadTest {
    private class Scene(private val other: String, private val name: String) {
        companion object {
            @JvmField val unrelated = "timeline"
            @JvmField val album = Scene("other", "album")
            @JvmField val timeline = Scene("other", "timeline")
        }
    }

    @Test fun `原图下载场景同时查静态实例与实例名称字段`() {
        assertSame(Scene.timeline, SnsForwardDownload.timelineScene(Scene::class.java))
        assertNull(SnsForwardDownload.timelineScene(String::class.java))
    }

    @Test fun `本地命中不触发下载`() {
        val result = SnsForwardDownload.awaitFile("图片", 10, { "image.jpg" }, { error("不应下载") }, { false }, { 0 }, {})
        assertEquals("image.jpg", result)
    }

    @Test fun `冷图触发后等到文件可用`() {
        var now = 0L
        var requested = 0
        val result = SnsForwardDownload.awaitFile("图片", 10,
                { if (now >= 2) "cold.jpg" else null }, { requested++; true }, { false }, { now }, { now++ })
        assertEquals("cold.jpg", result)
        assertEquals(1, requested)
    }

    @Test fun `接口拒绝不等待超时`() {
        var polls = 0
        val error = runCatching {
            SnsForwardDownload.awaitFile("图片", 10, { null }, { false }, { false }, { 0 }, { polls++ })
        }.exceptionOrNull()
        assertTrue(error?.message.orEmpty().contains("拒绝"))
        assertEquals(0, polls)
    }

    @Test fun `接口接受但文件未就绪明确超时`() {
        var now = 0L
        val error = runCatching {
            SnsForwardDownload.awaitFile("视频", 3, { null }, { true }, { false }, { now }, { now++ })
        }.exceptionOrNull()
        assertTrue(error?.message.orEmpty().contains("超时"))
        assertEquals(3L, now)
    }

    @Test fun `读取本地文件期间取消不得把文件交给后续转发`() {
        var canceled = false
        val error = runCatching {
            SnsForwardDownload.awaitFile("图片", 10,
                    { canceled = true; "ready.jpg" }, { error("不应下载") }, { canceled }, { 0 }, {})
        }.exceptionOrNull()
        assertTrue(error is InterruptedException)
    }

    @Test fun `下载返回期间取消不得继续轮询或报告下载失败`() {
        for (accepted in listOf(true, false)) {
            var canceled = false
            var reads = 0
            val error = runCatching {
                SnsForwardDownload.awaitFile("实况视频", 10,
                        { reads++; null }, { canceled = true; accepted }, { canceled }, { 0 }, { error("不应等待") })
            }.exceptionOrNull()
            assertTrue(error is InterruptedException)
            assertEquals(1, reads)
        }
    }

    @Test fun `取消不触发接口且等待中可中止`() {
        val before = runCatching {
            SnsForwardDownload.awaitFile("图片", 3, { error("不应读取") }, { error("不应请求") }, { true }, { 0 }, {})
        }.exceptionOrNull()
        assertTrue(before is InterruptedException)
        var canceled = false
        val during = runCatching {
            SnsForwardDownload.awaitFile("图片", 3, { null }, { true }, { canceled }, { 0 }, { canceled = true })
        }.exceptionOrNull()
        assertTrue(during is InterruptedException)
    }
}
