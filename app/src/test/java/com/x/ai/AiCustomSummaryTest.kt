package com.x.ai

import android.content.Context
import android.content.ContextWrapper
import com.x.diagnostics.MemoryPreferences
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class AiCustomSummaryTest {
    private val zone = ZoneId.systemDefault()
    private val now = at("2026-12-25 21:40")

    private fun at(value: String): Long = LocalDateTime.parse(value, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
            .atZone(zone).toInstant().toEpochMilli()

    private class MemoryContext : ContextWrapper(null)

    @Test fun `记忆合并时段保留最近问答并支持过期`() {
        var memory = AiCustomSummaryMemory()
        memory = memory.add(AiCustomSummaryQa("问1", at("2026-12-24 00:00"), at("2026-12-25 00:00"), "答1", now, "统计1"), now)
        memory = memory.add(AiCustomSummaryQa("问2", now - 3_600_000, now, "答2", now + 1000, "统计2"), now + 1000)
        assertEquals(2, memory.qa.size)
        assertTrue(memory.coveredAt(at("2026-12-24 12:00")))
        assertFalse(memory.coveredAt(now - 7_200_000))
        val context = memory.contextText()
        assertTrue(context.contains("问1") && context.contains("问2"))
        assertTrue(context.indexOf("问2") < context.indexOf("问1"))
        val expired = memory.prune(memory.updatedAt + AiCustomSummaryMemory.EXPIRE_MS + 1)
        assertTrue(expired.qa.isEmpty())
        assertTrue(expired.covered.isEmpty())
        for (index in 3..8) {
            memory = memory.add(AiCustomSummaryQa("问$index", now - 1000, now, "答$index", now + index * 1000L), now + index * 1000L)
        }
        assertEquals(AiCustomSummaryMemory.MAX_QA, memory.qa.size)
        assertEquals("问4", memory.qa.first().question)
    }

    @Test fun `记忆时段合并重叠与相邻区间`() {
        val merged = AiCustomSummaryMemory.merge(listOf(
                AiMemoryRange(300, 400), AiMemoryRange(100, 200), AiMemoryRange(200, 250), AiMemoryRange(500, 600)))
        assertEquals(listOf(AiMemoryRange(100, 250), AiMemoryRange(300, 400), AiMemoryRange(500, 600)), merged)
    }

    @Test fun `记忆存储按会话读写并可清空`() {
        val prefs = MemoryPreferences()
        val store = AiCustomSummaryStore(MemoryContext(), prefs)
        store.save("self", "friend", AiCustomSummaryMemory(updatedAt = now,
                qa = listOf(AiCustomSummaryQa("问", now - 1000, now, "答", now, "统计"))))
        val loaded = store.load("self", "friend", now)
        assertEquals(1, loaded.qa.size)
        assertEquals("答", loaded.qa.single().answer)
        assertTrue(store.load("self", "other", now).qa.isEmpty())
        store.clear()
        assertTrue(store.load("self", "friend", now).qa.isEmpty())
    }
}
