package com.x.ai

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CancellationException

class AiChatSummaryToolsTest {
    @Test fun `时间范围预设覆盖今天昨天与最近时段`() {
        val now = AiTimeRange.parse("2024-03-01 09:20")
        assertEquals(AiTimeRange.today(now), AiChatSummaryTools.range("today", now))
        assertEquals(AiTimeRange.yesterday(now), AiChatSummaryTools.range("yesterday", now))
        assertEquals(AiTimeRange.recent(1, now), AiChatSummaryTools.range("recent_1h", now))
        assertEquals(AiTimeRange.recent(24, now), AiChatSummaryTools.range("recent_24h", now))
        assertEquals(AiTimeRange.recent(168, now), AiChatSummaryTools.range("recent_7d", now))
        assertNull(AiChatSummaryTools.range("unknown", now))
    }

    @Test fun `工具声明时间枚举并执行所选时段`() {
        val now = AiTimeRange.parse("2024-03-01 09:20")
        val captured = ArrayList<AiTimeRange>()
        val call = AiCall()
        val registry = AiToolRegistry()
        AiChatSummaryTools.register(registry, call, {}, { now }, summarize = { range ->
            captured += range
            AiSummaryResult("今日总结")
        })
        val function = registry.schema(AiFormat.CHAT).single().jsonObject["function"]!!.jsonObject
        assertEquals("summarize_chat", function["name"]!!.jsonPrimitive.content)
        val parameters = function["parameters"]!!.jsonObject
        val rangeSchema = parameters["properties"]!!.jsonObject["range"]!!.jsonObject
        assertEquals(setOf("today", "yesterday", "recent_1h", "recent_24h", "recent_7d"),
                rangeSchema["enum"]!!.jsonArray.map { it.jsonPrimitive.content }.toSet())
        val formatSchema = parameters["properties"]!!.jsonObject["format"]!!.jsonObject
        assertEquals(setOf("image", "text"), formatSchema["enum"]!!.jsonArray.map { it.jsonPrimitive.content }.toSet())
        assertEquals(listOf("range"), parameters["required"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("今日总结", registry.run("summarize_chat", """{"range":"today"}"""))
        assertEquals(listOf(AiTimeRange.today(now)), captured)
        val invalid = registry.run("summarize_chat", """{"range":"all"}""")
        assertTrue(invalid.contains("请选择有效的总结时段"))
        val invalidFormat = registry.run("summarize_chat", """{"range":"today","format":"video"}""")
        assertTrue(invalidFormat.contains("请选择有效的总结形式"))
        assertEquals(1, captured.size)
    }

    @Test fun `默认调用生成总结图片且显式文字不生成图片`() {
        val now = AiTimeRange.parse("2024-03-01 09:20")
        val stats = AiSummaryStats(3, 1, 0, List(24) { 0 }, emptyList())
        var rendered = 0
        var renderedRange: AiTimeRange? = null
        val call = AiCall()
        val registry = AiToolRegistry()
        AiChatSummaryTools.register(registry, call, {}, { now }, summarize = { AiSummaryResult("【核心摘要】\n今日总结", stats) },
                emitImage = { range, result ->
                    rendered++
                    renderedRange = range
                    assertEquals("【核心摘要】\n今日总结", result.text)
                    assertEquals(stats, result.stats)
                })
        val image = registry.run("summarize_chat", """{"range":"today"}""")
        assertTrue(image.contains("聊天总结图片"))
        assertEquals(1, rendered)
        assertEquals(AiTimeRange.today(now), renderedRange)
        val text = registry.run("summarize_chat", """{"range":"yesterday","format":"text"}""")
        assertEquals("【核心摘要】\n今日总结", text)
        assertEquals(1, rendered)
    }

    @Test fun `没有聊天记录和图片生成失败时返回文字`() {
        val now = AiTimeRange.parse("2024-03-01 09:20")
        var rendered = 0
        val call = AiCall()
        val registry = AiToolRegistry()
        val empty = AiSummaryStats(0, 0, 0, List(24) { 0 }, emptyList())
        AiChatSummaryTools.register(registry, call, {}, { now }, summarize = { AiSummaryResult("所选时段没有聊天记录。", empty) },
                emitImage = { _, _ -> rendered++ })
        assertEquals("所选时段没有聊天记录。", registry.run("summarize_chat", """{"range":"today"}"""))
        assertEquals(0, rendered)
        var failRendered = 0
        val failed = AiToolRegistry()
        AiChatSummaryTools.register(failed, call, {}, { now },
                summarize = { AiSummaryResult("【核心摘要】\n今日总结", AiSummaryStats(3, 1, 0, List(24) { 0 }, emptyList())) },
                emitImage = { _, _ -> failRendered++; throw IllegalStateException("图片内存不足") })
        assertEquals("【核心摘要】\n今日总结", failed.run("summarize_chat", """{"range":"today"}"""))
        assertEquals(1, failRendered)
    }

    @Test fun `取消后不再执行聊天总结`() {
        val call = AiCall()
        val registry = AiToolRegistry()
        var executed = false
        AiChatSummaryTools.register(registry, call, {}, { 1_000L }, summarize = {
            executed = true
            AiSummaryResult("结果")
        })
        call.cancel()
        assertThrows(CancellationException::class.java) { registry.run("summarize_chat", """{"range":"today"}""") }
        assertFalse(executed)
    }
}
