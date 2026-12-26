package com.x.diagnostics

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class XDiagnosticsCounterTest {

    @Test
    fun counterWritesAreCoalescedOffTheCallerThread() {
        val preferences = MemoryPreferences()
        val id = "counter_coalesce"
        XDiagnostics.reset(preferences)
        XDiagnostics.bind(preferences)
        XDiagnostics.setEnabled(preferences, id, true)
        val caller = Thread.currentThread()

        XDiagnostics.hit(preferences, id)
        assertTrue(XDiagnostics.awaitCounterWritesForTest())
        val firstFlushCount = preferences.applyCount
        assertNotSame(caller, preferences.lastApplyThread)

        repeat(48) { XDiagnostics.hit(id) }
        assertTrue(XDiagnostics.awaitCounterWritesForTest())
        assertEquals(firstFlushCount, preferences.applyCount)

        XDiagnostics.hit(id)
        assertTrue(XDiagnostics.awaitCounterWritesForTest())
        assertEquals(50L, preferences.getLong(XDiagnostics.hitsKey(id), 0L))
    }

    @Test
    fun pendingHitDoesNotReplaceDisabledState() {
        val preferences = MemoryPreferences()
        val id = "counter_disabled"
        XDiagnostics.reset(preferences)
        XDiagnostics.bind(preferences)
        XDiagnostics.setEnabled(preferences, id, true)

        XDiagnostics.hit(preferences, id)
        XDiagnostics.setEnabled(preferences, id, false)
        assertTrue(XDiagnostics.awaitCounterWritesForTest())

        assertEquals(HealthState.DISABLED.name, preferences.getString(XDiagnostics.stateKey(id), null))
    }

    @Test
    fun resetInvalidatesQueuedCounterWrites() {
        val preferences = MemoryPreferences()
        val id = "counter_reset"
        XDiagnostics.reset(preferences)
        XDiagnostics.bind(preferences)

        XDiagnostics.hit(preferences, id)
        XDiagnostics.reset(preferences)
        assertTrue(XDiagnostics.awaitCounterWritesForTest())

        assertFalse(preferences.contains(XDiagnostics.hitsKey(id)))
        assertFalse(preferences.contains(XDiagnostics.stateKey(id)))
    }

    @Test
    fun slowStorageDoesNotHoldTheCounterLock() {
        val preferences = MemoryPreferences()
        XDiagnostics.reset(preferences)
        XDiagnostics.bind(preferences)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val counted = CountDownLatch(1)
        preferences.beforeApply = {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }
        XDiagnostics.hit("slow_storage_first")
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            Thread {
                XDiagnostics.hit("slow_storage_second")
                counted.countDown()
            }.start()
            assertTrue("Counter call waited for storage", counted.await(2, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            preferences.beforeApply = null
            assertTrue(XDiagnostics.awaitCounterWritesForTest())
        }
    }

    @Test
    fun serviceFailureCountsWithoutTurningTheFeatureIntoError() {
        val preferences = MemoryPreferences()
        val id = "counter_service_failure"
        XDiagnostics.reset(preferences)
        XDiagnostics.bind(preferences)
        XDiagnostics.setEnabled(preferences, id, true)
        XDiagnostics.hit(id)
        assertTrue(XDiagnostics.awaitCounterWritesForTest())
        assertEquals(HealthState.TRIGGERED.name, preferences.getString(XDiagnostics.stateKey(id), null))

        XDiagnostics.serviceFailure(id)
        assertTrue(XDiagnostics.awaitCounterWritesForTest())

        assertEquals(1L, preferences.getLong(XDiagnostics.failuresKey(id), 0L))
        assertEquals(HealthState.TRIGGERED.name, preferences.getString(XDiagnostics.stateKey(id), null))
    }

    @Test
    fun `successfulHitClearsRuntimeErrorState`() {
        val preferences = MemoryPreferences()
        val id = "counter_runtime_recover"
        XDiagnostics.reset(preferences)
        XDiagnostics.bind(preferences)
        XDiagnostics.setEnabled(preferences, id, true)

        XDiagnostics.fail(id)
        assertTrue(XDiagnostics.awaitCounterWritesForTest())
        assertEquals(HealthState.ERROR.name, preferences.getString(XDiagnostics.stateKey(id), null))

        XDiagnostics.hit(id)
        assertTrue(XDiagnostics.awaitCounterWritesForTest())

        assertEquals(HealthState.TRIGGERED.name, preferences.getString(XDiagnostics.stateKey(id), null))
        assertEquals(HealthState.TRIGGERED.name, XDiagnostics.procHealth(preferences.all, id).single().state)
    }

    @Test
    fun `successfulHitKeepsInstallationErrorState`() {
        val preferences = MemoryPreferences()
        val id = "counter_install_error"
        XDiagnostics.reset(preferences)
        XDiagnostics.bind(preferences)
        XDiagnostics.recordFeatureIssue(preferences, id, "必需钩子缺失", required = true)

        XDiagnostics.hit(id)
        assertTrue(XDiagnostics.awaitCounterWritesForTest())

        assertEquals(HealthState.ERROR.name, preferences.getString(XDiagnostics.stateKey(id), null))
        assertEquals("必需钩子缺失", preferences.getString(XDiagnostics.errorKey(id), null))
        assertEquals(HealthState.ERROR.name, XDiagnostics.procHealth(preferences.all, id).single().state)
    }

    @Test
    fun aBatchPreservesBothCounterKindsAndTheErrorState() {
        val preferences = MemoryPreferences()
        val id = "counter_mixed_batch"
        XDiagnostics.reset(preferences)
        XDiagnostics.bind(preferences)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        preferences.beforeApply = {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }
        XDiagnostics.hit("counter_batch_gate")
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            XDiagnostics.fail(id)
            XDiagnostics.hit(id)
        } finally {
            release.countDown()
            preferences.beforeApply = null
            assertTrue(XDiagnostics.awaitCounterWritesForTest())
        }
        val process = XDiagnostics.procHealth(preferences.all, id).single()
        assertEquals(1L, process.hits)
        assertEquals(1L, process.failures)
        assertEquals(HealthState.ERROR.name, process.state)
        assertEquals(HealthState.ERROR.name, preferences.getString(XDiagnostics.stateKey(id), null))
    }
}

