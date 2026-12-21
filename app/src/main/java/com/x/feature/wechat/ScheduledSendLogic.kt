package com.x.feature.wechat

import java.time.Instant
import java.time.ZoneId
import org.json.JSONArray
import org.json.JSONObject

/** 定时发送任务的数据模型、计划计算与序列化。 */
internal object ScheduledSendLogic {

    const val RETRY_WINDOW_MINUTES = 5
    const val RETRY_WINDOW_MS = RETRY_WINDOW_MINUTES * 60_000L
    const val RETRY_INTERVAL_MS = 60_000L
    const val AUTO_RETRIES = 1
    const val MAX_ATTEMPTS = 1 + AUTO_RETRIES
    const val SECONDS_PER_DAY = 86_400
    const val MAX_TEXT_LENGTH = 20_000
    const val MAX_TASKS = 100
    const val MAX_SEGMENTS = 20
    const val MAX_TARGETS = 50

    enum class SegmentKind(val key: String, val label: String) {
        TEXT("text", "文字"),
        MEDIA("media", "媒体"),
        FILE("file", "文件")
    }

    data class Segment(
            val kind: SegmentKind,
            val text: String = "",
            val path: String = "",
            val name: String = ""
    ) {
        val isText: Boolean get() = kind == SegmentKind.TEXT
    }

    enum class Repeat(val key: String, val label: String) {
        ONCE("once", "单次"),
        DAILY("daily", "每天"),
        WEEKLY("weekly", "每周")
    }

    data class Plan(
            val repeat: Repeat = Repeat.ONCE,
            val onceAt: Long = 0L,
            val times: List<Int> = emptyList(),
            val weekdays: Set<Int> = emptySet()
    )

    enum class Status(val label: String) {
        IDLE("等待发送"),
        PROCESSING("发送中"),
        SUCCESS("已发送"),
        PARTIAL("部分失败"),
        FAILED("发送失败")
    }

    /** 定时任务的发送对象。 */
    data class Target(val talker: String, val name: String = "")

    /** 单个会话的发送结果与进度。 */
    data class Delivery(
            val talker: String,
            val status: Status = Status.IDLE,
            val result: String = "",
            val sentSegments: Int = 0
    )

    data class Task(
            val id: String,
            val targets: List<Target> = emptyList(),
            val segments: List<Segment> = emptyList(),
            val plan: Plan = Plan(),
            val enabled: Boolean = true,
            val createdAt: Long = 0L,
            val lastSlot: Long = 0L,
            val pendingSlot: Long = 0L,
            val retrySlot: Long = 0L,
            val retryAt: Long = 0L,
            val slotAttempts: Int = 0,
            val status: Status = Status.IDLE,
            val result: String = "",
            val updatedAt: Long = 0L,
            val deliveries: List<Delivery> = emptyList()
    ) {
        val multi: Boolean get() = targets.size > 1
    }

    data class Reconcile(
            val tasks: List<Task>,
            val changed: Boolean,
            val interrupted: List<Task> = emptyList(),
            val missed: List<Task> = emptyList()
    )

    fun ordered(segments: List<Segment>): List<Segment> =
            segments.filter { it.isText } + segments.filterNot { it.isText }

    /** 附件是否为图片或视频。 */
    fun isMediaFile(name: String, mime: String?): Boolean {
        if (mime?.startsWith("image/") == true || mime?.startsWith("video/") == true) return true
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in IMAGE_EXTENSIONS || ext in VIDEO_EXTENSIONS
    }

    /** 文件名是否指向视频。 */
    fun isVideoName(name: String): Boolean =
            name.substringAfterLast('.', "").lowercase() in VIDEO_EXTENSIONS

    private val IMAGE_EXTENSIONS = setOf(
            "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "avif"
    )
    private val VIDEO_EXTENSIONS = setOf("mp4", "mov", "mkv", "avi", "3gp", "webm", "m4v", "ts", "flv", "wmv")

    fun scheduleRetryAt(now: Long, slot: Long, windowMs: Long = RETRY_WINDOW_MS): Long {
        val windowEnd = slot + windowMs
        return if (windowEnd - now < RETRY_INTERVAL_MS) now.coerceAtMost(windowEnd)
        else (now + RETRY_INTERVAL_MS).coerceAtMost(windowEnd)
    }

