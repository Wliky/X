package com.x.feature.wechat

import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.x.core.XLog
import java.util.Random

/** 群昵称后缀的自动实名补查：单并发、去重、限长队列、节流、超时与重试。 */
internal class RealNameTailScheduler(
        private val query: RealNameQuery,
        private val cache: SharedPreferences?,
        private val selfWxid: () -> String,
        private val enabled: () -> Boolean,
        private val onSaved: (String) -> Unit
) {

    private class Request(val room: String, val wxid: String) {
        val key: String = "$room|$wxid"
    }

    private val lock = Any()
    private val main = Handler(Looper.getMainLooper())
    private val random = Random()
    private val queue = ArrayDeque<Request>()
    private val scheduled = HashSet<String>()
    private val cooldownUntil = HashMap<String, Long>()
    private val lastMessageAt = HashMap<String, Long>()
    private val retryCount = HashMap<String, Int>()
    private var busy = false
    @Volatile
    private var closed = false
    private var epoch = 0L
    private var current: Request? = null
    private var watchdogToken = 0L

    /** 入站群消息触发补查；高频路径只做缓存读取与轻量校验。 */
    fun onMessage(room: String, wxid: String) {
        if (closed || !enabled()) return
        if (!ChatBinding.isRoomTalker(room)) return
        if (wxid.isEmpty() || wxid.length > 80 || wxid.endsWith("@chatroom")) return
        if (selfWxid() == wxid) return
        if (RealNameTailLogic.acceptable(cache?.getString(wxid, null)).isNotEmpty()) return
        val now = SystemClock.elapsedRealtime()
        val request = Request(room, wxid)
        val accepted = synchronized(lock) {
            if (closed || !enabled()) return
            if (request.key in scheduled) return
            if (scheduled.size >= MAX_QUEUE) return
            val last = lastMessageAt[request.key] ?: 0L
            if (last > 0L && now - last < MESSAGE_GAP_MS) return
            val until = cooldownUntil[request.key] ?: 0L
            if (until > now) return
            lastMessageAt[request.key] = now
            queue.addLast(request)
            scheduled.add(request.key)
            true
        }
        if (accepted) main.post { pump() }
    }

    private fun pump() {
        val request: Request
        val runEpoch: Long
        val token: Long
        synchronized(lock) {
            if (closed || !enabled() || busy || queue.isEmpty()) return
            val next = queue.removeFirst()
            if (!scheduled.remove(next.key)) return
            val now = SystemClock.elapsedRealtime()
            val until = cooldownUntil[next.key] ?: 0L
            if (until > now) {
                main.postDelayed({ enqueueAgain(next) }, until - now)
                return
            }
            busy = true
            current = next
            request = next
            runEpoch = epoch
            watchdogToken += 1
            token = watchdogToken
        }
        scheduleWatchdog(runEpoch, request, token)
        val started = try {
            !closed && enabled() && query.query(request.wxid, request.room) { name ->
                finish(runEpoch, request, name, false)
            }
        } catch (t: Throwable) {
            XLog.w(TAG, "群昵称实名查询发起失败：${XLog.errorType(t)}")
            false
        }
        if (!started) finish(runEpoch, request, null, true)
    }

    private fun enqueueAgain(request: Request) {
        synchronized(lock) {
            if (closed || !enabled() || request.key in scheduled) return
            queue.addLast(request)
            scheduled.add(request.key)
        }
        main.post { pump() }
    }

    private fun scheduleWatchdog(runEpoch: Long, request: Request, token: Long) {
        main.postDelayed({
            val timedOut = synchronized(lock) {
                if (closed || epoch != runEpoch || watchdogToken != token || current !== request) {
                    false
                } else {
                    watchdogToken += 1
                    true
                }
            }
            if (timedOut) finish(runEpoch, request, null, true)
        }, QUERY_TIMEOUT_MS)
    }

    private fun finish(runEpoch: Long, request: Request, name: String?, failure: Boolean) {
        main.post {
            val accepted = RealNameTailLogic.acceptable(name)
            var savedWxid: String? = null
            var savedTail = ""
            synchronized(lock) {
                if (closed || epoch != runEpoch || current !== request) return@post
                busy = false
                current = null
                watchdogToken += 1
                if (!enabled()) {
                    queue.clear()
                    scheduled.clear()
                    return@post
                }
                val now = SystemClock.elapsedRealtime()
                when {
                    accepted.isNotEmpty() -> {
                        retryCount.remove(request.key)
                        cooldownUntil.remove(request.key)
                        lastMessageAt[request.key] = now
                        savedTail = RealNameTailLogic.display(accepted)
                        savedWxid = request.wxid
                    }
                    failure -> {
                        val tries = retryCount[request.key] ?: 0
                        if (tries == 0) {
                            retryCount[request.key] = 1
                            val delay = RETRY_MIN_MS + random.nextInt(RETRY_JITTER_MS.toInt())
                            cooldownUntil[request.key] = now + delay
                            main.postDelayed({ enqueueAgain(request) }, delay)
                        } else {
                            retryCount.remove(request.key)
                            cooldownUntil[request.key] = now + FAIL_COOLDOWN_MS
                        }
                    }
                    else -> {
                        retryCount.remove(request.key)
                        cooldownUntil[request.key] = now + NO_RESULT_COOLDOWN_MS
                    }
                }
            }
            val wxid = savedWxid
            if (wxid != null && savedTail.isNotEmpty() && !closed && enabled()) {
                save(wxid, savedTail)
                onSaved(wxid)
            }
            main.post { pump() }
        }
    }

    private fun save(wxid: String, tail: String) {
        try {
            cache?.edit()?.putString(wxid, tail)?.apply()
        } catch (_: Throwable) {
        }
    }

    /** 停止调度并作废在途查询，缓存保持不变。 */
    fun destroy() {
        synchronized(lock) {
            closed = true
            epoch += 1
            busy = false
            current = null
            watchdogToken += 1
            queue.clear()
            scheduled.clear()
            cooldownUntil.clear()
            retryCount.clear()
            lastMessageAt.clear()
        }
        main.removeCallbacksAndMessages(null)
    }

    private companion object {
        const val TAG = "X/RealNameTail"
        const val MAX_QUEUE = 12
        const val MESSAGE_GAP_MS = 3_000L
        const val QUERY_TIMEOUT_MS = 12_000L
        const val RETRY_MIN_MS = 8_000L
        const val RETRY_JITTER_MS = 7_000L
        const val FAIL_COOLDOWN_MS = 60_000L
        const val NO_RESULT_COOLDOWN_MS = 6_000L
    }
}
