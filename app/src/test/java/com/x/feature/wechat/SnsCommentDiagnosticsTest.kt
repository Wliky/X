package com.x.feature.wechat

import com.x.diagnostics.MemoryPreferences
import com.x.feature.wechat.SnsCommentDiagnostics.Event
import org.junit.Assert.*
import org.junit.Test

class SnsCommentDiagnosticsTest {
    private class Harness {
        var time = 0L
        val pending = LinkedHashMap<Runnable, Long>()
        val lines = ArrayList<String>()
        val diagnostics = SnsCommentDiagnostics({ time },
                { action, delay -> pending[action] = time + delay },
                { pending.remove(it); Unit }, { lines.add(it); Unit })

        fun advance(target: Long) {
            while (true) {
                val next = pending.minByOrNull { it.value } ?: break
                if (next.value > target) break
                time = next.value
                pending.remove(next.key)
                next.key.run()
            }
            time = target
        }
    }

    @Test fun aggregatesDebouncesAndClearsOnlyEmittedDeltas() {
        val h = Harness()
        h.diagnostics.record(Event.READER)
        h.advance(1_000)
        h.diagnostics.record(Event.READER, 2)
        h.diagnostics.record(Event.BIND)
        h.advance(2_999)
        assertTrue(h.lines.isEmpty())
        assertEquals(1, h.pending.size)
        h.advance(3_000)
        assertEquals(listOf("reader=3 bind=1"), h.lines)
        assertTrue(h.pending.isEmpty())
        h.diagnostics.record(Event.BIND, 2)
        h.advance(12_999)
        assertEquals(1, h.lines.size)
        h.advance(13_000)
        assertEquals(listOf("reader=3 bind=1", "bind=2"), h.lines)
        assertTrue(h.pending.isEmpty())
    }

    @Test fun continuousTrafficSettlesWithinFiveSecondsAndStillHonorsRateLimit() {
        val h = Harness()
        for (second in 0..4) {
            h.advance(second * 1_000L)
            h.diagnostics.record(Event.READER)
        }
        h.advance(5_000)
        assertEquals(listOf("reader=5"), h.lines)
        for (second in 5..14) {
            h.advance(second * 1_000L)
            h.diagnostics.record(Event.BIND)
        }
        assertEquals(1, h.lines.size)
        assertEquals(1, h.pending.size)
        h.advance(15_000)
        assertEquals(listOf("reader=5", "bind=10"), h.lines)
    }

    @Test fun concurrentRecordsUseOnePendingCallbackAndLoseNoCounts() {
        val h = Harness()
        val threads = List(8) { Thread { repeat(500) { h.diagnostics.record(Event.READER) } } }
        threads.forEach(Thread::start)
        threads.forEach(Thread::join)
        assertEquals(1, h.pending.size)
        h.advance(2_000)
        assertEquals(listOf("reader=4000"), h.lines)
    }

    @Test fun closeCancelsCallbackClearsDeltasAndRejectsInFlightAndLaterRecords() {
        val h = Harness()
        h.diagnostics.record(Event.PROJECTION_CREATED)
        val staleCallback = h.pending.keys.single()
        h.diagnostics.close()
        assertTrue(h.pending.isEmpty())
        h.diagnostics.record(Event.BIND)
        staleCallback.run()
        h.advance(20_000)
        h.diagnostics.close()
        assertTrue(h.lines.isEmpty())
        assertTrue(h.pending.isEmpty())
    }

    @Test fun originalAndRestoredAccountingRequiresNonemptyHostFormatterReturn() {
        val h = Harness()
        h.diagnostics.formatterEntered(false)
        h.diagnostics.formatterReturned(false, true)
        h.diagnostics.formatterEntered(false)
        h.diagnostics.formatterReturned(false, false)
        h.diagnostics.formatterEntered(true)
        h.diagnostics.formatterReturned(true, false)
        h.diagnostics.formatterEntered(true)
        h.diagnostics.formatterReturned(true, true)
        h.diagnostics.formatterEntered(true)
        h.diagnostics.record(Event.FORMATTER_SKIP_ACCOUNT)
        h.advance(2_000)
        assertEquals(listOf("formatter_original=2 formatter_restored=3 formatter_skip_account=1 " +
                "formatter_skip_result=2 rendered_to_formatter=1"), h.lines)
    }