    fun normalizePlan(plan: Plan): Plan = when (plan.repeat) {
        Repeat.ONCE -> Plan(repeat = Repeat.ONCE, onceAt = plan.onceAt)
        Repeat.DAILY -> Plan(repeat = Repeat.DAILY,
                times = plan.times.filter { it in 0 until SECONDS_PER_DAY }.distinct().sorted())
        Repeat.WEEKLY -> Plan(repeat = Repeat.WEEKLY,
                times = plan.times.filter { it in 0 until SECONDS_PER_DAY }.distinct().sorted(),
                weekdays = plan.weekdays.filter { it in 1..7 }.toSet())
    }

    fun normalizeTargets(targets: List<Target>): List<Target> =
            targets.map { Target(it.talker.trim(), it.name.trim()) }
                    .filter { it.talker.isNotEmpty() }
                    .distinctBy { it.talker }

    /** 本次需要发送的会话：存在成功会话时只补发未成功的，否则发送全部。 */
    fun pendingTargets(task: Task): List<Target> {
        val byTalker = task.deliveries.associateBy { it.talker }
        val keep = task.targets.any { byTalker[it.talker]?.status == Status.SUCCESS } &&
                task.targets.any { byTalker[it.talker]?.status != Status.SUCCESS }
        return if (keep) task.targets.filter { byTalker[it.talker]?.status != Status.SUCCESS }
        else task.targets
    }

    /** 汇总各会话投递结果：全部成功为已发送，部分成功为部分失败，全部失败为发送失败。 */
    fun summarize(targets: List<Target>, deliveries: List<Delivery>): Pair<Status, String> {
        if (targets.isEmpty()) return Status.IDLE to ""
        val byTalker = deliveries.associateBy { it.talker }
        val total = targets.size
        val succeeded = targets.count { byTalker[it.talker]?.status == Status.SUCCESS }
        return when {
            succeeded == total -> Status.SUCCESS to
                    if (total == 1) byTalker[targets.first().talker]?.result?.ifBlank { "已发送" } ?: "已发送"
                    else "已发送 $total 个会话"
            succeeded == 0 -> Status.FAILED to
                    if (total == 1) byTalker[targets.first().talker]?.result?.ifBlank { "发送失败" } ?: "发送失败"
                    else "成功 0/$total 个会话"
            else -> Status.PARTIAL to "成功 $succeeded/$total 个会话"
        }
    }

    fun validate(task: Task): String? {
        if (task.targets.isEmpty()) return "请选择会话"
        if (task.targets.size > MAX_TARGETS) return "会话不能超过 $MAX_TARGETS 个"
        if (task.targets.any { it.talker.isBlank() }) return "请选择会话"
        if (task.targets.map { it.talker }.distinct().size != task.targets.size) return "会话不能重复"
        if (task.segments.isEmpty()) return "请添加要发送的内容"
        if (task.segments.size > MAX_SEGMENTS) return "内容段不能超过 $MAX_SEGMENTS 条"
        if (task.segments.none { it.isText } && task.segments.all { it.path.isBlank() }) return "请添加要发送的内容"
        for (segment in task.segments) {
            if (segment.isText) {
                if (segment.text.isBlank()) return "文字内容不能为空"
                if (segment.text.length > MAX_TEXT_LENGTH) return "单段文字不能超过 20000 字"
            } else if (segment.path.isBlank()) {
                return "${segment.kind.label}附件尚未选择"
            }
        }
        val plan = normalizePlan(task.plan)
        when (plan.repeat) {
            Repeat.ONCE -> if (plan.onceAt <= 0L) return "请选择发送时间"
            Repeat.DAILY -> if (plan.times.isEmpty()) return "请至少添加一个发送时间"
            Repeat.WEEKLY -> {
                if (plan.times.isEmpty()) return "请至少添加一个发送时间"
                if (plan.weekdays.isEmpty()) return "请至少选择一天"
            }
        }
        return null
    }

    /** 严格晚于 after 的下一个计划槽位，没有则返回 0。 */
    fun nextSlotAfter(task: Task, after: Long, zone: ZoneId = ZoneId.systemDefault()): Long {
        val plan = normalizePlan(task.plan)
        return when (plan.repeat) {
            Repeat.ONCE -> if (plan.onceAt > after) plan.onceAt else 0L
            Repeat.DAILY -> nextByDay(plan, after, zone, 2) { false }
            Repeat.WEEKLY -> nextByDay(plan, after, zone, 8) { it.value !in plan.weekdays }
        }
    }

