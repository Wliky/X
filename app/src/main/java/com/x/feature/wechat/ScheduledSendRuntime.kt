package com.x.feature.wechat

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.x.config.ConfigSource
import com.x.config.XConfig
import com.x.core.XLog
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

private const val TAG = "X/ScheduledSend"
private const val TASKS_KEY = "scheduled_send_tasks_v1"
private const val ALARM_REQUEST_CODE = 0x584553
private const val WECHAT_LAUNCHER = "com.tencent.mm.ui.LauncherUI"

/** 定时发送的宿主发送通道。 */
internal interface ScheduledSendHost {
    fun ready(): Boolean
    fun send(
            talker: String,
            segments: List<ScheduledSendLogic.Segment>,
            start: Int,
            onSegments: (Int) -> Unit
    ): Result<String>
}

/** 定时任务文件存放与无引用附件清理。 */
internal object ScheduledSendFiles {
    private const val DIR_NAME = "scheduled_send"

    fun directory(context: Context): File {
        val vfsRoot = File(File(context.cacheDir, "temp"), "paste_share_file_temp")
        return File(vfsRoot, DIR_NAME)
    }

    fun store(context: Context, taskId: String, name: String, input: java.io.InputStream): String? {
        return try {
            val dir = File(directory(context), taskId)
            if (!dir.exists() && !dir.mkdirs()) return null
            val safe = name.replace(Regex("[\\\\/:*?\"<>|\\s]+"), "_").takeLast(48).ifBlank { "file" }
            val target = File(dir, System.currentTimeMillis().toString(36) + "_" + safe)
            input.use { source -> target.outputStream().use { source.copyTo(it) } }
            target.absolutePath
        } catch (t: Throwable) {
            XLog.w(TAG, "保存附件失败：${XLog.errorType(t)}")
            null
        }
    }

    fun cleanup(context: Context, tasks: List<ScheduledSendLogic.Task>) {
        val root = directory(context)
        if (!root.exists()) return
        val referenced = ScheduledSendLogic.referencedPaths(tasks)
        runCatching {
            root.walkBottomUp().forEach { entry ->
                if (entry.isFile && entry.absolutePath !in referenced) entry.delete()
                else if (entry.isDirectory && entry != root && entry.listFiles()?.isEmpty() == true) entry.delete()
            }
        }.onFailure { XLog.w(TAG, "清理附件失败：${XLog.errorType(it)}") }
    }
}

