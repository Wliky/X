package com.x.feature.wechat

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RealNameTailSchedulerTest {

    @Test
    fun `sameSenderAcrossGroupsQueriesOnceAndSharesCache`() {
        val harness = Harness()
        harness.scheduler.onMessage("group1@chatroom", "wx_alice")
        harness.dispatcher.runCurrent()
        assertEquals(listOf("wx_alice" to "group1@chatroom"), harness.requests)

        harness.scheduler.onMessage("group2@chatroom", "wx_alice")
        harness.dispatcher.runCurrent()
        assertEquals(1, harness.requests.size)

        harness.respond(0, "张三")
        assertEquals("*三", harness.cache.getString("wx_alice", null))
        assertEquals(listOf("wx_alice"), harness.saved)

        harness.scheduler.onMessage("group2@chatroom", "wx_alice")
        harness.dispatcher.runCurrent()
        assertEquals(1, harness.requests.size)
        assertEquals(1, harness.saved.size)
        harness.destroy()
    }

    @Test
    fun `missCooldownPersistsFor24HoursAcrossRestart`() {
        val clock = FakeClock()
        val state = TestPrefs()
        val first = Harness(clock = clock, state = state)
        first.scheduler.onMessage("group@chatroom", "wx_bob")
        first.dispatcher.runCurrent()
        assertEquals(1, first.requests.size)
        first.respond(0, null)
        assertNull(first.cache.getString("wx_bob", null))
        assertTrue(state.getLong("wx_bob", 0L) > clock.wall)
        first.destroy()

        val second = Harness(clock = clock, state = state)
        second.scheduler.onMessage("other@chatroom", "wx_bob")
        second.dispatcher.runCurrent()
        assertEquals(0, second.requests.size)

        second.advance(24L * 60 * 60 * 1000)
        second.scheduler.onMessage("other@chatroom", "wx_bob")
        second.dispatcher.runCurrent()
        assertEquals(1, second.requests.size)
        assertFalse(state.contains("wx_bob"))
        second.destroy()
    }

    @Test
    fun `startFailureKeepsRetryThenFallsBackToSixtySecondCooldown`() {
        val harness = Harness()
        harness.start = false
        harness.scheduler.onMessage("group@chatroom", "wx_carol")
        harness.dispatcher.runCurrent()
        assertEquals(1, harness.requests.size)
        assertFalse(harness.state.contains("wx_carol"))
        assertNull(harness.cache.getString("wx_carol", null))

        harness.advance(15_000)
        assertEquals(2, harness.requests.size)

        harness.scheduler.onMessage("group@chatroom", "wx_carol")
        harness.advance(1_000)
        assertEquals(2, harness.requests.size)

        harness.advance(60_000)
        harness.scheduler.onMessage("group@chatroom", "wx_carol")
        harness.dispatcher.runCurrent()
        assertEquals(3, harness.requests.size)
        harness.destroy()
    }

    @Test
    fun `singleInFlightAndQueueLimitTwelve`() {
        val harness = Harness()
        for (index in 0..12) harness.scheduler.onMessage("group@chatroom", "wx_$index")
        harness.dispatcher.runCurrent()
        assertEquals(1, harness.requests.size)
        assertEquals("wx_0" to "group@chatroom", harness.requests[0])

        harness.scheduler.onMessage("group@chatroom", "wx_12")
        harness.dispatcher.runCurrent()
        assertEquals(1, harness.requests.size)

        harness.respond(0, "张三")
        assertEquals("wx_1" to "group@chatroom", harness.requests[1])
        assertEquals(2, harness.requests.size)
        harness.destroy()
    }

    private class Harness(
            val clock: FakeClock = FakeClock(),
            val cache: TestPrefs = TestPrefs(),
            val state: TestPrefs = TestPrefs()
    ) {
        val dispatcher = FakeDispatcher(clock)
        val requests = ArrayList<Pair<String, String>>()
        val callbacks = ArrayList<(String?) -> Unit>()
        val saved = ArrayList<String>()
        var enabled = true
        var start = true

        val scheduler = RealNameTailScheduler(
                query = { wxid, room, onResult ->
                    requests.add(wxid to room)
                    if (start) {
                        callbacks.add(onResult)
                        true
                    } else {
                        false
                    }
                },
                cache = cache,
                selfWxid = { "self" },
                enabled = { enabled },
                onSaved = { saved.add(it) },
                state = state,
                dispatcher = dispatcher,
                elapsed = { clock.elapsed },
                wallClock = { clock.wall }
        )

        fun advance(millis: Long) {
            clock.elapsed += millis
            clock.wall += millis
            dispatcher.runCurrent()
        }

        fun respond(index: Int, name: String?) {
            callbacks[index](name)
            dispatcher.runCurrent()
        }

        fun destroy() {
            scheduler.destroy()
        }
    }

    private class FakeClock(
            var elapsed: Long = 0L,
            var wall: Long = 1_000_000_000L
    )

    private class FakeDispatcher(private val clock: FakeClock) : RealNameTailDispatcher {
        private data class Task(val at: Long, val sequence: Long, val block: () -> Unit)

        private val tasks = ArrayList<Task>()
        private var sequence = 0L

        override fun post(block: () -> Unit) = postDelayed(0L, block)

        override fun postDelayed(delayMillis: Long, block: () -> Unit) {
            tasks.add(Task(clock.elapsed + delayMillis, sequence++, block))
        }

        override fun cancelAll() {
            tasks.clear()
        }

        fun runCurrent() {
            var guard = 0
            while (guard++ < 10_000) {
                tasks.sortWith(compareBy<Task> { it.at }.thenBy { it.sequence })
                val task = tasks.firstOrNull()?.takeIf { it.at <= clock.elapsed } ?: return
                tasks.removeAt(0)
                task.block()
            }
            throw IllegalStateException("dispatcher did not settle")
        }
    }

    private class TestPrefs : SharedPreferences {
        private val values = LinkedHashMap<String, Any>()

        override fun getAll(): MutableMap<String, *> = synchronized(values) { LinkedHashMap(values) }

        override fun getString(key: String?, defValue: String?): String? =
                synchronized(values) { key?.let { values[it] as? String } } ?: defValue

        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
                synchronized(values) {
                    @Suppress("UNCHECKED_CAST")
                    (key?.let { values[it] as? Set<String> }?.toMutableSet())
                } ?: defValues

        override fun getInt(key: String?, defValue: Int): Int =
                synchronized(values) { key?.let { values[it] as? Int } } ?: defValue

        override fun getLong(key: String?, defValue: Long): Long =
                synchronized(values) { key?.let { values[it] as? Long } } ?: defValue

        override fun getFloat(key: String?, defValue: Float): Float =
                synchronized(values) { key?.let { values[it] as? Float } } ?: defValue

        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
                synchronized(values) { key?.let { values[it] as? Boolean } } ?: defValue

        override fun contains(key: String?): Boolean = synchronized(values) { key != null && values.containsKey(key) }

        override fun edit(): SharedPreferences.Editor = Editor()

        override fun registerOnSharedPreferenceChangeListener(
                listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(
                listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) = Unit

        private inner class Editor : SharedPreferences.Editor {
            private val changes = LinkedHashMap<String, Any?>()
            private var clear = false

            override fun putString(key: String?, value: String?) = put(key, value)
            override fun putStringSet(key: String?, values: MutableSet<String>?) = put(key, values?.toSet())
            override fun putInt(key: String?, value: Int) = put(key, value)
            override fun putLong(key: String?, value: Long) = put(key, value)
            override fun putFloat(key: String?, value: Float) = put(key, value)
            override fun putBoolean(key: String?, value: Boolean) = put(key, value)
            override fun remove(key: String?) = put(key, null)

            override fun clear(): SharedPreferences.Editor {
                clear = true
                changes.clear()
                return this
            }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                synchronized(values) {
                    if (clear) values.clear()
                    for ((key, value) in changes) {
                        if (value == null) values.remove(key) else values[key] = value
                    }
                }
            }

            private fun put(key: String?, value: Any?): SharedPreferences.Editor {
                if (key != null) changes[key] = value
                return this
            }
        }
    }
}