    private fun nextByDay(
            plan: Plan, after: Long, zone: ZoneId, maxOffset: Int, skip: (java.time.DayOfWeek) -> Boolean
    ): Long {
        if (plan.times.isEmpty()) return 0L
        val start = Instant.ofEpochMilli(after).atZone(zone).toLocalDate()
        for (offset in 0 until maxOffset) {
            val date = start.plusDays(offset.toLong())
            if (skip(date.dayOfWeek)) continue
            val base = date.atStartOfDay(zone).toInstant().toEpochMilli()
            for (second in plan.times) {
                val slot = base + second * 1_000L
                if (slot > after) return slot
            }
        }
        return 0L
    }

    /** 最晚于 now 的最近计划槽位，只取当天结束前的时刻。 */
    private fun latestByDay(
            plan: Plan, now: Long, zone: ZoneId, maxOffset: Int, skip: (java.time.DayOfWeek) -> Boolean
    ): Long {
        if (plan.times.isEmpty()) return 0L
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        for (offset in 0..maxOffset) {
            val date = today.minusDays(offset.toLong())
            if (skip(date.dayOfWeek)) continue
            val base = date.atStartOfDay(zone).toInstant().toEpochMilli()
            val dayEnd = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            for (second in plan.times.asReversed()) {
                val slot = base + second * 1_000L
                if (slot in 1..now && slot < dayEnd) return slot
            }
        }
        return 0L
    }

    /** 不晚于 now 的最近计划槽位，没有则返回 0。 */
    fun latestSlotAtOrBefore(task: Task, now: Long, zone: ZoneId = ZoneId.systemDefault()): Long {
        val plan = normalizePlan(task.plan)
        return when (plan.repeat) {
            Repeat.ONCE -> if (plan.onceAt in 1..now) plan.onceAt else 0L
            Repeat.DAILY -> latestByDay(plan, now, zone, 0) { false }
            Repeat.WEEKLY -> latestByDay(plan, now, zone, 7) { it.value !in plan.weekdays }
        }
    }

    /** 等待自动重试的槽位，到达重试时间且仍在窗口内时返回槽位。 */
    fun retryDue(task: Task, now: Long): Long {
        if (!task.enabled || task.pendingSlot != 0L) return 0L
        val slot = task.retrySlot
        if (slot <= 0L || slot <= task.lastSlot) return 0L
        if (task.retryAt <= 0L || now < task.retryAt) return 0L
        if (now - slot > RETRY_WINDOW_MS) return 0L
        return slot
    }

    /** 当前应首次发送的槽位：仅取最近一个已到点且仍在窗口内的槽位。 */
    fun dueSlot(task: Task, now: Long, zone: ZoneId = ZoneId.systemDefault()): Long {
        if (!task.enabled || task.pendingSlot != 0L) return 0L
        val latest = latestSlotAtOrBefore(task, now, zone)
        if (latest <= 0L || latest <= task.lastSlot) return 0L
        if (task.retrySlot != 0L) return 0L
        if (now - latest > RETRY_WINDOW_MS) return 0L
        return latest
    }

    /** 启动对账：中断的槽位在窗口内安排一次自动重试，超窗口只消耗并通知。 */
    fun reconcile(tasks: List<Task>, now: Long, zone: ZoneId = ZoneId.systemDefault()): Reconcile {
        val interrupted = ArrayList<Task>()
        val missed = ArrayList<Task>()
        var changed = false
        val next = tasks.map { task ->
            var current = task
            if (current.pendingSlot != 0L) {
                val slot = current.pendingSlot
                val attempts = current.slotAttempts.coerceAtLeast(1)
                val deliveries = current.deliveries.map { delivery ->
                    if (delivery.status == Status.PROCESSING)
                        delivery.copy(status = Status.FAILED, result = "发送过程被中断")
                    else delivery
                }
                val base = current.copy(pendingSlot = 0L, deliveries = deliveries, updatedAt = now)
                if (base.enabled && attempts < MAX_ATTEMPTS && now <= slot + RETRY_WINDOW_MS) {
                    current = base.copy(
                            retrySlot = slot,
                            retryAt = scheduleRetryAt(now, slot),
                            slotAttempts = attempts,
                            status = Status.FAILED,
                            result = "发送过程被中断，等待自动重试"
                    )
                } else {
                    current = base.copy(
                            lastSlot = maxOf(base.lastSlot, slot),
                            retrySlot = 0L,
                            retryAt = 0L,
                            slotAttempts = 0,
                            status = Status.FAILED,
                            result = "发送过程被中断，未自动重发"
                    )
                    interrupted.add(current)
                }
                changed = true
            }
            if (current.retrySlot != 0L) {
                val slot = current.retrySlot
                when {
                    slot <= current.lastSlot -> {
                        current = current.copy(retrySlot = 0L, retryAt = 0L, slotAttempts = 0)
                        changed = true
                    }
                    !current.enabled -> {
                        current = current.copy(
                                lastSlot = maxOf(current.lastSlot, slot),
                                pendingSlot = 0L,
                                retrySlot = 0L,
                                retryAt = 0L,
                                slotAttempts = 0,
                                status = Status.FAILED,
                                result = current.result.ifBlank { "发送失败" },
                                updatedAt = now
                        )
                        changed = true
                    }
                    now - slot > RETRY_WINDOW_MS -> {
                        current = current.copy(
                                lastSlot = maxOf(current.lastSlot, slot),
                                pendingSlot = 0L,
                                retrySlot = 0L,
                                retryAt = 0L,
                                slotAttempts = 0,
                                status = Status.FAILED,
                                result = "已超过重试时长，未自动重试",
                                updatedAt = now
                        )
                        missed.add(current)
                        changed = true
                    }
                }
            }
            if (current.enabled && current.pendingSlot == 0L && current.retrySlot == 0L) {
                val latest = latestSlotAtOrBefore(current, now, zone)
                if (latest > current.lastSlot && now - latest > RETRY_WINDOW_MS) {
                    val missedOnce = current.plan.repeat == Repeat.ONCE &&
                            current.status != Status.SUCCESS && current.status != Status.FAILED
                    current = current.copy(
                            lastSlot = latest,
                            status = if (missedOnce) Status.FAILED else current.status,
                            result = if (missedOnce) "已超过 $RETRY_WINDOW_MINUTES 分钟重试时长，未发送"
                            else current.result,
                            updatedAt = now
                    )
                    if (missedOnce) missed.add(current)
                    changed = true
                }
            }
            current
        }
        return Reconcile(next, changed, interrupted, missed)
    }

