package com.x.core

import android.os.Build
import android.util.Log
import java.util.concurrent.atomic.AtomicInteger

/** 模块日志持久化接入口。 */
internal fun interface XLogHistory {
    fun record(entry: ModuleLogEntry)
}

/** 日志输出。 */
object XLog {

    /** 日志等级。 */
    enum class Level(val id: String, val label: String, val minPriority: Int) {
        NONE("none", "不记录", Int.MAX_VALUE),
        ERROR("error", "错误", Log.ERROR),
        WARN("warn", "警告", Log.WARN),
        INFO("info", "信息", Log.INFO),
        DEBUG("debug", "调试", Log.DEBUG);

        companion object {
            /** 从配置值解析等级。 */
            fun fromId(value: String?): Level =
                    values().firstOrNull { it.id.equals(value, ignoreCase = true) } ?: INFO
        }
    }

    @Volatile
    private var sink: ((Int, String, String, Throwable?) -> Unit)? = null

    @Volatile
    private var verbose = false

    @Volatile
    private var minPriority = Log.INFO

    @Volatile
    private var processName = ""

    private val historyLock = Any()

    @Volatile
    private var history: XLogHistory? = null

    private val pendingHistory = ArrayDeque<ModuleLogEntry>()

    @Volatile
    var contentSamplesEnabled = false
        private set
    private val contentSamples = AtomicInteger()

    /** 当前进程的有界敏感内容采样。 */
    fun setContentSamples(enabled: Boolean) {
        if (enabled && !contentSamplesEnabled) contentSamples.set(0)
        contentSamplesEnabled = enabled
    }

    fun sample(tag: String, message: () -> String) {
        if (!contentSamplesEnabled || Log.INFO < minPriority) return
        if (contentSamples.getAndIncrement() >= 32) return
        val value = message().replace('\r', ' ').replace('\n', ' ').take(512)
        if (contentSamplesEnabled) write(Log.INFO, tag, "$MODULE_LOG_SAMPLE_MARK $value", null, sampled = true)
    }

    /** 不含异常正文的错误类别。 */
    fun errorType(error: Throwable): String =
            (error.cause ?: error).javaClass.simpleName

    /** 日志里要打码的账号、手机号、证件号与邮箱。 */
    private val WXID = Regex("wxid_[A-Za-z0-9_-]{2,}")
    private val PHONE = Regex("(?<!\\d)1[3-9]\\d{9}(?!\\d)")
    private val ID_CARD = Regex("(?<!\\d)\\d{17}[\\dXx](?!\\d)")
    private val EMAIL = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")

    /** 保留首尾若干位，其余换成掩码字符。 */
    private fun mask(value: String, head: Int, tail: Int): String {
        val keepHead = head.coerceIn(0, value.length)
        val keepTail = tail.coerceIn(0, value.length - keepHead)
        if (keepHead + keepTail >= value.length) return "*".repeat(value.length)
        return value.substring(0, keepHead) +
                "*".repeat(value.length - keepHead - keepTail) +
                value.substring(value.length - keepTail)
    }

    /** 所有日志共用的脱敏：标识只留首尾，正文与姓名不动。 */
    fun redact(text: String): String {
        if (text.isEmpty()) return text
        var value = text
        if (value.length >= 11) {
            value = ID_CARD.replace(value) { mask(it.value, 6, 4) }
            value = PHONE.replace(value) { mask(it.value, 3, 4) }
        }
        if (value.contains("wxid_")) value = WXID.replace(value) { mask(it.value, 7, 4) }
        if (value.contains('@')) {
            value = EMAIL.replace(value) { match ->
                mask(match.value.substringBefore('@'), 2, 0) + "@" + match.value.substringAfter('@')
            }
        }
        return value
    }

    /** 日志输出安装。 */
    fun install(sink: (Int, String, String, Throwable?) -> Unit) {
        this.sink = sink
    }

    /** 记录当前进程名。 */
    fun setProcessName(name: String) {
        if (name.isNotEmpty()) processName = name
    }

    /** 接入模块日志持久化，补写接入前的早期日志。 */
    internal fun installHistory(target: XLogHistory) {
        val replay: List<ModuleLogEntry>
        synchronized(historyLock) {
            if (history === target) return
            history = target
            replay = pendingHistory.toList()
            pendingHistory.clear()
        }
        for (entry in replay) {
            if (entry.priority < minPriority) continue
            try {
                target.record(entry)
            } catch (_: Throwable) {
            }
        }
    }

    private fun currentProcessName(): String {
        val known = processName
        if (known.isNotEmpty()) return known
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val system = runCatching { android.app.Application.getProcessName() }.getOrNull()
            if (!system.isNullOrEmpty()) return system
        }
        return "pid:" + android.os.Process.myPid()
    }

    private fun recordHistory(priority: Int, tag: String, message: String, sampled: Boolean) {
        val entry = ModuleLogEntry(
                time = System.currentTimeMillis(),
                priority = priority,
                tag = tag,
                process = currentProcessName(),
                message = message,
                sampled = sampled
        )
        val target = synchronized(historyLock) {
            val active = history
            if (active == null) {
                if (pendingHistory.size >= MAX_PENDING_HISTORY) pendingHistory.removeFirst()
                pendingHistory.addLast(entry)
            }
            active
        } ?: return
        try {
            target.record(entry)
        } catch (_: Throwable) {
        }
    }

    /** 设置详细日志。 */
    fun setVerbose(value: Boolean) {
        verbose = value
    }

    /** 设置日志等级。 */
    fun setLevel(level: Level) {
        minPriority = level.minPriority
    }

    private fun write(priority: Int, tag: String, message: String, throwable: Throwable?,
                      mirror: Boolean = false, sampled: Boolean = false) {
        if (priority < minPriority) return
        val body = redact(message)
        val safeMessage = if (throwable == null) body else
            body + "：" + errorType(throwable) + "\n" +
                    throwable.stackTrace.take(12).joinToString("\n") { "at $it" }
        recordHistory(priority, tag, safeMessage, sampled)
        val target = sink
        if (target != null) {
            try {
                target(priority, tag, safeMessage, null)
                if (!mirror) return
            } catch (_: Throwable) {
            }
        }
        Log.println(priority, tag, safeMessage)
    }

    fun d(tag: String, message: String) {
        if (verbose) write(Log.DEBUG, tag, message, null)
    }

    fun i(tag: String, message: String) = write(Log.INFO, tag, message, null)

    /** 同时写入 sink 与 logcat 的信息日志。 */
    fun trace(tag: String, message: String) = write(Log.INFO, tag, message, null, mirror = true)

    fun w(tag: String, message: String) = write(Log.WARN, tag, message, null)

    fun e(tag: String, message: String, throwable: Throwable? = null) =
            write(Log.ERROR, tag, message, throwable)

    private const val MAX_PENDING_HISTORY = 256
}
