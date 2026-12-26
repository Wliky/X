package com.x.feature.wechat

import com.x.data.MessageTimeOverride
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageTimeEditLogicTest {

    private fun info(
            msgId: Long = 7L,
            createTimeSeconds: Long = 1_700_000_000L,
            talker: String? = "wxid_test"
    ): ChatBinding.MessageInfo =
            ChatBinding.MessageInfo(createTimeSeconds, 1, 0, talker, "hello", null, msgId, Any())

    @Test
    fun acceptsOnlyPersistedMessages() {
        assertTrue(MessageTimeEditLogic.accepts(info()))
        assertFalse(MessageTimeEditLogic.accepts(null))
        assertFalse(MessageTimeEditLogic.accepts(info(msgId = 0L)))
        assertFalse(MessageTimeEditLogic.accepts(info(createTimeSeconds = 0L)))
        assertFalse(MessageTimeEditLogic.accepts(info(talker = "")))
        assertFalse(MessageTimeEditLogic.accepts(info(talker = null)))
    }

    @Test
    fun nativeTimeItemRequiresVisibleNonBlankTextView() {
        assertTrue(MessageTimeEditLogic.hasNativeTime(android.view.View.VISIBLE, "星期一 08:05"))
        assertFalse(MessageTimeEditLogic.hasNativeTime(android.view.View.GONE, "星期一 08:05"))
        assertFalse(MessageTimeEditLogic.hasNativeTime(android.view.View.INVISIBLE, "星期一 08:05"))
        assertFalse(MessageTimeEditLogic.hasNativeTime(android.view.View.VISIBLE, null))
        assertFalse(MessageTimeEditLogic.hasNativeTime(android.view.View.VISIBLE, "  "))
    }

    @Test
    fun matchesAccountAndMessageIdentity() {
        val entry = MessageTimeOverride("wxid_me", 7L, "p2:00", "wxid_test", 1_700_000_000L, 1_800_000_000_000L)
        assertTrue(MessageTimeEditLogic.matches(entry, "wxid_me", info()))
        assertFalse(MessageTimeEditLogic.matches(entry, "wxid_other", info()))
        assertFalse(MessageTimeEditLogic.matches(entry, "wxid_me", info(msgId = 8L)))
        assertFalse(MessageTimeEditLogic.matches(entry, "wxid_me", info(createTimeSeconds = 1_700_000_001L)))
        assertFalse(MessageTimeEditLogic.matches(entry, "wxid_me", info(talker = "wxid_other")))
        assertFalse(MessageTimeEditLogic.matches(null, "wxid_me", info()))
        assertFalse(MessageTimeEditLogic.matches(entry, "wxid_me", null))
    }

    @Test
    fun repeatedTimeRefreshAndSecondEditKeepTheFirstNativeSnapshot() {
        val state = MessageTimeRenderState("原生 08:00", 0)
        repeat(20) { state.render("覆盖 09:00", 0) }
        state.render("覆盖 10:00", 0)
        val restored = state.restore("覆盖 10:00", 0)
        assertEquals("原生 08:00", restored.text)
        assertEquals(0, restored.visibility)
    }

    @Test
    fun beforeBindRestoresTheOldTextEvenWhenHostOnlyChangesVisibility() {
        val oldRow = MessageTimeRenderState("原生 A", 0)
        oldRow.render("覆盖 A", 0)
        val beforeBind = oldRow.restore("覆盖 A", 0)
        assertEquals("原生 A", beforeBind.text)

        val newRow = MessageTimeRenderState(beforeBind.text, 8)
        newRow.render("覆盖 B", 0)
        val disabled = newRow.restore("覆盖 B", 0)
        assertEquals("原生 A", disabled.text)
        assertEquals(8, disabled.visibility)
    }

    @Test
    fun afterBindCapturesNewNativeTextInsteadOfRestoringThePreviousRow() {
        val first = MessageTimeRenderState("原生 A", 0)
        first.render("覆盖 A", 0)
        assertEquals("原生 A", first.restore("覆盖 A", 0).text)

        val rebound = MessageTimeRenderState("原生 B", 4)
        rebound.render("覆盖 B", 0)
        val restored = rebound.restore("覆盖 B", 0)
        assertEquals("原生 B", restored.text)
        assertEquals(4, restored.visibility)
    }

    @Test
    fun restoreDoesNotClobberTextAlreadyReplacedByTheHost() {
        val state = MessageTimeRenderState("旧原生", 8)
        state.render("覆盖", 0)
        val restored = state.restore("宿主新文本", 0)
        assertEquals("宿主新文本", restored.text)
        assertEquals(0, restored.visibility)
    }

    @Test
    fun restoreKeepsNewHostVisibilityWhileRemovingOwnedText() {
        val state = MessageTimeRenderState("原生", 0)
        state.render("覆盖", 0)
        val restored = state.restore("覆盖", 8)
        assertEquals("原生", restored.text)
        assertEquals(8, restored.visibility)
    }

    @Test
    fun eachRefreshBurstQueuesExactlyOneRedrawAndCanBeCancelled() {
        val gate = MessageTimeRefreshGate()
        assertEquals(1, (1..100).count { gate.request() })
        gate.finish()
        assertTrue(gate.request())
        gate.finish()
        assertTrue(gate.request())
        assertFalse(gate.request())
    }

    @Test
    fun sameAccountNotificationsDoNotInvalidateCachedBindings() {
        val state = MessageTimeAccountState()
        assertTrue(state.change("wxid_me"))
        val generation = state.generation
        repeat(100) {
            assertFalse(state.change("wxid_me"))
            assertTrue(state.matches("wxid_me", generation))
        }
        assertEquals(generation, state.generation)
    }

    @Test
    fun switchingBackToTheSameAccountStillInvalidatesOldRowsAndMenus() {
        val state = MessageTimeAccountState()
        state.change("wxid_me")
        val generation = state.generation
        state.change("wxid_other")
        assertFalse(state.matches("wxid_me", generation))
        state.change("wxid_me")
        assertFalse(state.matches("wxid_me", generation))
        assertTrue(state.matches("wxid_me", state.generation))
        state.change("")
        assertFalse(state.matches("wxid_me", generation))
        assertFalse(state.matches("", state.generation))
    }

    @Test
    fun unknownAccountsAndInvalidRecordsNeverQualifyOrMatch() {
        val entry = MessageTimeOverride("wxid_me", 7L, "p2:00", "wxid_test", 1_700_000_000L, 1_800_000_000_000L)
        assertTrue(entry.valid)
        val invalid = listOf(entry.copy(account = ""), entry.copy(account = "  "),
                entry.copy(msgId = 0L), entry.copy(format = ""), entry.copy(format = " "),
                entry.copy(talker = ""), entry.copy(createTimeSeconds = 0L), entry.copy(overrideMillis = 0L))
        invalid.forEach {
            assertFalse(it.valid)
            assertFalse(MessageTimeEditLogic.matches(it, it.account, info(msgId = it.msgId,
                    createTimeSeconds = it.createTimeSeconds, talker = it.talker)))
        }
        assertFalse(MessageTimeEditLogic.matches(entry, "", info()))
        assertFalse(entry.key == entry.copy(account = "wxid_other").key)
        assertFalse(entry.key == entry.copy(format = "detail").key)
        assertTrue(MessageTimeEditLogic.matches(entry.copy(format = "detail"), "wxid_me", info()))
    }

    @Test
    fun nativeFormatterReceivesMillisecondsAndChatSeparatorFlags() {
        var calls = 0
        val expected = StringBuilder("昨天 晚上 8:05")
        val text = MessageTimeEditLogic.format(1_700_000_000_000L, MessageTimeFormatProfile(0, listOf(false, false))) { millis, mode ->
            calls++
            assertEquals(1_700_000_000_000L, millis)
            assertFalse(mode.flags[0])
            assertFalse(mode.flags[1])
            expected
        }
        assertEquals(1, calls)
        assertSame(expected, text)
    }

    @Test
    fun nativeDateLabelsAndClockStylesAreNotRewritten() {
        for (expected in listOf("今天", "昨天", "今天 08:05", "今天 上午8:05", "Today", "Yesterday", "08:05", "晚上 8:05", "昨天 08:05", "星期一", "星期一 08:05",
                "12月23日", "12月23日 08:05", "2025年12月23日", "2025年12月23日 晚上8:05",
                "Yesterday 8:05 PM", "Monday", "Monday 20:05", "Dec 23", "Dec 23, 2025",
                "Nov 14, 2023, 8:05 PM", "2026/12/23 08:05", "12:00 AM", "12:00 PM",
                "Yesterday\u00a08:05\u202fPM", "昨日 午後8:05", "昨天 下午8:05")) {
            assertEquals(expected, MessageTimeEditLogic.format(1_700_000_000_000L, MessageTimeFormatProfile(0, listOf(false, false))) { _, _ -> expected })
        }
    }

    @Test
    fun nativeFormatterFailureOrEmptyOutputHasNoFixedDateFallback() {
        assertNull(MessageTimeEditLogic.format(1_700_000_000_000L, MessageTimeFormatProfile(0, listOf(false, false))) { _, _ -> null })
        assertNull(MessageTimeEditLogic.format(1_700_000_000_000L, MessageTimeFormatProfile(0, listOf(false, false))) { _, _ -> "" })
        assertNull(MessageTimeEditLogic.format(1_700_000_000_000L, MessageTimeFormatProfile(0, listOf(false, false))) { _, _ -> "  " })
        assertNull(MessageTimeEditLogic.format(1_700_000_000_000L, MessageTimeFormatProfile(0, listOf(false, false))) { _, _ -> error("host unavailable") })
    }

    @Test
    fun everyCapturedNativeFlagCombinationIsRetainedInsteadOfForcingChatFlags() {
        val profiles = listOf(MessageTimeFormatProfile(0, listOf(false, false)),
                MessageTimeFormatProfile(0, listOf(true, false)),
                MessageTimeFormatProfile(0, listOf(false, true)),
                MessageTimeFormatProfile(0, listOf(true, true)),
                MessageTimeFormatProfile(1, emptyList()), MessageTimeFormatProfile(2, listOf(true)))
        for (expected in profiles) {
            val call = MessageTimeFormatCall(1_700_000_000_000L, "native-result", expected)
            val selected = MessageTimeEditLogic.capturedCall(call.originalMillis, call.nativeText, listOf(call))
            assertSame(call, selected)
            val rendered = StringBuilder("host-result")
            assertSame(rendered, MessageTimeEditLogic.format(1_800_000_000_000L, selected!!.profile) { millis, profile ->
                assertEquals(1_800_000_000_000L, millis)
                assertEquals(expected, profile)
                rendered
            })
        }
    }

    @Test
    fun capturedCallRequiresExactOriginalTimeAndNativeText() {
        val call = MessageTimeFormatCall(1_700_000_000_123L, "星期一\u00a008:05 ",
                MessageTimeFormatProfile(0, listOf(false, true)))
        assertSame(call, MessageTimeEditLogic.capturedCall(call.originalMillis, call.nativeText, listOf(call)))
        assertNull(MessageTimeEditLogic.capturedCall(call.originalMillis + 1, call.nativeText, listOf(call)))
        assertNull(MessageTimeEditLogic.capturedCall(call.originalMillis / 1000L * 1000L, call.nativeText, listOf(call)))
        assertNull(MessageTimeEditLogic.capturedCall(call.originalMillis, "星期一 08:05", listOf(call)))
        assertNull(MessageTimeEditLogic.capturedCall(call.originalMillis, "08:05", listOf(call)))
        assertNull(MessageTimeEditLogic.capturedCall(call.originalMillis, call.nativeText, emptyList()))
    }

    @Test
    fun outerNativeEntryWinsOverNestedFormatterCalls() {
        val outer = MessageTimeFormatCall(1_700_000_000_000L, "08:05",
                MessageTimeFormatProfile(0, listOf(false, true)), depth = 0)
        val inner = outer.copy(profile = MessageTimeFormatProfile(1, emptyList()), depth = 1)
        assertSame(outer, MessageTimeEditLogic.capturedCall(outer.originalMillis, outer.nativeText,
                listOf(inner, outer, inner.copy())))
        assertSame(outer, MessageTimeEditLogic.capturedCall(outer.originalMillis, outer.nativeText,
                listOf(outer, outer.copy())))
    }

    @Test
    fun ambiguousNativeEntryFlagsOrContextAreNeverGuessedFromIdenticalText() {
        val call = MessageTimeFormatCall(1_700_000_000_000L, "08:05",
                MessageTimeFormatProfile(0, listOf(false, false)))
        for (conflicting in listOf(
                call.copy(profile = MessageTimeFormatProfile(0, listOf(false, true))),
                call.copy(profile = MessageTimeFormatProfile(1, emptyList())),
                call.copy(contextIndex = 1))) {
            assertNull(MessageTimeEditLogic.capturedCall(call.originalMillis, call.nativeText,
                    listOf(call, conflicting)))
        }
        assertNull(MessageTimeEditLogic.capturedCall(0L, call.nativeText, listOf(call)))
        assertNull(MessageTimeEditLogic.capturedCall(call.originalMillis, " ", listOf(call)))
    }

    @Test
    fun dateAndClockBoundariesAreDelegatedAsExactMillisecondsForEveryCapturedProfile() {
        val zone = java.time.ZoneId.of("Asia/Shanghai")
        val boundaries = listOf("2025-12-31T23:59:59.999", "2026-01-01T00:00:00",
                "2026-02-28T23:59:59.999", "2026-03-01T00:00:00", "2026-12-20T23:59:59.999",
                "2026-12-21T00:00:00", "2026-12-22T23:59:59.999", "2026-12-23T00:00:00",
                "2026-12-23T11:59:59.999", "2026-12-23T12:00:00", "2027-01-01T00:00:00")
                .map { java.time.LocalDateTime.parse(it).atZone(zone).toInstant().toEpochMilli() }
        val profiles = listOf(MessageTimeFormatProfile(0, listOf(false, false)),
                MessageTimeFormatProfile(0, listOf(true, false)),
                MessageTimeFormatProfile(0, listOf(false, true)),
                MessageTimeFormatProfile(0, listOf(true, true)),
                MessageTimeFormatProfile(1, emptyList()), MessageTimeFormatProfile(2, listOf(true)))
        for (profile in profiles) {
            for (boundary in boundaries) {
                var calls = 0
                val expected = StringBuilder("native-result")
                assertSame(expected, MessageTimeEditLogic.format(boundary, profile) { millis, selected ->
                    calls++
                    assertEquals(boundary, millis)
                    assertEquals(profile, selected)
                    expected
                })
                assertEquals(1, calls)
            }
        }
    }

    @Test
    fun originalOverrideSecondEditAndRestoreKeepTheCapturedStyleAndFirstNativePresentation() {
        val originalMillis = 1_700_000_000_123L
        val firstMillis = 1_800_000_000_456L
        val secondMillis = 1_900_000_000_789L
        val original = StringBuilder("星期一\u00a008:05")
        val first = StringBuilder("昨天 晚上8:05")
        val second = StringBuilder("2027年1月1日 上午12:05")
        val profile = MessageTimeFormatProfile(1, emptyList())
        val call = MessageTimeFormatCall(originalMillis, original.toString(), profile)
        val selected = MessageTimeEditLogic.capturedCall(originalMillis, original, listOf(call))!!
        val state = MessageTimeRenderState(original, 4)
        val outputs = mapOf(originalMillis to original, firstMillis to first, secondMillis to second)
        val requests = ArrayList<Long>()
        val native: (Long, MessageTimeFormatProfile) -> CharSequence? = { millis, capturedProfile ->
            assertEquals(profile, capturedProfile)
            requests.add(millis)
            outputs[millis]
        }
        assertSame(original, MessageTimeEditLogic.format(originalMillis, selected.profile, native))
        state.render(MessageTimeEditLogic.format(firstMillis, selected.profile, native)!!, 0)
        assertNull(MessageTimeEditLogic.capturedCall(originalMillis, first, listOf(call)))
        state.render(MessageTimeEditLogic.format(secondMillis, selected.profile, native)!!, 0)
        assertTrue(state.owns(second))
        assertFalse(state.owns(first))
        val restored = state.restore(second, 0)
        assertSame(original, restored.text)
        assertEquals(4, restored.visibility)
        assertEquals(listOf(originalMillis, firstMillis, secondMillis), requests)
    }

    @Test
    fun avatarTimeUsesOnlyEnabledMatchingAccountMessageOverrideAndRestoresImmediately() {
        val info = ChatBinding.TimeInfo(1_700_000_000L, 1, "wxid_test", 7L)
        val entry = MessageTimeOverride("wxid_me", info.msgId, "p2:00", info.talker!!, info.createTimeSeconds, 1_800_000_000_123L)
        assertEquals(1_800_000_000L, MessageTimeEditLogic.effectiveSeconds(info, "wxid_me", entry, true))
        val secondEdit = entry.copy(overrideMillis = 1_900_000_000_456L)
        assertEquals(1_900_000_000L, MessageTimeEditLogic.effectiveSeconds(info, "wxid_me", secondEdit, true))
        assertEquals(info.createTimeSeconds, MessageTimeEditLogic.effectiveSeconds(info, "wxid_me", secondEdit, false))
        assertEquals(info.createTimeSeconds, MessageTimeEditLogic.effectiveSeconds(info, "wxid_me", null, true))
        assertEquals(info.createTimeSeconds, MessageTimeEditLogic.effectiveSeconds(info, "wxid_other", entry, true))
        assertEquals(info.createTimeSeconds, MessageTimeEditLogic.effectiveSeconds(info, "", entry, true))
        for (invalid in listOf(entry.copy(msgId = 8L), entry.copy(talker = "wxid_other"),
                entry.copy(createTimeSeconds = info.createTimeSeconds + 1L), entry.copy(overrideMillis = 0L))) {
            assertEquals(info.createTimeSeconds, MessageTimeEditLogic.effectiveSeconds(info, "wxid_me", invalid, true))
        }
    }

    @Test
    fun invalidTimeNeverCallsNativeFormatter() {
        var calls = 0
        for (millis in listOf(0L, -1L, Long.MIN_VALUE)) {
            assertNull(MessageTimeEditLogic.format(millis, MessageTimeFormatProfile(0, listOf(false, false))) { _, _ ->
                calls++
                "unexpected"
            })
        }
        assertEquals(0, calls)
    }
}