    fun nextAlarmAt(tasks: List<Task>, now: Long, zone: ZoneId = ZoneId.systemDefault()): Long =
            tasks.asSequence()
                    .filter { it.enabled && it.pendingSlot == 0L }
                    .mapNotNull { task ->
                        val retry = if (task.retrySlot > task.lastSlot && task.retrySlot > 0L &&
                                task.retryAt > 0L &&
                                task.retryAt <= task.retrySlot + RETRY_WINDOW_MS)
                            task.retryAt.coerceAtLeast(now) else 0L
                        val next = nextSlotAfter(task, maxOf(now, task.lastSlot), zone)
                        listOf(retry, next).filter { it > 0L }.minOrNull()
                    }
                    .minOrNull() ?: 0L

    fun referencedPaths(tasks: List<Task>): Set<String> =
            tasks.flatMap { task -> task.segments }
                    .filterNot { it.isText }
                    .map { it.path.trim() }
                    .filter { it.isNotEmpty() }
                    .toSet()

    fun planSummary(plan: Plan, zone: ZoneId = ZoneId.systemDefault()): String {
        val normalized = normalizePlan(plan)
        return when (normalized.repeat) {
            Repeat.ONCE -> if (normalized.onceAt > 0L) "单次 " + formatTime(normalized.onceAt, zone) else "单次"
            Repeat.DAILY -> "每天 " + normalized.times.joinToString("、") { formatSecondOfDay(it) }
            Repeat.WEEKLY -> "每周 " + normalized.weekdays.sorted().joinToString("、") { weekdayLabel(it) } +
                    " " + normalized.times.joinToString("、") { formatSecondOfDay(it) }
        }
    }

    fun formatTime(at: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        val time = Instant.ofEpochMilli(at).atZone(zone)
        return "%04d-%02d-%02d %02d:%02d:%02d".format(
                time.year, time.monthValue, time.dayOfMonth, time.hour, time.minute, time.second
        )
    }

    fun formatSecondOfDay(second: Int): String =
            "%02d:%02d:%02d".format(second / 3600, (second / 60) % 60, second % 60)

    fun weekdayLabel(day: Int): String = when (day) {
        1 -> "一"
        2 -> "二"
        3 -> "三"
        4 -> "四"
        5 -> "五"
        6 -> "六"
        else -> "日"
    }

