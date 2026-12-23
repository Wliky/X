package com.x.feature.wechat

import android.content.SharedPreferences
import com.x.data.XDataStore
import com.x.feature.wechat.SnsCommentDiagnostics.Event
import java.util.Base64
import java.util.concurrent.Executors

/** 按账号、动态与稳定评论 id 分区的曾读原文账本。 */
internal class SnsCommentStore(
        private val preferences: (String) -> SharedPreferences?,
        private val dispatch: (() -> Unit) -> Unit = { worker.execute(it) },
        private val onLoaded: () -> Unit = {},
        private val onFailure: (Throwable) -> Unit = {},
        private val diagnostics: SnsCommentDiagnostics? = null
) {
    enum class LoadState { LOADING, LOADED_EMPTY, LOADED_NONEMPTY }
    data class Archive(val state: LoadState, val comments: List<SnsCommentOriginal>)
    companion object {
        private val worker = Executors.newSingleThreadExecutor { action ->
            Thread(action, "x-sns-comment-store").apply { isDaemon = true }
        }

        fun namespace(owner: String): String = "${XDataStore.SNS_COMMENT_ARCHIVE_PREFIX}${owner.length}:$owner"
    }

    private data class Key(val owner: String, val snsId: String)
    private class Entry {
        val comments = LinkedHashMap<String, SnsCommentOriginal>()
        val deleted = LinkedHashSet<String>()
        var loaded = false
        var queued = false
        var revision = 0L
        var savedRevision = -1L
    }
    private val entries = HashMap<Key, Entry>()
    private val persistenceLock = Any()

    /** 清空持久化归档与内存条目，作废旧条目的待执行读写。 */
    fun clear(clearStorage: () -> Int): Int = synchronized(persistenceLock) {
        val removed = clearStorage()
        synchronized(this) { entries.clear() }
        removed
    }

    /** 已读节点立即进入内存，账本读写在串行后台执行。 */
    @Synchronized
    fun record(owner: String, snsId: String, seen: List<SnsCommentOriginal>): Boolean {
        if (owner.isBlank() || snsId.isBlank()) {
            diagnostics?.record(Event.RECORD_REJECTED, maxOf(1, seen.size))
            return false
        }
        val key = Key(owner, snsId)
        val entry = entries.getOrPut(key) { Entry() }
        val originals = SnsCommentAntiRecallCore.originals(owner, seen)
        diagnostics?.record(Event.RECORD_REJECTED, seen.size - originals.size)
        for (comment in originals) {
            if (entry.deleted.any { it in comment.serverIds }) {
                diagnostics?.record(Event.RECORD_REJECTED)
                continue
            }
            if (entry.comments[comment.id]?.bytes?.contentEquals(comment.bytes) == true) {
                diagnostics?.record(Event.RECORD_UNCHANGED)
                continue
            }
            entry.comments[comment.id] = comment
            entry.revision++
            diagnostics?.record(Event.RECORD_ADDED)
        }
        schedule(key, entry)
        return true
    }

    fun archived(owner: String, snsId: String): List<SnsCommentOriginal> = archive(owner, snsId).comments

    @Synchronized
    fun archive(owner: String, snsId: String): Archive {
        if (owner.isBlank() || snsId.isBlank()) return Archive(LoadState.LOADED_EMPTY, emptyList())
        val key = Key(owner, snsId)
        val entry = entries.getOrPut(key) { Entry() }
        schedule(key, entry)
        val state = when {
            !entry.loaded -> LoadState.LOADING
            entry.comments.isEmpty() -> LoadState.LOADED_EMPTY
            else -> LoadState.LOADED_NONEMPTY
        }
        diagnostics?.record(when (state) {
            LoadState.LOADING -> Event.STORE_LOADING
            LoadState.LOADED_EMPTY -> Event.STORE_LOADED_EMPTY
            LoadState.LOADED_NONEMPTY -> Event.STORE_LOADED_NONEMPTY
        })
        return Archive(state, entry.comments.values.toList())
    }

    /** 删除事件只记录身份，不凭空生成从未读取的评论。 */
    @Synchronized
    fun markDeleted(owner: String, snsId: String, commentId: String) {
        if (owner.isBlank() || snsId.isBlank() || commentId.isBlank() || commentId == "0") return
        val key = Key(owner, snsId)
        val entry = entries.getOrPut(key) { Entry() }
        if (entry.deleted.add(commentId)) entry.revision++
        schedule(key, entry)
    }

    @Synchronized
    fun isDeleted(owner: String, snsId: String, comment: SnsCommentOriginal): Boolean =
            entries[Key(owner, snsId)]?.deleted?.any { it in comment.serverIds } == true

    private fun schedule(key: Key, entry: Entry) {
        if (entry.queued || (entry.loaded && entry.savedRevision == entry.revision)) return
        entry.queued = true
        try {
            dispatch { synchronize(key, entry) }
        } catch (error: Exception) {
            entry.queued = false
            diagnostics?.record(if (entry.loaded) Event.SAVE_FAIL else Event.LOAD_FAIL)
            onFailure(error)
        }
    }

    private fun synchronize(key: Key, entry: Entry): Unit = synchronized(persistenceLock) {
        if (synchronized(this) { entries[key] !== entry }) return@synchronized
        try {
            val prefs = checkNotNull(preferences(namespace(key.owner))) { "评论账本不可用" }
            val load = synchronized(this) { !entry.loaded }
            val disk = if (load) read(prefs, key) else emptyList()
            val deleted = if (load) prefs.getStringSet("deleted:${key.snsId}", emptySet()).orEmpty() else emptySet()
            var newlyLoaded = false
            val state = synchronized(this) {
                if (load) {
                    val pending = entry.comments.toMap()
                    entry.comments.clear()
                    disk.forEach { entry.comments[it.id] = it }
                    val confirmed = entry.deleted + deleted
                    for ((id, comment) in pending) {
                        val archived = entry.comments[id]
                        if (if (archived == null) deleted.none { it in comment.serverIds }
                                else confirmed.none { it in archived.serverIds }) {
                            entry.comments[id] = comment
                        }
                    }
                    newlyLoaded = pending.keys != entry.comments.keys || entry.comments.any { (id, comment) ->
                        pending[id]?.bytes?.contentEquals(comment.bytes) != true
                    } || deleted.any { it !in entry.deleted }
                    entry.deleted.addAll(deleted)
                    entry.loaded = true
                    diagnostics?.record(if (entry.comments.isEmpty()) Event.STORE_LOADED_EMPTY
                            else Event.STORE_LOADED_NONEMPTY)
                }
                Triple(entry.comments.values.toList(), entry.deleted.toSet(), entry.revision)
            }
            val editor = prefs.edit()
            var changed = false
            for (comment in state.first) {
                val nodeKey = "node:${key.snsId}:${comment.id}"
                val bytes = Base64.getEncoder().encodeToString(comment.bytes)
                if (prefs.getString(nodeKey, null) != bytes) {
                    editor.putString(nodeKey, bytes)
                    changed = true
                }
            }
            val ids = state.first.mapTo(linkedSetOf()) { it.id }
            val indexKey = "seen:${key.snsId}"
            if (prefs.getStringSet(indexKey, emptySet()).orEmpty() != ids) {
                editor.putStringSet(indexKey, ids)
                changed = true
            }
            val deletedKey = "deleted:${key.snsId}"
            if (prefs.getStringSet(deletedKey, emptySet()).orEmpty() != state.second) {
                editor.putStringSet(deletedKey, state.second)
                changed = true
            }
            check(!changed || editor.commit()) { "评论账本未提交" }
            synchronized(this) {
                entry.savedRevision = state.third
                entry.queued = false
                schedule(key, entry)
            }
            if (newlyLoaded) onLoaded()
        } catch (error: Exception) {
            synchronized(this) {
                entry.queued = false
                diagnostics?.record(if (entry.loaded) Event.SAVE_FAIL else Event.LOAD_FAIL)
            }
            onFailure(error)
        }
    }

    private fun read(prefs: SharedPreferences, key: Key): List<SnsCommentOriginal> {
        val comments = prefs.getStringSet("seen:${key.snsId}", emptySet()).orEmpty().mapNotNull { id ->
            val encoded = prefs.getString("node:${key.snsId}:$id", null) ?: return@mapNotNull null
            val bytes = runCatching { Base64.getDecoder().decode(encoded) }.getOrNull() ?: return@mapNotNull null
            SnsCommentAntiRecallCore.decode(bytes)?.takeIf { it.id == id }
        }
        return SnsCommentAntiRecallCore.originals(key.owner, comments)
    }
}
