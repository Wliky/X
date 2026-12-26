package com.x.ai

import com.x.core.XLog

/** 一条自动回复的结局：已发送、被新消息取消、模型未给出内容、发送未成功。 */
internal enum class AiReplyOutcome { SENT, CANCELED, GENERATE_FAILED, SEND_FAILED }

/** 回复在提交前发现账号、开关或会话已变化，本次回复作废。 */
internal class AiReplyCanceled(message: String) : IllegalStateException(message)

/** 多项回复的提交进度，仅统计已交给宿主的项目。 */
internal class ReplySubmission(private val total: Int) {
    private var submitted = 0
    private var pending = false

    fun submit(action: () -> Boolean): Boolean {
        pending = true
        if (!action()) return false
        submitted++
        pending = false
        return true
    }

    fun <T> track(block: () -> T): T = try {
        block()
    } catch (error: Exception) {
        val unknown = if (pending) 1 else 0
        throw Failure("已提交 $submitted 项，未确认 $unknown 项，未提交 ${(total - submitted - unknown).coerceAtLeast(0)} 项", error)
    }

    class Failure(val progress: String, cause: Exception) : IllegalStateException(progress, cause)
}

/** 按账号和会话逐条处理新消息与群聊提及。 */
internal class AutoReplyCoordinator(
        private val account: () -> String,
        private val allowed: (String, String) -> Boolean,
        private val schedule: (Long, () -> Unit) -> AiCancellation,
        private val generate: (String, String, AiReplyBatch, (Result<String>) -> Unit) -> AiCancellation,
        private val send: (String, String, AiReplyBatch, String, () -> Boolean) -> Boolean,
        private val clock: () -> Long = System::currentTimeMillis,
        private val outcome: (AiReplyOutcome) -> Unit = {},
        private val ready: () -> Boolean = { true },
        private val failed: (String, String, AiReplyOutcome, String?) -> Unit = { _, _, _, _ -> },
        private val stateChanged: (String, String, AiReplyState, Int) -> Unit = { _, _, _, _ -> }
) {
    private data class Key(val owner: String, val talker: String)
    private class Work(var batch: AiReplyBatch, val mergeUntil: Long) {
        var dispatch: AiCancellation? = null
        var request: AiCancellation? = null
        var armed = false
        var started = false
        var completed = false
        var waits = 0
        var progress: String? = null
        fun cancel() { dispatch?.cancel(); request?.cancel() }
    }
    private val lock = Any()
    private val pending = HashMap<Key, java.util.ArrayDeque<Work>>()
    private val seen = object : LinkedHashMap<Pair<Key, Long>, Boolean>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<Key, Long>, Boolean>?): Boolean = size > 4096
    }

    fun receive(owner: String, talker: String, message: Long, at: Long, outgoing: Boolean, trigger: Boolean = true,
                 mentioned: Boolean = false, sender: String = "", text: String = "", type: Int = 1, mediaPath: String = "", rawContent: String? = null, combine: Boolean = false) {
        fun drop(reason: String) = XLog.trace(TAG, "忽略消息：type=${type and 65535} reason=$reason")
        if (owner.isBlank()) { drop("账号为空"); return }
        if (owner != account()) { drop("账号已变化"); return }
        if (!AiText.conversation(talker)) { drop("会话不可回复"); return }
        if (message <= 0) { drop("消息号无效"); return }
        val key = Key(owner, talker)
        if (outgoing) { XLog.trace(TAG, "收到本人消息，取消旧回复"); cancel(owner, talker); return }
        if (!trigger) { drop("消息没有可回复内容"); return }
        if (!allowed(owner, talker)) { drop("自动回复未启用或会话未选中"); return }
        if (AiText.groupChat(talker)) {
            if (!mentioned) { drop("群聊未@我"); return }
            if (!AiText.singleChat(sender) || sender == owner) { drop("群聊发送者无效"); return }
        }
        val now = clock()
        if (at > now + 5000) { drop("消息时间在未来"); return }
        if (now - at > 120_000) { drop("消息超过触发窗口"); return }
        val first = synchronized(lock) {
            if (seen.put(key to message, true) != null || pending[key]?.any { work -> work.batch.targets.any { it.id == message } } == true) {
                drop("消息已处理")
                return
            }
            val content = text.trim()
            if (type == 1 && content.isNotEmpty() && sender.isNotBlank() && !AiReplyHistory.isFollowUp(content) &&
                    pending[key]?.any { work ->
                        val other = work.batch.targets.singleOrNull()
                        other != null && other.type == 1 && other.sender != sender && other.text.trim() == content
                    } == true) {
                drop("相同内容已由其他成员触发")
                return
            }
            val queue = pending.getOrPut(key) { java.util.ArrayDeque() }
            val next = AiReplyTarget(message, at, sender, text, type, mediaPath, rawContent)
            val tail = queue.peekLast()
            if (combine && tail != null && now <= tail.mergeUntil && !tail.started && tail.batch.targets.size < 4 &&
                    tail.batch.latest.sender == sender && type == 1 && tail.batch.latest.type == 1 &&
                    at - tail.batch.targets.first().at in 0L..1500L) {
                tail.batch = AiReplyBatch(tail.batch.targets + next)
            } else queue.addLast(Work(AiReplyBatch(listOf(next)), if (combine && type == 1) now + 1500L else 0L))
            if (queue.size > 1) stateChanged(owner, talker, AiReplyState.BUSY, queue.size)
            queue.first()
        }
        XLog.trace(TAG, "接收自动回复：type=${type and 65535} queued=${synchronized(lock) { pending[key]?.size ?: 1 }}")
        arm(key, first)
    }

    private fun valid(key: Key, work: Work): Boolean = key.owner == account() && allowed(key.owner, key.talker) &&
            synchronized(lock) { pending[key]?.peekFirst() === work }

    private fun arm(key: Key, work: Work, wait: Long = (work.mergeUntil - clock()).coerceIn(0L, 1500L)) {
        synchronized(lock) {
            if (pending[key]?.peekFirst() !== work || work.armed || work.started) return
            work.armed = true
            stateChanged(key.owner, key.talker, if (work.waits > 0) AiReplyState.UNAVAILABLE else AiReplyState.WAITING, pending[key]?.size ?: 1)
        }
        val dispatch = try { schedule(wait) { begin(key, work) } }
        catch (error: Exception) {
            XLog.w(TAG, "回复调度失败：${XLog.errorType(error)}")
            finish(key, work, AiReplyOutcome.SEND_FAILED); return
        }
        synchronized(lock) {
            if (pending[key]?.peekFirst() === work && work.armed) work.dispatch = dispatch else dispatch.cancel()
        }
    }

    private fun begin(key: Key, work: Work) {
        if (!valid(key, work)) {
            XLog.trace(TAG, "回复已失效：账号、开关、会话或排队顺序变化")
            discard(key, work); return
        }
        val start = synchronized(lock) {
            if (pending[key]?.peekFirst() !== work || work.started) return
            work.armed = false
            work.dispatch = null
            if (!ready()) false else {
                work.started = true
                stateChanged(key.owner, key.talker, AiReplyState.GENERATING, pending[key]?.size ?: 1)
                true
            }
        }
        if (!start) {
            val giveUp = synchronized(lock) { work.waits += 1; work.waits > 60 }
            if (giveUp) {
                XLog.w(TAG, "等待发送通道超时，放弃该条回复")
                finish(key, work, AiReplyOutcome.SEND_FAILED)
            } else arm(key, work, 1000)
            return
        }
        val request = try {
            generate(key.owner, key.talker, work.batch) { response ->
                if (!valid(key, work)) { discard(key, work); return@generate }
                synchronized(lock) {
                    if (pending[key]?.peekFirst() !== work || work.completed) return@generate
                    work.completed = true
                }
                val text = response.fold(
                        onSuccess = { value ->
                            runCatching { value?.let(AiText::autoReply) }
                                    .onFailure { XLog.w(TAG, "回复正文无效：${XLog.errorType(it)}") }
                                    .getOrNull()
                        },
                        onFailure = { error ->
                            XLog.w(TAG, "回复生成失败：${XLog.errorType(error)}")
                            null
                        }
                )
                val result = when {
                    text == null -> AiReplyOutcome.GENERATE_FAILED
                    !valid(key, work) -> AiReplyOutcome.CANCELED
                    else -> try {
                        val submitted = send(key.owner, key.talker, work.batch, text) { valid(key, work) }
                        if (!submitted) XLog.w(TAG, "回复未提交：发送未成功")
                        if (submitted) AiReplyOutcome.SENT else AiReplyOutcome.SEND_FAILED
                    } catch (error: Throwable) {
                        work.progress = (error as? ReplySubmission.Failure)?.progress
                        failedError(error)
                    }
                }
                finish(key, work, result)
            }
        } catch (error: Exception) {
            XLog.w(TAG, "生成任务启动失败：error=${XLog.errorType(error)}")
            finish(key, work, AiReplyOutcome.GENERATE_FAILED)
            return
        }
        synchronized(lock) {
            if (pending[key]?.peekFirst() === work && !work.completed) work.request = request else request.cancel()
        }
    }

    /** 提交阶段的异常按「会话已更新」与「真失败」分开，前者只是取消。 */
    private fun failedError(error: Throwable): AiReplyOutcome {
        var cause: Throwable? = error
        while (cause != null) {
            if (cause is AiReplyCanceled) {
                XLog.trace(TAG, "回复已取消：${cause.message ?: "账号或会话状态变化"}")
                return AiReplyOutcome.CANCELED
            }
            val next = cause.cause
            cause = if (next === cause) null else next
        }
        var root = error
        var cursor = error.cause
        var depth = 0
        while (cursor != null && depth++ < 8) {
            root = cursor
            val next = cursor.cause
            cursor = if (next === cursor) null else next
        }
        val detail = if (root === error) XLog.errorType(error)
        else "${XLog.errorType(error)} root=${root.javaClass.simpleName}"
        XLog.w(TAG, "回复未提交：$detail")
        return AiReplyOutcome.SEND_FAILED
    }

    private fun finish(key: Key, work: Work, result: AiReplyOutcome) {
        val next = synchronized(lock) {
            val queue = pending[key] ?: return
            if (queue.peekFirst() !== work) return
            queue.removeFirst()
            if (queue.isEmpty()) pending.remove(key)
            stateChanged(key.owner, key.talker, when (result) {
                AiReplyOutcome.SENT -> AiReplyState.SENT
                AiReplyOutcome.CANCELED -> AiReplyState.CANCELED
                else -> AiReplyState.FAILED
            }, queue.size)
            queue.peekFirst()
        }
        work.cancel()
        if (result == AiReplyOutcome.GENERATE_FAILED || result == AiReplyOutcome.SEND_FAILED)
            failed(key.owner, key.talker, result, work.progress)
        outcome(result)
        XLog.trace(TAG, "自动回复结束：outcome=$result")
        if (next != null) arm(key, next)
    }

    fun cancel(owner: String, talker: String) {
        val queue = synchronized(lock) {
            pending.remove(Key(owner, talker))?.also { stateChanged(owner, talker, AiReplyState.CANCELED, 0) }
        }
        queue?.forEach { it.cancel() }
    }

    private fun discard(key: Key, work: Work) {
        val queue = synchronized(lock) {
            if (pending[key]?.peekFirst() !== work) return
            pending.remove(key)?.also { stateChanged(key.owner, key.talker, AiReplyState.CANCELED, 0) }
        }
        queue?.forEach { it.cancel() }
    }

    fun cancelAll() {
        val queues = synchronized(lock) {
            pending.entries.map { (key, queue) -> stateChanged(key.owner, key.talker, AiReplyState.CANCELED, 0); queue.toList() }
                    .also { pending.clear() }
        }
        queues.flatten().forEach { it.cancel() }
    }

    private companion object {
        const val TAG = "X/AutoReply"
    }
}