    fun encode(tasks: List<Task>): String {
        val root = JSONArray()
        for (task in tasks) {
            val row = JSONObject()
            row.put("id", task.id)
            row.put("enabled", task.enabled)
            row.put("createdAt", task.createdAt)
            row.put("lastSlot", task.lastSlot)
            row.put("pendingSlot", task.pendingSlot)
            row.put("status", task.status.name)
            row.put("result", task.result)
            row.put("updatedAt", task.updatedAt)
            row.put("retrySlot", task.retrySlot)
            row.put("retryAt", task.retryAt)
            row.put("slotAttempts", task.slotAttempts)
            val targets = JSONArray()
            for (target in task.targets) {
                val item = JSONObject()
                item.put("talker", target.talker)
                item.put("name", target.name)
                targets.put(item)
            }
            row.put("targets", targets)
            val deliveries = JSONArray()
            for (delivery in task.deliveries) {
                val item = JSONObject()
                item.put("talker", delivery.talker)
                item.put("status", delivery.status.name)
                item.put("result", delivery.result)
                item.put("sentSegments", delivery.sentSegments)
                deliveries.put(item)
            }
            row.put("deliveries", deliveries)
            val plan = normalizePlan(task.plan)
            row.put("repeat", plan.repeat.key)
            row.put("onceAt", plan.onceAt)
            row.put("times", JSONArray(plan.times))
            row.put("weekdays", JSONArray(plan.weekdays.sorted()))
            val segments = JSONArray()
            for (segment in task.segments) {
                val item = JSONObject()
                item.put("kind", segment.kind.key)
                item.put("text", segment.text)
                item.put("path", segment.path)
                item.put("name", segment.name)
                segments.put(item)
            }
            row.put("segments", segments)
            root.put(row)
        }
        return root.toString()
    }

    fun decode(raw: String?): List<Task> {
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            val root = JSONArray(raw)
            val rows = ArrayList<Task>()
            for (index in 0 until root.length()) {
                val row = root.optJSONObject(index) ?: continue
                val id = row.optString("id").trim()
                if (id.isEmpty()) continue
                val targets = row.optJSONArray("targets")?.let { array ->
                    (0 until array.length()).mapNotNull { position ->
                        val item = array.optJSONObject(position) ?: return@mapNotNull null
                        val talker = item.optString("talker").trim()
                        if (talker.isEmpty()) return@mapNotNull null
                        Target(talker, item.optString("name"))
                    }
                }.orEmpty()
                if (targets.isEmpty()) continue
                val deliveries = row.optJSONArray("deliveries")?.let { array ->
                    (0 until array.length()).mapNotNull { position ->
                        val item = array.optJSONObject(position) ?: return@mapNotNull null
                        val talker = item.optString("talker").trim()
                        if (talker.isEmpty()) return@mapNotNull null
                        Delivery(
                                talker = talker,
                                status = Status.entries.firstOrNull { it.name == item.optString("status") }
                                        ?: Status.IDLE,
                                result = item.optString("result"),
                                sentSegments = item.optInt("sentSegments")
                        )
                    }
                }.orEmpty()
                val repeat = Repeat.entries.firstOrNull { it.key == row.optString("repeat") } ?: Repeat.ONCE
                val times = row.optJSONArray("times")?.let { array ->
                    (0 until array.length()).map { array.optInt(it) }
                }.orEmpty()
                val weekdays = row.optJSONArray("weekdays")?.let { array ->
                    (0 until array.length()).map { array.optInt(it) }.toSet()
                }.orEmpty()
                val segments = row.optJSONArray("segments")?.let { array ->
                    (0 until array.length()).mapNotNull { position ->
                        val item = array.optJSONObject(position) ?: return@mapNotNull null
                        val kind = SegmentKind.entries.firstOrNull { it.key == item.optString("kind") }
                                ?: return@mapNotNull null
                        Segment(kind, item.optString("text"), item.optString("path"), item.optString("name"))
                    }
                }.orEmpty()
                rows.add(Task(
                        id = id,
                        targets = targets,
                        segments = segments,
                        plan = normalizePlan(Plan(repeat, row.optLong("onceAt"), times, weekdays)),
                        enabled = row.optBoolean("enabled", true),
                        createdAt = row.optLong("createdAt"),
                        lastSlot = row.optLong("lastSlot"),
                        pendingSlot = row.optLong("pendingSlot"),
                        retrySlot = row.optLong("retrySlot"),
                        retryAt = row.optLong("retryAt"),
                        slotAttempts = row.optInt("slotAttempts"),
                        status = Status.entries.firstOrNull { it.name == row.optString("status") } ?: Status.IDLE,
                        result = row.optString("result"),
                        updatedAt = row.optLong("updatedAt"),
                        deliveries = deliveries
                ))
            }
            rows.distinctBy { it.id }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun newId(now: Long = System.currentTimeMillis()): String = "s" + now.toString(36) + "-" +
            kotlin.random.Random.nextLong(0x100000L, 0xFFFFFFFL).toString(36)
}
