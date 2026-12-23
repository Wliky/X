package com.x.feature.wechat

import android.content.SharedPreferences
import com.x.diagnostics.MemoryPreferences
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class SnsCommentStoreCleanupTest {
    private fun comment(id: Int) = requireNotNull(SnsCommentAntiRecallCore.decode(
            byteArrayOf(10, 6, 102, 114, 105, 101, 110, 100, 32, 2, 42, 1, 120, 48, 1, 56, id.toByte())))

    private fun drain(pending: MutableList<() -> Unit>) {
        while (pending.isNotEmpty()) pending.removeAt(0).invoke()
    }

    @Test fun clearInvalidatesQueuedLoadsFlushesAndDeletionEvidenceAcrossAccounts() {
        val preferences = HashMap<String, MemoryPreferences>()
        fun prefs(namespace: String) = preferences.getOrPut(namespace) { MemoryPreferences() }
        val initial = SnsCommentStore(::prefs, dispatch = { it() })
        initial.record("self", "100", listOf(comment(1)))
        initial.record("other", "200", listOf(comment(2)))
        initial.markDeleted("self", "100", "1")
        val pending = ArrayList<() -> Unit>()
        var loaded = 0
        val store = SnsCommentStore(::prefs, dispatch = { pending.add(it) }, onLoaded = { loaded++ })
        store.archive("self", "100")
        store.record("other", "200", listOf(comment(3)))
        store.markDeleted("self", "100", "9")
        assertEquals(2, pending.size)
        assertEquals(2, store.clear {
            val count = preferences.values.sumOf { pref -> pref.all.keys.count { it.startsWith("node:") } }
            preferences.values.forEach { assertTrue(it.edit().clear().commit()) }
            count
        })
        drain(pending)
        assertEquals(0, loaded)
        assertTrue(preferences.values.all { it.all.isEmpty() })
        assertFalse(store.isDeleted("self", "100", comment(1)))
        assertTrue(store.archive("self", "100").comments.isEmpty())
        assertTrue(store.archive("other", "200").comments.isEmpty())
        drain(pending)
        assertTrue(store.archived("self", "100").isEmpty())
        assertTrue(store.archived("other", "200").isEmpty())
        store.record("self", "100", listOf(comment(4)))
        drain(pending)
        val restarted = SnsCommentStore(::prefs, dispatch = { it() })
        assertEquals(listOf("i:4"), restarted.archived("self", "100").map { it.id })
        assertTrue(restarted.archived("other", "200").isEmpty())
    }

    @Test fun clearRemovesLoadedAndNeverFlushedMemoryWithoutReplayingOldJobs() {
        val prefs = MemoryPreferences()
        val pending = ArrayList<() -> Unit>()
        val store = SnsCommentStore({ prefs }, dispatch = { pending.add(it) })
        store.record("self", "100", listOf(comment(1)))
        drain(pending)
        store.record("self", "100", listOf(comment(2)))
        store.record("self", "101", listOf(comment(3)))
        assertEquals(0, store.clear { prefs.edit().clear().commit(); 0 })
        store.record("self", "100", listOf(comment(4)))
        drain(pending)
        assertEquals(listOf("i:4"), store.archived("self", "100").map { it.id })
        assertTrue(store.archived("self", "101").isEmpty())
        drain(pending)
        assertEquals(setOf("node:100:i:4"), prefs.all.keys.filter { it.startsWith("node:") }.toSet())
    }

    @Test fun clearRemovesDeletionOnlyStorageAndUnflushedMemoryWithZeroOriginalCount() {
        val preferences = HashMap<String, MemoryPreferences>()
        fun prefs(namespace: String) = preferences.getOrPut(namespace) { MemoryPreferences() }
        SnsCommentStore(::prefs, dispatch = { it() }).markDeleted("self", "100", "1")
        val pending = ArrayList<() -> Unit>()
        val store = SnsCommentStore(::prefs, dispatch = { pending.add(it) })
        store.archive("self", "100")
        drain(pending)
        assertTrue(store.isDeleted("self", "100", comment(1)))
        store.record("other", "200", listOf(comment(2)))
        store.markDeleted("other", "200", "3")
        assertTrue(pending.isNotEmpty())
        assertTrue(preferences.values.any { it.all.keys.any { key -> key.startsWith("deleted:") } })
        assertTrue(preferences.values.all { it.all.keys.none { key -> key.startsWith("node:") } })

        assertEquals(0, store.clear {
            val count = preferences.values.sumOf { pref -> pref.all.keys.count { it.startsWith("node:") } }
            preferences.values.forEach { assertTrue(it.edit().clear().commit()) }
            count
        })
        drain(pending)
        assertTrue(preferences.values.all { it.all.isEmpty() })
        assertFalse(store.isDeleted("self", "100", comment(1)))
        assertFalse(store.isDeleted("other", "200", comment(3)))
        assertTrue(store.archived("other", "200").isEmpty())
        drain(pending)
        store.record("self", "100", listOf(comment(1)))
        store.record("other", "200", listOf(comment(3)))
        drain(pending)
        val restarted = SnsCommentStore(::prefs, dispatch = { it() })
        assertEquals(listOf("i:1"), restarted.archived("self", "100").map { it.id })
        assertEquals(listOf("i:3"), restarted.archived("other", "200").map { it.id })
    }

    @Test fun clearFailureKeepsMemoryAndQueuedPersistenceAvailableForRetry() {
        val prefs = MemoryPreferences()
        val pending = ArrayList<() -> Unit>()
        val store = SnsCommentStore({ prefs }, dispatch = { pending.add(it) })
        store.record("self", "100", listOf(comment(1)))
        store.markDeleted("self", "100", "1")
        assertTrue(runCatching { store.clear { error("storage unavailable") } }.isFailure)
        assertEquals(listOf("i:1"), store.archived("self", "100").map { it.id })
        assertTrue(store.isDeleted("self", "100", comment(1)))
        drain(pending)
        val restarted = SnsCommentStore({ prefs }, dispatch = { it() })
        assertEquals(listOf("i:1"), restarted.archived("self", "100").map { it.id })
        assertTrue(restarted.isDeleted("self", "100", comment(1)))
    }

    @Test fun clearWaitsForInFlightLoadThenDeletesItsMergedState() {
        raceWithClear(blockLoad = true)
    }

    @Test fun clearWaitsForInFlightCommitAndCannotBeUndoneByItsSnapshot() {
        raceWithClear(blockLoad = false)
    }

    private fun raceWithClear(blockLoad: Boolean) {
        val saved = MemoryPreferences()
        SnsCommentStore({ saved }, dispatch = { it() }).record("self", "100", listOf(comment(1)))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val clearStarted = CountDownLatch(1)
        val cleared = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val prefs = object : SharedPreferences by saved {
            override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? {
                val value = saved.getStringSet(key, defValues)
                if (blockLoad && key == "seen:100") {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
                return value
            }
            override fun edit(): SharedPreferences.Editor {
                val editor = saved.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun commit(): Boolean {
                        if (!blockLoad) {
                            entered.countDown()
                            check(release.await(5, TimeUnit.SECONDS))
                        }
                        return editor.commit()
                    }
                }
            }
        }
        val pending = ArrayList<() -> Unit>()
        val store = SnsCommentStore({ prefs }, dispatch = { pending.add(it) },
                onFailure = { failure.set(it) })
        store.record("self", "100", listOf(comment(2)))
        val load = thread(name = "comment-test-load") {
            try { pending.removeAt(0).invoke() } catch (error: Throwable) { failure.set(error) }
        }
        var clear: Thread? = null
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            clear = thread(name = "comment-test-clear") {
                try {
                    clearStarted.countDown()
                    store.clear { assertTrue(saved.edit().clear().commit()); 2 }
                } catch (error: Throwable) {
                    failure.set(error)
                } finally {
                    cleared.countDown()
                }
            }
            assertTrue(clearStarted.await(5, TimeUnit.SECONDS))
            assertFalse(cleared.await(100, TimeUnit.MILLISECONDS))
        } finally {
            release.countDown()
            load.join(5_000)
            clear?.join(5_000)
        }
        assertFalse(load.isAlive)
        assertFalse(clear.isAlive)
        assertNull(failure.get())
        assertEquals(0L, cleared.count)
        drain(pending)
        assertTrue(saved.all.isEmpty())
        assertTrue(store.archived("self", "100").isEmpty())
        drain(pending)
        assertTrue(store.archived("self", "100").isEmpty())
    }
}
