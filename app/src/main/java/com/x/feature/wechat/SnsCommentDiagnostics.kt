package com.x.feature.wechat

/** 评论防删除的进程内增量计数。 */
internal class SnsCommentDiagnostics(
        private val now: () -> Long,
        private val post: (Runnable, Long) -> Unit,
        private val cancel: (Runnable) -> Unit,
        private val emit: (String) -> Unit
) : AutoCloseable {
    enum class Event(val key: String) {
        FORMATTER_ORIGINAL("formatter_original"),
        FORMATTER_RESTORED("formatter_restored"),
        FORMATTER_SKIP_DECODE("formatter_skip_decode"),
        FORMATTER_SKIP_FAKE("formatter_skip_fake"),
        FORMATTER_SKIP_IDENTITY("formatter_skip_identity"),
        FORMATTER_SKIP_ENABLED("formatter_skip_enabled"),
        FORMATTER_SKIP_ACCOUNT("formatter_skip_account"),
        FORMATTER_SKIP_RESULT("formatter_skip_result"),
        FORMATTER_SKIP_SNSID("formatter_skip_snsid"),
        RENDERED_TO_FORMATTER("rendered_to_formatter"),
        STORE_LOADING("store_loading"),
        STORE_LOADED_EMPTY("store_loaded_empty"),
        STORE_LOADED_NONEMPTY("store_loaded_nonempty"),
        RECORD_ADDED("record_added"),
        RECORD_UNCHANGED("record_unchanged"),
        RECORD_REJECTED("record_rejected"),
        LOAD_FAIL("load_fail"),
        SAVE_FAIL("save_fail"),
        READER("reader"),
        BIND("bind"),
        PROJECTION_NO_MISSING("projection_no_missing"),
        PROJECTION_FAILED("projection_failed"),
        PROJECTION_CREATED("projection_created"),
        RESTORED_NODES("restored_nodes")
    }

    private val counts = LongArray(Event.values().size)
    private var closed = false
    private var scheduled = false
    private var first = 0L
    private var last = 0L
    private var emittedAt: Long? = null
    private val flush = Runnable { flushDue() }

    @Synchronized
    fun record(event: Event, count: Int = 1) {
        if (closed || count <= 0) return
        val time = now()
        if (!scheduled) first = time
        last = time
        counts[event.ordinal] += count.toLong()
        if (!scheduled) {
            scheduled = true
            post(flush, (dueAt() - time).coerceAtLeast(0L))
        }
    }

    fun formatterEntered(restored: Boolean) = record(
            if (restored) Event.FORMATTER_RESTORED else Event.FORMATTER_ORIGINAL)

    fun formatterReturned(restored: Boolean, nonempty: Boolean) {
        if (!nonempty) record(Event.FORMATTER_SKIP_RESULT)
        else if (restored) record(Event.RENDERED_TO_FORMATTER)
    }

    private fun dueAt(): Long = maxOf(minOf(last + 2_000L, first + 5_000L),
            emittedAt?.plus(10_000L) ?: Long.MIN_VALUE)

    @Synchronized
    private fun flushDue() {
        if (closed || !scheduled) return
        val time = now()
        val remaining = dueAt() - time
        if (remaining > 0L) {
            post(flush, remaining)
            return
        }
        val summary = Event.values().mapNotNull { event ->
            counts[event.ordinal].takeIf { it != 0L }?.let { "${event.key}=$it" }
        }.joinToString(" ")
        counts.fill(0L)
        scheduled = false
        emittedAt = time
        runCatching { emit(summary) }
    }

    @Synchronized
    override fun close() {
        closed = true
        cancel(flush)
        counts.fill(0L)
        scheduled = false
        first = 0L
        last = 0L
        emittedAt = null
    }
}