    @Test fun emptyOrNegativeCountsDoNotScheduleAndSinkFailureDoesNotEscape() {
        val h = Harness()
        h.diagnostics.record(Event.READER, 0)
        h.diagnostics.record(Event.READER, -1)
        assertTrue(h.pending.isEmpty())
        var callback: Runnable? = null
        var time = 0L
        var attempts = 0
        val diagnostics = SnsCommentDiagnostics({ time }, { action, _ -> callback = action }, {},
                { attempts++; error("private sink failure") })
        diagnostics.record(Event.READER)
        time = 2_000L
        callback!!.run()
        assertEquals(1, attempts)
        diagnostics.record(Event.BIND)
        time = 12_000L
        callback!!.run()
        assertEquals(2, attempts)
        diagnostics.close()
    }

    @Test fun storeRejectsAndFailuresExposeOnlyFixedCountersNotSensitiveInputs() {
        val h = Harness()
        val owner = "wxid_PRIVATE_ACCOUNT"
        val sns = "PRIVATE_SNS_ID"
        val comment = SnsCommentOriginal("PRIVATE_COMMENT_ID", "PRIVATE_AUTHOR", "PRIVATE_TEXT",
                1L, byteArrayOf(32, 2, 56, 1))
        val prefs = MemoryPreferences()
        val store = SnsCommentStore({ prefs }, dispatch = { it() }, diagnostics = h.diagnostics)
        store.record(owner, sns, listOf(comment, comment.copy(author = owner), comment.copy(fake = true)))
        store.record(owner, sns, listOf(comment))
        store.record("", sns, listOf(comment))
        val failing = SnsCommentStore({ throw IllegalStateException("PRIVATE_EXCEPTION_MESSAGE") },
                dispatch = { it() }, diagnostics = h.diagnostics)
        assertEquals(SnsCommentStore.LoadState.LOADING, failing.archive(owner, sns).state)
        h.advance(2_000)
        val output = h.lines.joinToString("\n")
        for (secret in listOf(owner, sns, comment.id, comment.author, comment.content,
                "PRIVATE_EXCEPTION_MESSAGE", "IllegalStateException")) assertFalse(output.contains(secret))
        assertTrue(output.contains("record_added=1"))
        assertTrue(output.contains("record_unchanged=1"))
        assertTrue(output.contains("record_rejected=3"))
        assertTrue(output.contains("load_fail=1"))
        val keys = Event.values().map { it.key }.toSet()
        for (field in output.split(' ')) {
            assertTrue(field.matches(Regex("[a-z_]+=[0-9]+")))
            assertTrue(field.substringBefore('=') in keys)
        }
    }

    @Test fun saveFailureAndLateStoreCompletionCannotLogAfterClose() {
        val h = Harness()
        val prefs = MemoryPreferences()
        val failing = object : android.content.SharedPreferences by prefs {
            override fun edit(): android.content.SharedPreferences.Editor =
                    throw IllegalStateException("PRIVATE_SAVE_FAILURE")
        }
        val store = SnsCommentStore({ failing }, dispatch = { it() }, diagnostics = h.diagnostics)
        assertEquals(SnsCommentStore.LoadState.LOADED_EMPTY, store.archive("self", "100").state)
        h.advance(2_000)
        assertEquals(listOf("store_loaded_empty=2 save_fail=1"), h.lines)
        val pending = ArrayList<() -> Unit>()
        val late = SnsCommentStore({ prefs }, dispatch = { pending.add(it); Unit }, diagnostics = h.diagnostics)
        late.archive("self", "100")
        h.diagnostics.close()
        pending.single().invoke()
        h.advance(20_000)
        assertEquals(1, h.lines.size)
        assertTrue(h.pending.isEmpty())
    }
}