/** 定时任务状态、闹钟与到点派发。 */
internal class ScheduledSendRuntime(
        private val appContext: Context,
        private val config: ConfigSource,
        private val account: () -> String,
        private val store: (String) -> SharedPreferences?,
        private val host: ScheduledSendHost,
        private val notifier: ScheduledSendNotifier?,
        private val clock: () -> Long = System::currentTimeMillis
) {
    data class Snapshot(
            val enabled: Boolean = false,
            val tasks: List<ScheduledSendLogic.Task> = emptyList(),
            val status: String = ""
    )

    private val main = Handler(Looper.getMainLooper())
    private val mutableSnapshot = MutableStateFlow(Snapshot())
    val snapshot = mutableSnapshot.asStateFlow()

    private val lock = Any()
    private var owner = ""
    private var tasks = emptyList<ScheduledSendLogic.Task>()
    private var armedAt = 0L
    private var closed = false

    private fun enabled(): Boolean =
            FeatureSwitch.on(config, XConfig.KEY_SCHEDULED_SEND, XConfig.DEFAULT_SCHEDULED_SEND)

    fun start() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { start() }
            return
        }
        synchronized(lock) {
            reloadLocked(account().trim())
        }
        reconcile(clock())
    }

    /** 宿主账号、主界面或发送通道就绪后对账并安排下一次唤醒。 */
    fun onHostEvent() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { onHostEvent() }
            return
        }
        reconcile(clock())
    }

    fun onConfigChanged() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { onConfigChanged() }
            return
        }
        if (!enabled()) {
            cancelAlarm()
            publish()
            return
        }
        reconcile(clock())
    }

    fun saveTask(task: ScheduledSendLogic.Task, reschedule: Boolean = true): String? {
        if (Looper.myLooper() != Looper.getMainLooper()) return "请在界面中保存任务"
        val normalized = task.copy(
                targets = ScheduledSendLogic.normalizeTargets(task.targets),
                deliveries = emptyList(),
                segments = task.segments.map { segment ->
                    if (segment.isText) segment
                    else segment.copy(path = segment.path.trim(), name = segment.name.trim())
                },
                plan = ScheduledSendLogic.normalizePlan(task.plan),
                updatedAt = clock()
        )
        ScheduledSendLogic.validate(normalized)?.let { return it }
        val id = normalized.id.ifBlank { ScheduledSendLogic.newId(clock()) }
        synchronized(lock) {
            val old = tasks.firstOrNull { it.id == id }
            if (old?.pendingSlot?.let { it != 0L } == true) return "任务正在发送中，请稍后再试"
            if (old?.retrySlot?.let { it != 0L } == true) return "任务正在等待自动重试，请稍后再试"
            val same = old != null && old.targets == normalized.targets && old.segments == normalized.segments
            val finalTask = normalized.copy(
                    id = id,
                    createdAt = normalized.createdAt.takeIf { it > 0L } ?: clock(),
                    deliveries = if (same) old?.deliveries.orEmpty() else emptyList(),
                    retrySlot = 0L,
                    retryAt = 0L,
                    slotAttempts = 0,
                    status = if (same) old?.status ?: ScheduledSendLogic.Status.IDLE
                    else ScheduledSendLogic.Status.IDLE,
                    result = if (same) old?.result.orEmpty() else ""
            )
            val updated = if (old == null) {
                if (tasks.size >= ScheduledSendLogic.MAX_TASKS) return "定时任务最多 ${ScheduledSendLogic.MAX_TASKS} 个"
                tasks + finalTask
            } else tasks.map { if (it.id == id) finalTask else it }
            tasks = updated
            persistLocked()
            ScheduledSendFiles.cleanup(appContext, updated)
            publish()
            XLog.i(TAG, "已保存定时任务 ${finalTask.id}：${if (old == null) "新建" else "编辑"}，" +
                    "${finalTask.targets.size} 个会话，${finalTask.segments.size} 项内容")
        }
        if (reschedule) reschedule()
        return null
    }

    fun deleteTask(id: String): String? {
        synchronized(lock) {
            val target = tasks.firstOrNull { it.id == id } ?: return "任务不存在"
            if (target.pendingSlot != 0L) return "任务正在发送中，请稍后再试"
            tasks = tasks.filterNot { it.id == id }
            persistLocked()
            ScheduledSendFiles.cleanup(appContext, tasks)
            publish()
            XLog.i(TAG, "已删除定时任务 $id")
        }
        reschedule()
        return null
    }

    fun setTaskEnabled(id: String, enabled: Boolean) {
        synchronized(lock) {
            val target = tasks.firstOrNull { it.id == id } ?: return
            if (target.pendingSlot != 0L || target.retrySlot != 0L) return
            tasks = tasks.map { if (it.id == id) it.copy(enabled = enabled, updatedAt = clock()) else it }
            persistLocked()
            publish()
            XLog.i(TAG, "定时任务 $id 开关：${if (enabled) "开启" else "暂停"}")
        }
        reschedule()
    }

    /** 手动重试失败任务或立即发送一次，不受重试时长与自动重试次数限制。 */
    fun retry(id: String): String {
        if (Looper.myLooper() != Looper.getMainLooper()) return "请稍后重试"
        if (!enabled()) return "请先在设置中开启定时发送"
        if (!host.ready()) return "发送通道尚未就绪，请稍后再试"
        val task = synchronized(lock) { tasks.firstOrNull { it.id == id } } ?: return "任务不存在"
        if (task.pendingSlot != 0L) return "任务正在发送中"
        val slot = task.retrySlot.takeIf { it > 0L } ?: clock()
        XLog.i(TAG, "手动发送任务 $id：${task.targets.size} 个会话")
        val outcome = sendTask(task, slot, resume = true, manual = true)
        reschedule()
        return outcome
    }

    private fun reconcile(now: Long) {
        if (closed) return
        if (!enabled()) {
            cancelAlarm()
            publish()
            return
        }
        val currentAccount = account().trim()
        var recovery: ScheduledSendLogic.Reconcile? = null
        synchronized(lock) {
            if (owner != currentAccount) {
                reloadLocked(currentAccount)
            }
            if (owner.isNotEmpty()) {
                val reconciliation = ScheduledSendLogic.reconcile(tasks, now)
                if (reconciliation.changed) {
                    tasks = reconciliation.tasks
                    persistLocked()
                    recovery = reconciliation
                }
            }
        }
        recovery?.let { result ->
            result.interrupted.forEach { task -> notifier?.notifyFailure(task, task.result) }
            result.missed.forEach { task -> notifier?.notifyFailure(task, task.result) }
            XLog.w(TAG, "定时任务对账更新：中断 ${result.interrupted.size} 个，超时 ${result.missed.size} 个")
        }
        publish()
        dispatchDue(now)
    }

    private fun dispatchDue(now: Long) {
        if (closed) return
        if (!enabled()) return
        if (!host.ready()) {
            val hasDue = synchronized(lock) {
                tasks.any { ScheduledSendLogic.retryDue(it, now) > 0L || ScheduledSendLogic.dueSlot(it, now) > 0L }
            }
            if (hasDue) scheduleAlarmAt(now + READY_RETRY_MS) else scheduleNextAlarm(now)
            return
        }
        val processed = HashSet<String>()
        var guard = 0
        val limit = ScheduledSendLogic.MAX_TASKS * 2 + 8
        while (!closed && enabled() && guard++ < limit) {
            val pick = synchronized(lock) {
                val retries = tasks.asSequence()
                        .mapNotNull { task ->
                            val slot = ScheduledSendLogic.retryDue(task, now)
                            if (slot <= 0L) null else RetryPick(task, slot, task.retryAt)
                        }
                        .filter { "r:${it.task.id}:${it.slot}" !in processed }
                        .minByOrNull { it.at }
                val firsts = tasks.asSequence()
                        .mapNotNull { task ->
                            val slot = ScheduledSendLogic.dueSlot(task, now)
                            if (slot <= 0L) null else RetryPick(task, slot, slot)
                        }
                        .filter { "f:${it.task.id}:${it.slot}" !in processed }
                        .minByOrNull { it.at }
                when {
                    retries == null -> firsts?.let { it to true }
                    firsts == null -> retries to false
                    retries.at <= firsts.at -> retries to false
                    else -> firsts to true
                }
            } ?: break
            val (candidate, first) = pick
            val key = (if (first) "f:" else "r:") + "${candidate.task.id}:${candidate.slot}"
            if (!processed.add(key)) continue
            if (first) {
                sendTask(candidate.task, candidate.slot, resume = false, manual = false)
            } else {
                sendTask(candidate.task, candidate.slot, resume = true, manual = false)
            }
        }
        scheduleNextAlarm(clock())
    }

    private data class RetryPick(
            val task: ScheduledSendLogic.Task,
            val slot: Long,
            val at: Long
    )

    private fun sendTask(
            task: ScheduledSendLogic.Task,
            slot: Long,
            resume: Boolean,
            manual: Boolean
    ): String {
        if (!enabled()) return "定时发送已关闭"
        val currentAccount = account().trim()
        if (owner.isEmpty() || currentAccount != owner) return "登录账号已变化"
        val attempts = if (manual) 0 else if (resume && task.retrySlot == slot)
            task.slotAttempts + 1 else 1
        val previous = if (resume) task.deliveries.associateBy { it.talker } else emptyMap()
        val sending = if (resume) ScheduledSendLogic.pendingTargets(task) else task.targets
        val sendingIds = sending.map { it.talker }.toSet()
        val initial = task.targets.map { target ->
            if (target.talker in sendingIds) {
                ScheduledSendLogic.Delivery(target.talker, ScheduledSendLogic.Status.IDLE, "",
                        previous[target.talker]?.sentSegments ?: 0)
            } else previous[target.talker] ?: ScheduledSendLogic.Delivery(target.talker)
        }
        var current = task.copy(
                pendingSlot = slot,
                retrySlot = 0L,
                retryAt = 0L,
                slotAttempts = attempts,
                status = ScheduledSendLogic.Status.PROCESSING,
                result = "",
                updatedAt = clock(),
                deliveries = initial
        )
        synchronized(lock) {
            if (tasks.none { it.id == task.id }) return "任务已删除"
            tasks = tasks.map { if (it.id == task.id) current else it }
            persistLocked()
            publish()
        }
        val ordered = ScheduledSendLogic.ordered(current.segments)
        XLog.i(TAG, "开始发送任务 ${task.id}: ${sending.size} 个会话")
        for (target in sending) {
            val begin = (previous[target.talker]?.sentSegments ?: 0).coerceIn(0, ordered.size)
            var completed = begin
            current = current.copy(deliveries = current.deliveries.map { delivery ->
                if (delivery.talker == target.talker)
                    delivery.copy(status = ScheduledSendLogic.Status.PROCESSING, result = "")
                else delivery
            })
            synchronized(lock) {
                tasks = tasks.map { if (it.id == current.id) current else it }
                publish()
            }
            val outcome = runCatching {
                host.send(target.talker, ordered, begin) { count ->
                    completed = count
                    synchronized(lock) {
                        current = current.copy(deliveries = current.deliveries.map { delivery ->
                            if (delivery.talker == target.talker) delivery.copy(sentSegments = count)
                            else delivery
                        })
                        tasks = tasks.map { if (it.id == current.id) current else it }
                        publish()
                    }
                }
            }.getOrElse { Result.failure(it) }
            val message = outcome.fold({ it }, { it.message?.takeIf(String::isNotBlank) ?: "发送失败" })
            if (outcome.isFailure) {
                XLog.w(TAG, "会话 ${target.name.ifBlank { target.talker }} 发送失败（任务 ${task.id}）：$message")
            }
            current = current.copy(deliveries = current.deliveries.map { delivery ->
                if (delivery.talker == target.talker) delivery.copy(
                        status = if (outcome.isSuccess) ScheduledSendLogic.Status.SUCCESS
                        else ScheduledSendLogic.Status.FAILED,
                        result = message,
                        sentSegments = if (outcome.isSuccess) 0 else completed
                ) else delivery
            })
            synchronized(lock) {
                tasks = tasks.map { if (it.id == current.id) current else it }
                persistLocked()
                publish()
            }
        }
        val now = clock()
        val (status, result) = ScheduledSendLogic.summarize(current.targets, current.deliveries)
        val window = ScheduledSendLogic.RETRY_WINDOW_MS
        val maxAttempts = ScheduledSendLogic.MAX_ATTEMPTS
        val waitRetry = !manual && status != ScheduledSendLogic.Status.SUCCESS &&
                current.enabled && attempts < maxAttempts && now <= slot + window
        if (waitRetry) {
            val waiting = current.copy(
                    pendingSlot = 0L,
                    retrySlot = slot,
                    retryAt = ScheduledSendLogic.scheduleRetryAt(now, slot, window),
                    slotAttempts = attempts,
                    status = status,
                    result = "$result，等待自动重试",
                    updatedAt = now
            )
            synchronized(lock) {
                tasks = tasks.map { if (it.id == task.id) waiting else it }
                persistLocked()
                publish()
            }
            XLog.w(TAG, "定时发送未全部成功 ${waiting.id}：$result，" +
                    "计划 ${ScheduledSendLogic.formatTime(waiting.retryAt)} 自动重试")
            return waiting.result
        }
        val finished = current.copy(
                pendingSlot = 0L,
                lastSlot = maxOf(current.lastSlot, slot),
                retrySlot = 0L,
                retryAt = 0L,
                slotAttempts = 0,
                status = status,
                result = result,
                updatedAt = now
        )
        synchronized(lock) {
            tasks = tasks.map { if (it.id == task.id) finished else it }
            persistLocked()
            publish()
        }
        if (status != ScheduledSendLogic.Status.SUCCESS) {
            notifier?.notifyFailure(finished, finished.result)
            XLog.w(TAG, "定时发送失败 ${finished.id}: ${finished.result}")
        } else {
            XLog.i(TAG, "定时发送完成 ${finished.id}: ${finished.result}")
        }
        return if (status == ScheduledSendLogic.Status.SUCCESS)
            if (result.startsWith("已发送")) result else "已发送：$result"
        else finished.result
    }

    private fun reloadLocked(newOwner: String) {
        owner = newOwner
        tasks = if (newOwner.isEmpty()) emptyList() else
            ScheduledSendLogic.decode(store(newOwner)?.getString(TASKS_KEY, null))
        if (newOwner.isNotEmpty()) ScheduledSendFiles.cleanup(appContext, tasks)
    }

    private fun persistLocked() {
        if (owner.isEmpty()) return
        runCatching {
            store(owner)?.edit()?.putString(TASKS_KEY, ScheduledSendLogic.encode(tasks))?.commit()
        }.onFailure { XLog.w(TAG, "任务保存失败：${XLog.errorType(it)}") }
    }

    private fun publish() {
        mutableSnapshot.value = Snapshot(
                enabled = enabled(),
                tasks = synchronized(lock) { tasks },
                status = if (enabled() && owner.isEmpty()) "未获取到当前账号" else ""
        )
    }

    private fun reschedule() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { reschedule() }
            return
        }
        if (closed || !enabled()) {
            cancelAlarm()
            return
        }
        dispatchDue(clock())
    }

    private fun scheduleNextAlarm(now: Long) {
        if (closed || !enabled()) {
            cancelAlarm()
            return
        }
        val next = ScheduledSendLogic.nextAlarmAt(tasks, now)
        if (next <= 0L) {
            cancelAlarm()
            return
        }
        scheduleAlarmAt(next)
    }

    private fun scheduleAlarmAt(scheduledAt: Long) {
        if (closed || !enabled()) {
            cancelAlarm()
            return
        }
        if (scheduledAt == armedAt) return
        val scheduled = runCatching {
            val intent = Intent().apply {
                setClassName(appContext.packageName, WECHAT_LAUNCHER)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(EXTRA_ALARM, true)
            }
            val pending = PendingIntent.getActivity(appContext, ALARM_REQUEST_CODE, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val alarm = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return@runCatching false
            val exact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                    runCatching { alarm.canScheduleExactAlarms() }.getOrDefault(false)
            if (exact) {
                try {
                    alarm.setAlarmClock(AlarmManager.AlarmClockInfo(scheduledAt, pending), pending)
                    return@runCatching true
                } catch (_: Throwable) {
                }
                try {
                    alarm.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, scheduledAt, pending)
                    return@runCatching true
                } catch (_: Throwable) {
                }
            }
            try {
                alarm.set(AlarmManager.RTC_WAKEUP, scheduledAt, pending)
                true
            } catch (_: Throwable) {
                false
            }
        }.getOrDefault(false)
        if (scheduled) {
            armedAt = scheduledAt
            XLog.i(TAG, "已安排下一次定时发送：${ScheduledSendLogic.formatTime(scheduledAt)}")
        } else {
            armedAt = 0L
            XLog.w(TAG, "安排定时唤醒失败：${ScheduledSendLogic.formatTime(scheduledAt)}")
        }
    }

    private fun cancelAlarm() {
        if (armedAt == 0L) return
        armedAt = 0L
        runCatching {
            val intent = Intent().setClassName(appContext.packageName, WECHAT_LAUNCHER)
            val pending = PendingIntent.getActivity(appContext, ALARM_REQUEST_CODE, intent,
                    PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE) ?: return
            (appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager)?.cancel(pending)
        }
    }

    fun close() {
        closed = true
        cancelAlarm()
        notifier?.clear()
    }

    companion object {
        const val EXTRA_ALARM = "x_scheduled_send_alarm"
        const val EXTRA_OPEN = "x_open_scheduled_send"
        private const val READY_RETRY_MS = 15_000L
    }
}
