package com.x.feature.wechat

import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.x.core.XLog
import java.util.Random

/** 群昵称后缀自动实名补查的主线程消息与延时调度。 */
internal interface RealNameTailDispatcher {
    fun post(block: () -> Unit)
    fun postDelayed(delayMillis: Long, block: () -> Unit)
    fun cancelAll()
}

private class MainRealNameTailDispatcher : RealNameTailDispatcher {
    private val main = Handler(Looper.getMainLooper())

    override fun post(block: () -> Unit) {
        main.post { block() }
    }

    override fun postDelayed(delayMillis: Long, block: () -> Unit) {
        main.postDelayed({ block() }, delayMillis)
    }

    override fun cancelAll() {
        main.removeCallbacksAndMessages(null)
    }
}

/** 群昵称后缀的自动实名补查：单并发、去重、限长队列、节流、超时与重试。 */
internal class RealNameTailScheduler(
        private val query: (wxid: String, room: String, onResult: (String?) -> Unit) -> Boolean,
        private val cache: SharedPreferences?,
        private val selfWxid: () -> String,
        private val enabled: () -> Boolean,
        private val onSaved: (String) -> Unit,
        private val state: SharedPreferences? = null,
        private val dispatcher: RealNameTailDispatcher = MainRealNameTailDispatcher(),
        private val elapsed: () -> Long = { SystemClock.elapsedRealtime() },
        private val wallClock: () -> Long = { System.currentTimeMillis() }
) {

    private class Request(val room: String, val wxid: String)

    private val lock = Any()
    private val random = Random()
    private val queue = ArrayDeque<Request>()
    private val pending = HashSet<String>()
    private val cooldownUntil = HashMap<String, Long>()
    private val lastMessageAt = HashMap<String, Long>()
    private val retryCount = HashMap<String, Int>()
    private val missUntil = HashMap<String, Long>()
    private var busy = false
    @Volatile
    private var closed = false
    private var epoch = 0L
    private var current: Request? = null
    private var watchdogToken = 0L

    init {
        loadMisses()
    }

    /** 入站群消息触发补查；相同成员跨群只保留一条请求。 */
    fun onMessage(room: String, wxid: String) {
        if (closed || !enabled()) return
        if (!ChatBinding.isRoomTalker(room)) return
        if (wxid.isEmpty() || wxid.length > 80 || wxid.endsWith("@chatroom")) return
        if (selfWxid() == wxid) return
        if (RealNameTailLogic.acceptable(cache?.getString(wxid, null)).isNotEmpty()) return
        val now = elapsed()
        val wallNow = wallClock()
        val request = Request(room, wxid)
        var expiredMiss: String? = null
        val accepted = synchronized(lock) {
            if (closed || !enabled()) return
            if (request.wxid in pending) return
            if (queue.size >= MAX_QUEUE) return
            val last = lastMessageAt[request.wxid]
            if (last != null && now - last < MESSAGE_GAP_MS) return
            val until = cooldownUntil[request.wxid] ?: 0L
            if (until > now) return
            val miss = missUntil[request.wxid] ?: 0L
            if (miss > wallNow) return
            if (miss > 0L && missUntil.remove(request.wxid) != null) expiredMiss = request.wxid
            lastMessageAt.entries.removeAll { now - it.value >= MESSAGE_GAP_MS }
            lastMessageAt[request.wxid] = now
            queue.addLast(request)
            pending.add(request.wxid)
            true
        }
        val stale = expiredMiss
        if (stale != null) forgetMiss(stale)
        if (accepted) dispatcher.post { pump() }
    }

    private fun pump() {
        val request: Request
        val runEpoch: Long
        val token: Long
        synchronized(lock) {
            if (closed || !enabled() || busy || queue.isEmpty()) return
            val next = queue.removeFirst()
            val now = elapsed()
            val until = cooldownUntil[next.wxid] ?: 0L
            if (until > now) {
                pending.remove(next.wxid)
                dispatcher.postDelayed(until - now) { enqueueAgain(next) }
                return
            }
            cooldownUntil.remove(next.wxid)
            busy = true
            current = next
            request = next
            runEpoch = epoch
            watchdogToken += 1
            token = watchdogToken
        }
        scheduleWatchdog(runEpoch, request, token)
        val started = try {
            !closed && enabled() && query(request.wxid, request.room) { name ->
                finish(runEpoch, request, name, false)
            }
        } catch (t: Throwable) {
            XLog.w(TAG, "群昵称实名查询发起失败：${XLog.errorType(t)}")
            false
        }
        if (!started) finish(runEpoch, request, null, true)
    }

    private fun enqueueAgain(request: Request) {
        if (closed || !enabled()) return
        if (RealNameTailLogic.acceptable(cache?.getString(request.wxid, null)).isNotEmpty()) return
        val added = synchronized(lock) {
            if (closed || !enabled() || request.wxid in pending) return
            if (queue.size >= MAX_QUEUE) return
            queue.addLast(request)
            pending.add(request.wxid)
            true
        }
        if (added) dispatcher.post { pump() }
    }

    private fun scheduleWatchdog(runEpoch: Long, request: Request, token: Long) {
        dispatcher.postDelayed(QUERY_TIMEOUT_MS) {
            val timedOut = synchronized(lock) {
                if (closed || epoch != runEpoch || watchdogToken != token || current !== request) {
                    false
                } else {
                    watchdogToken += 1
                    true
                }
            }
            if (timedOut) finish(runEpoch, request, null, true)
        }
    }

    private fun finish(runEpoch: Long, request: Request, name: String?, failure: Boolean) {
        dispatcher.post {
            val accepted = RealNameTailLogic.acceptable(name)
            var savedWxid: String? = null
            var savedTail = ""
            var retry: Request? = null
            var retryDelay = 0L
            var missSaved: Pair<String, Long>? = null
            var missExpired: List<String> = emptyList()
            var missRemoved: String? = null
            synchronized(lock) {
                if (closed || epoch != runEpoch || current !== request) return@post
                busy = false
                current = null
                pending.remove(request.wxid)
                watchdogToken += 1
                if (!enabled()) {
                    queue.clear()
                    pending.clear()
                    return@post
                }
                val now = elapsed()
                cooldownUntil.entries.removeAll { it.value <= now }
                when {
                    accepted.isNotEmpty() -> {
                        retryCount.remove(request.wxid)
                        cooldownUntil.remove(request.wxid)
                        if (missUntil.remove(request.wxid) != null) missRemoved = request.wxid
                        lastMessageAt.entries.removeAll { now - it.value >= MESSAGE_GAP_MS }
                        lastMessageAt[request.wxid] = now
                        savedTail = RealNameTailLogic.display(accepted)
                        savedWxid = request.wxid
                    }
                    failure -> {
                        val tries = retryCount[request.wxid] ?: 0
                        if (tries == 0) {
                            retryCount[request.wxid] = 1
                            val delay = RETRY_MIN_MS + random.nextInt(RETRY_JITTER_MS.toInt())
                            cooldownUntil[request.wxid] = now + delay
                            retry = request
                            retryDelay = delay
                        } else {
                            retryCount.remove(request.wxid)
                            cooldownUntil[request.wxid] = now + FAIL_COOLDOWN_MS
                        }
                    }
                    else -> {
                        retryCount.remove(request.wxid)
                        cooldownUntil.remove(request.wxid)
                        lastMessageAt.remove(request.wxid)
                        val wallNow = wallClock()
                        val expired = ArrayList<String>()
                        for (entry in missUntil.entries.toList()) {
                            if (entry.value <= wallNow) {
                                expired.add(entry.key)
                                missUntil.remove(entry.key)
                            }
                        }
                        val deadline = wallNow + MISS_COOLDOWN_MS
                        missUntil[request.wxid] = deadline
                        missSaved = request.wxid to deadline
                        missExpired = expired
                    }
                }
            }
            val retryRequest = retry
            if (retryRequest != null) {
                val delay = retryDelay
                dispatcher.postDelayed(delay) { enqueueAgain(retryRequest) }
            }
            val wxid = savedWxid
            if (wxid != null && savedTail.isNotEmpty() && !closed && enabled()) {
                save(wxid, savedTail)
                onSaved(wxid)
            }
            val removed = missRemoved
            if (removed != null) forgetMiss(removed)
            val added = missSaved
            if (added != null) saveMiss(added.first, added.second, missExpired)
            dispatcher.post { pump() }
        }
    }

    private fun loadMisses() {
        val preferences = state ?: return
        try {
            val now = wallClock()
            val values = preferences.all
            val editor = preferences.edit()
            var cleanup = false
            for ((key, value) in values) {
                val until = value as? Long ?: continue
                if (until > now) {
                    missUntil[key] = until
                } else {
                    editor.remove(key)
                    cleanup = true
                }
            }
            if (cleanup) editor.apply()
        } catch (_: Throwable) {
        }
    }

    private fun saveMiss(wxid: String, deadline: Long, expired: List<String>) {
        try {
            val editor = state?.edit() ?: return
            for (key in expired) editor.remove(key)
            editor.putLong(wxid, deadline).apply()
        } catch (_: Throwable) {
        }
    }

    private fun forgetMiss(wxid: String) {
        try {
            state?.edit()?.remove(wxid)?.apply()
        } catch (_: Throwable) {
        }
    }

    private fun save(wxid: String, tail: String) {
        try {
            cache?.edit()?.putString(wxid, tail)?.apply()
        } catch (_: Throwable) {
        }
    }

    /** 停止调度并作废在途查询，缓存与未查到冷却保留。 */
    fun destroy() {
        synchronized(lock) {
            closed = true
            epoch += 1
            busy = false
            current = null
            watchdogToken += 1
            queue.clear()
            pending.clear()
            cooldownUntil.clear()
            retryCount.clear()
            lastMessageAt.clear()
            missUntil.clear()
        }
        dispatcher.cancelAll()
    }

    private companion object {
        const val TAG = "X/RealNameTail"
        const val MAX_QUEUE = 12
        const val MESSAGE_GAP_MS = 3_000L
        const val QUERY_TIMEOUT_MS = 12_000L
        const val RETRY_MIN_MS = 8_000L
        const val RETRY_JITTER_MS = 7_000L
        const val FAIL_COOLDOWN_MS = 60_000L
        const val MISS_COOLDOWN_MS = 24L * 60 * 60 * 1000
    }
}
