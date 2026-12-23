package com.x.feature.wechat

import android.content.ContextWrapper
import com.x.data.MessageTimeOverride
import org.junit.Assert.*
import org.junit.Test

class MessageTimeRebindTest {
    private fun info(millis: Long = 1_700_000_000_123L) = ChatBinding.MessageInfo(
            millis / 1000L, 1, 0, "friend", "content", null, 7L, Any(), createTimeMillis = millis)

    private val identity = MessageTimeRowIdentity.of("self", 1L, info())!!
    private val profile = MessageTimeFormatProfile(1, emptyList())

    @Test fun sameMessageRebindWithoutFormatterKeepsWholeNativeFormatAndHostVisibility() {
        val original = "星期一\u00a008:05"
        var snapshot = MessageTimeNativeSnapshot.afterBind<MessageTimeFormatProfile>(null,
                identity, original, profile, false)!!
        var state = MessageTimeRenderState(original, 0)
        var displayed: CharSequence = "昨天 晚上8:05"
        state.render(displayed, 0)
        repeat(3) {
            val beforeBind = state.restore(displayed, 0)
            assertEquals(original, beforeBind.text)
            snapshot = MessageTimeNativeSnapshot.afterBind(snapshot, identity,
                    beforeBind.text, null, true)!!
            assertSame(profile, snapshot.formatBinding)
            val hostVisibility = if (it == 0) 8 else 0
            state = MessageTimeRenderState(beforeBind.text, hostVisibility)
            if (hostVisibility == 0) {
                displayed = MessageTimeEditLogic.format(1_800_000_000_456L, snapshot.formatBinding) { millis, mode ->
                    assertEquals(1_800_000_000_456L, millis)
                    assertEquals(profile, mode)
                    "今天 上午8:05"
                }!!
                state.render(displayed, hostVisibility)
                assertEquals("今天 上午8:05", displayed)
            } else displayed = beforeBind.text
        }
        assertEquals(original, state.restore(displayed, 0).text)
    }

    @Test fun cachedFormatNeverCrossesAccountGenerationMessageTalkerOrExactMillisecondIdentity() {
        val snapshot = MessageTimeNativeSnapshot(identity, "08:05", profile)
        for (other in listOf(identity.copy(account = "other"), identity.copy(generation = 2L),
                identity.copy(msgId = 8L), identity.copy(talker = "other"),
                identity.copy(originalMillis = identity.originalMillis + 1L))) {
            assertNull(MessageTimeNativeSnapshot.afterBind(snapshot, other, "08:05", null, true))
        }
        assertNull(MessageTimeNativeSnapshot.afterBind(snapshot, null, "08:05", null, true))
    }

    @Test fun togglingTimeFormatDropsOldShortFormatSnapshotAfterRestoringLiveText() {
        val shortProfile = MessageTimeFormatProfile(0, listOf(false, false))
        val detailProfile = MessageTimeFormatProfile(1, listOf(true))
        val shortText = "12:30"
        val detailText = "12月23日 周三 12:30"
        val shortSnapshot = MessageTimeNativeSnapshot(identity, shortText, shortProfile)
        assertNull(MessageTimeNativeSnapshot.afterBind(shortSnapshot, identity, detailText, null, true))
        val rebound = MessageTimeNativeSnapshot.afterBind(shortSnapshot, identity, detailText, detailProfile, false)!!
        assertEquals(detailText, rebound.nativeText)
        assertSame(detailProfile, rebound.formatBinding)
        assertNull(MessageTimeNativeSnapshot.afterBind(shortSnapshot, identity, shortText, null, false))

        val state = MessageTimeRenderState(shortText, 0)
        state.render("09:45", 0)
        assertEquals(shortText, state.restore("09:45", 0).text)
        val detailState = MessageTimeRenderState(detailText, 0)
        detailState.render("09:45", 0)
        assertEquals(detailText, detailState.restore("09:45", 0).text)
    }