internal class MemoryPreferences : SharedPreferences {

    private val values = LinkedHashMap<String, Any>()
    @Volatile var applyCount: Int = 0
        private set
    @Volatile var lastApplyThread: Thread? = null
        private set
    @Volatile var beforeApply: (() -> Unit)? = null

    override fun getAll(): MutableMap<String, *> = synchronized(values) { HashMap(values) }
    override fun getString(key: String?, defValue: String?): String? = read(key) as? String ?: defValue
    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (read(key) as? Set<*>)?.filterIsInstance<String>()?.toMutableSet() ?: defValues
    override fun getInt(key: String?, defValue: Int): Int = read(key) as? Int ?: defValue
    override fun getLong(key: String?, defValue: Long): Long = read(key) as? Long ?: defValue
    override fun getFloat(key: String?, defValue: Float): Float = read(key) as? Float ?: defValue
    override fun getBoolean(key: String?, defValue: Boolean): Boolean = read(key) as? Boolean ?: defValue
    override fun contains(key: String?): Boolean = synchronized(values) { key != null && values.containsKey(key) }
    override fun edit(): SharedPreferences.Editor = MemoryEditor()
    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

    private fun read(key: String?): Any? = synchronized(values) { key?.let(values::get) }

    private inner class MemoryEditor : SharedPreferences.Editor {
        private val changes = LinkedHashMap<String, Any?>()
        private var clear = false

        override fun putString(key: String?, value: String?): SharedPreferences.Editor = put(key, value)
        override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor =
                put(key, values?.toSet())
        override fun putInt(key: String?, value: Int): SharedPreferences.Editor = put(key, value)
        override fun putLong(key: String?, value: Long): SharedPreferences.Editor = put(key, value)
        override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = put(key, value)
        override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = put(key, value)
        override fun remove(key: String?): SharedPreferences.Editor = put(key, null)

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
            beforeApply?.invoke()
            synchronized(values) {
                if (clear) values.clear()
                for ((key, value) in changes) {
                    if (value == null) values.remove(key) else values[key] = value
                }
            }
            lastApplyThread = Thread.currentThread()
            applyCount++
        }

        private fun put(key: String?, value: Any?): SharedPreferences.Editor {
            if (key != null) changes[key] = value
            return this
        }
    }
}
