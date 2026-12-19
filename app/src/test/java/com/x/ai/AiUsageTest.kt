package com.x.ai

import android.content.ContextWrapper
import com.x.diagnostics.MemoryPreferences
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class AiUsageTest {
    private fun parse(body: String, format: AiFormat = AiFormat.CHAT) = AiUsage.parse(Json.parseToJsonElement(body).jsonObject, format)

    @Test fun chatUsageIncludesCachedAndReasoningWithoutDoubleCounting() {
        val usage = parse("""{"usage":{"prompt_tokens":100,"completion_tokens":50,"total_tokens":150,"prompt_tokens_details":{"cached_tokens":80},"completion_tokens_details":{"reasoning_tokens":20}}}""")
        assertEquals(AiUsage(100, 50, 150, 80, 20), usage)
        assertEquals(150L, AiUsageTotals().add(usage).total)
    }

    @Test fun responsesUseTheirOwnFieldNamesAndComputeMissingTotal() {
        val usage = parse("""{"usage":{"input_tokens":200,"output_tokens":60,"input_tokens_details":{"cached_tokens":100},"output_tokens_details":{"reasoning_tokens":10}}}""", AiFormat.RESPONSES)
        assertEquals(AiUsage(200, 60, 260, 100, 10), usage)
    }

    @Test fun chatCacheHitsFromTopLevelFieldAreCounted() {
        val usage = parse("""{"usage":{"prompt_tokens":100,"completion_tokens":50,"total_tokens":150,"prompt_cache_hit_tokens":80}}""")
        assertEquals(AiUsage(100, 50, 150, 80, null), usage)
    }

    @Test fun absentAndMalformedUsageNeverBecomeEstimatedTokens() {
        for (body in listOf("{}", """{"usage":null}""", """{"usage":[]}""",
                """{"usage":{"prompt_tokens":-1,"completion_tokens":"20","total_tokens":1.5}}""")) {
            assertEquals(AiUsage(), parse(body))
        }
        val stats = AiUsageTotals().add(AiUsage())
        assertNull(stats.total)
        assertEquals(0L, stats.reported)
        assertEquals(1L, stats.unreported)
    }

    @Test fun zeroUsageIsARealReport() {
        val stats = AiUsageTotals().add(parse("""{"usage":{"prompt_tokens":0,"completion_tokens":0}}"""))
        assertEquals(0L, stats.total)
        assertEquals(1L, stats.reported)
        assertEquals(0L, stats.unreported)
        assertNull(stats.cached)
    }

    @Test fun partialReportsKeepMissingFieldsUnknownAndPreserveEarlierTotals() {
        val stats = AiUsageTotals().add(AiUsage(10, 5, 15)).add(AiUsage(input = 3)).add(AiUsage())
        assertEquals(13L, stats.input)
        assertEquals(5L, stats.output)
        assertEquals(15L, stats.total)
        assertEquals(1L, stats.reported)
        assertEquals(2L, stats.unreported)
        assertNull(parse("""{"usage":{"prompt_tokens":5}}""").total)
    }

    @Test fun invalidSubsetCountsAreNotDisplayedAsRealUsage() {
        val usage = parse("""{"usage":{"prompt_tokens":10,"completion_tokens":5,"prompt_tokens_details":{"cached_tokens":11},"completion_tokens_details":{"reasoning_tokens":6}}}""")
        assertNull(usage.cached)
        assertNull(usage.reasoning)
        assertEquals(15L, usage.total)
    }

    @Test fun totalsDoNotWrapOnOverflow() {
        val stats = AiUsageTotals().add(AiUsage(Long.MAX_VALUE, 0, Long.MAX_VALUE)).add(AiUsage(2, 3, 5))
        assertEquals(Long.MAX_VALUE, stats.input)
        assertEquals(Long.MAX_VALUE, stats.total)
        assertNull(parse("""{"usage":{"prompt_tokens":9223372036854775807,"completion_tokens":1}}""").total)
    }

    @Test fun requestCountersKeepAllAndAutomaticReplyCallsSeparate() {
        val stats = AiUsageTotals().addRequest(false).addRequest(true).add(AiUsage(total = 12))
        assertEquals(2L, stats.requests)
        assertEquals(1L, stats.autoReplies)
        assertEquals(12L, stats.total)
    }

    @Test fun `界面和后台使用不同实例时也能收到记账与清空通知`() {
        val preferences = MemoryPreferences()
        val reader = AiUsageStore(ContextWrapper(null), preferences)
        val writer = AiUsageStore(ContextWrapper(null), preferences)
        val initial = reader.changes.value
        writer.recordRequest(true)
        writer.record(AiUsage(total = 21L))
        assertEquals(initial + 2, reader.changes.value)
        assertEquals(21L, reader.snapshot().total)
        writer.clear()
        assertEquals(initial + 3, reader.changes.value)
        assertEquals(0L, reader.snapshot().requests)
    }

    @Test fun dailyLedgerKeepsSevenDaysAndBreakdown() {
        val store = AiUsageStore(ContextWrapper(null), MemoryPreferences())
        store.record(AiUsage(10, 5, 15, 3, 2))
        store.recordRequest(false)
        val days = store.daily()
        assertEquals(7, days.size)
        val today = days.last()
        assertEquals(15L, today.tokens)
        assertEquals(1L, today.requests)
        assertEquals(10L, today.input)
        assertEquals(5L, today.output)
        assertEquals(3L, today.cached)
        assertEquals(2L, today.reasoning)
    }
}