    @Test fun nativeShortAndDetailFormatsUseIndependentOverrideKeys() {
        val context = ContextWrapper(null)
        val shortKey = MessageTimeNativeFormat.Binding(
                MessageTimeFormatProfile(2, listOf(false, false)), context).formatKey
        val flaggedKey = MessageTimeNativeFormat.Binding(
                MessageTimeFormatProfile(2, listOf(false, true)), context).formatKey
        val detailKey = MessageTimeNativeFormat.Binding(MessageTimeDetailFormat, context).formatKey
        assertEquals(3, setOf(shortKey, flaggedKey, detailKey).size)
        val shortEntry = MessageTimeOverride("self", 7L, shortKey, "friend", 1_700_000_000L, 1_800_000_000_000L)
        val detailEntry = shortEntry.copy(format = detailKey, overrideMillis = 1_900_000_000_000L)
        assertNotEquals(shortEntry.key, detailEntry.key)
        assertNotEquals(shortKey, detailKey)
    }

    @Test fun changedNativeTextWhitespaceOrDateLabelInvalidatesPreviousFormat() {
        val snapshot = MessageTimeNativeSnapshot(identity, "星期一\u00a008:05", profile)
        for (text in listOf("星期一 08:05", "星期一\u00a008:05 ", "昨天", "", "08:05")) {
            assertNull(MessageTimeNativeSnapshot.afterBind(snapshot, identity, text, null, true))
        }
    }

    @Test fun failedAmbiguousOrMissingCaptureCannotReuseEvenAnOtherwiseIdenticalSnapshot() {
        val snapshot = MessageTimeNativeSnapshot(identity, "08:05", profile)
        assertNull(MessageTimeNativeSnapshot.afterBind(snapshot, identity, "08:05", null, false))
        assertNull(MessageTimeNativeSnapshot.afterBind<MessageTimeFormatProfile>(null,
                identity, "08:05", null, true))
    }

    @Test fun newCaptureReplacesOldEntryAndFlagsEvenWhenNativeTextIsIdentical() {
        val old = MessageTimeNativeSnapshot(identity, "08:05", profile)
        val fresh = MessageTimeFormatProfile(0, listOf(true, false))
        val rebound = MessageTimeNativeSnapshot.afterBind(old, identity, "08:05", fresh, false)!!
        assertNotSame(old, rebound)
        assertSame(fresh, rebound.formatBinding)
        assertNull(MessageTimeNativeSnapshot.afterBind(old, null, "08:05", fresh, false))
    }

    @Test fun savedOverrideUsesOnlyMatchingSnapshotAndNativeTextInCurrentGeneration() {
        val snapshot = MessageTimeNativeSnapshot(identity, "昨天", profile)
        val entry = MessageTimeOverride("self", 7L, "detail", "friend", identity.originalMillis / 1000L, 1_800_000_000_000L)
        assertTrue(snapshot.matches(entry, 1L, "昨天"))
        assertFalse(snapshot.matches(entry, 2L, "昨天"))
        assertFalse(snapshot.matches(entry, 1L, "今天"))
        for (other in listOf(entry.copy(account = "other"), entry.copy(msgId = 8L),
                entry.copy(talker = "other"), entry.copy(createTimeSeconds = entry.createTimeSeconds + 1L),
                entry.copy(overrideMillis = 0L))) {
            assertFalse(snapshot.matches(other, 1L, "昨天"))
        }
    }

    @Test fun unknownAccountOrInconsistentOriginalTimeCannotCreateRowIdentity() {
        assertNull(MessageTimeRowIdentity.of("", 1L, info()))
        assertNull(MessageTimeRowIdentity.of(" ", 1L, info()))
        assertNull(MessageTimeRowIdentity.of("self", 1L, info().copy(msgId = 0L)))
        assertNull(MessageTimeRowIdentity.of("self", 1L, info().copy(createTimeMillis = 0L)))
        assertNull(MessageTimeRowIdentity.of("self", 1L, info().copy(createTimeMillis = identity.originalMillis + 1000L)))
    }

    @Test fun restoreRemainsAccessibleWhenNativeFormattingIsUnavailableButNewEditsDoNot() {
        assertTrue(MessageTimeEditLogic.canOpenEditor(null, false))
        assertTrue(MessageTimeEditLogic.canOpenEditor(null, true))
        for (reason in listOf("未捕获格式", "时间条隐藏", "格式化器不可用")) {
            assertTrue(MessageTimeEditLogic.canOpenEditor(reason, true))
            assertFalse(MessageTimeEditLogic.canOpenEditor(reason, false))
        }
    }
}
