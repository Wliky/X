package com.x.feature.wechat

import com.x.feature.wechat.ScheduledSendLogic.Delivery
import com.x.feature.wechat.ScheduledSendLogic.Plan
import com.x.feature.wechat.ScheduledSendLogic.Repeat
import com.x.feature.wechat.ScheduledSendLogic.Segment
import com.x.feature.wechat.ScheduledSendLogic.SegmentKind
import com.x.feature.wechat.ScheduledSendLogic.Status
import com.x.feature.wechat.ScheduledSendLogic.Target
import com.x.feature.wechat.ScheduledSendLogic.Task
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 定时发送的计划计算、重试、对账与序列化单测。 */
class ScheduledSendLogicTest {

    private val zone: ZoneId = ZoneId.of("UTC")
    private val window = ScheduledSendLogic.RETRY_WINDOW_MS

    private fun at(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int = 0): Long =
            LocalDateTime.of(year, month, day, hour, minute, second).atZone(zone).toInstant().toEpochMilli()

    private fun task(
            plan: Plan,
            enabled: Boolean = true,
            lastSlot: Long = 0L,
            pendingSlot: Long = 0L,
            status: Status = Status.IDLE,
            segments: List<Segment> = listOf(Segment(SegmentKind.TEXT, text = "hi")),
            targets: List<Target> = listOf(Target("alice", "Alice")),
            deliveries: List<Delivery> = emptyList(),
            retrySlot: Long = 0L,
            retryAt: Long = 0L,
            slotAttempts: Int = 0
    ) = Task(id = "t1", targets = targets, segments = segments, plan = plan, enabled = enabled,
            lastSlot = lastSlot, pendingSlot = pendingSlot, status = status, deliveries = deliveries,
            retrySlot = retrySlot, retryAt = retryAt, slotAttempts = slotAttempts)

    @Test
    fun `单次任务到点且在窗口内才发送`() {
        val slot = at(2026, 1, 1, 9, 0)
        val item = task(Plan(Repeat.ONCE, onceAt = slot))
        assertEquals(0L, ScheduledSendLogic.dueSlot(item, slot - 1_000L, zone))
        assertEquals(slot, ScheduledSendLogic.dueSlot(item, slot, zone))
        assertEquals(slot, ScheduledSendLogic.dueSlot(item, slot + window, zone))
        assertEquals(0L, ScheduledSendLogic.dueSlot(item, slot + window + 1L, zone))
        assertEquals(0L, ScheduledSendLogic.dueSlot(item.copy(lastSlot = slot), slot + 1_000L, zone))
        assertEquals(0L, ScheduledSendLogic.dueSlot(item.copy(pendingSlot = slot), slot + 1_000L, zone))
        assertEquals(0L, ScheduledSendLogic.dueSlot(item.copy(enabled = false), slot, zone))
    }

    @Test
    fun `重复任务只补最近一个过期槽位`() {
        val plan = Plan(Repeat.DAILY, times = listOf(9 * 3600, 18 * 3600))
        val item = task(plan, lastSlot = at(2026, 1, 1, 9, 0))
        val morning = at(2026, 1, 1, 9, 0)
        val evening = at(2026, 1, 1, 18, 0)
        assertEquals(evening, ScheduledSendLogic.latestSlotAtOrBefore(item, evening + 60_000L, zone))
        assertEquals(morning, ScheduledSendLogic.latestSlotAtOrBefore(item, evening - 1L, zone))
        assertEquals(evening, ScheduledSendLogic.dueSlot(item, evening + window, zone))
        assertEquals(0L, ScheduledSendLogic.dueSlot(item, evening + window + 1L, zone))
    }

    @Test
    fun `每秒精度参与每日与每周槽位计算`() {
        val daily = Plan(Repeat.DAILY, times = listOf(9 * 3600 + 30 * 60 + 15))
        val slot = at(2026, 1, 1, 9, 30, 15)
        assertEquals(slot, ScheduledSendLogic.latestSlotAtOrBefore(task(daily), slot + 50L, zone))
        assertEquals(0L, ScheduledSendLogic.latestSlotAtOrBefore(task(daily), slot - 1L, zone))
        val monday = at(2026, 1, 5, 9, 0, 30)
        val plan = Plan(Repeat.WEEKLY, times = listOf(9 * 3600 + 30), weekdays = setOf(1, 3))
        assertEquals(monday, ScheduledSendLogic.latestSlotAtOrBefore(task(plan), monday + 60_000L, zone))
        val next = ScheduledSendLogic.nextSlotAfter(task(plan), monday + 60_000L, zone)
        assertEquals(at(2026, 1, 7, 9, 0, 30), next)
        assertEquals(at(2026, 1, 12, 9, 0, 30),
                ScheduledSendLogic.nextSlotAfter(task(plan), at(2026, 1, 8, 9, 0), zone))
    }

    @Test
    fun `重试时间在窗口内间隔一分钟且临近结束立即执行`() {
        val slot = at(2026, 1, 1, 9, 0)
        assertEquals(slot + 70_000L,
                ScheduledSendLogic.scheduleRetryAt(slot + 10_000L, slot, window))
        assertEquals(slot + 300_000L,
                ScheduledSendLogic.scheduleRetryAt(slot + 240_000L, slot, window))
        val nearEnd = slot + 250_000L
        assertEquals(nearEnd, ScheduledSendLogic.scheduleRetryAt(nearEnd, slot, window))
    }

    @Test
    fun `等待重试的任务到达重试时间且未超窗才触发`() {
        val slot = at(2026, 1, 1, 9, 0)
        val plan = Plan(Repeat.ONCE, onceAt = slot)
        val waiting = task(plan, retrySlot = slot, retryAt = slot + 60_000L, slotAttempts = 1, status = Status.FAILED)
        assertEquals(0L, ScheduledSendLogic.retryDue(waiting, slot + 59_999L))
        assertEquals(slot, ScheduledSendLogic.retryDue(waiting, slot + 60_000L))
        assertEquals(slot, ScheduledSendLogic.retryDue(waiting, slot + window))
        assertEquals(0L, ScheduledSendLogic.retryDue(waiting, slot + window + 1L))
        assertEquals(0L, ScheduledSendLogic.retryDue(waiting.copy(enabled = false), slot + 60_000L))
        assertEquals(0L, ScheduledSendLogic.retryDue(waiting.copy(pendingSlot = slot), slot + 60_000L))
        assertEquals(0L, ScheduledSendLogic.dueSlot(waiting, slot + 1_000L, zone))
    }

    @Test
    fun `启动对账把中断任务安排在窗口内自动重试`() {
        val slot = at(2026, 1, 1, 9, 0)
        val item = task(Plan(Repeat.ONCE, onceAt = slot), pendingSlot = slot,
                status = Status.PROCESSING, slotAttempts = 1,
                targets = listOf(Target("alice"), Target("bob")),
                deliveries = listOf(Delivery("alice", Status.PROCESSING), Delivery("bob", Status.IDLE)))
        val now = slot + 1_000L
        val result = ScheduledSendLogic.reconcile(listOf(item), now, zone)
        assertTrue(result.changed)
        val restored = result.tasks.single()
        assertEquals(Status.FAILED, restored.status)
        assertEquals(0L, restored.lastSlot)
        assertEquals(0L, restored.pendingSlot)
        assertEquals(slot, restored.retrySlot)
        assertEquals(now + 60_000L, restored.retryAt)
        assertEquals(1, restored.slotAttempts)
        assertEquals(Status.FAILED, restored.deliveries[0].status)
        assertEquals(Status.IDLE, restored.deliveries[1].status)
        assertTrue(result.interrupted.isEmpty())
        assertTrue(result.missed.isEmpty())
        assertEquals(0L, ScheduledSendLogic.dueSlot(restored, now, zone))
    }

    @Test
    fun `中断任务达到重试次数或超窗后不再自动重发`() {
        val slot = at(2026, 1, 1, 9, 0)
        val plan = Plan(Repeat.ONCE, onceAt = slot)
        val exhausted = task(plan, pendingSlot = slot, slotAttempts = 2, status = Status.PROCESSING)
        val finalResult = ScheduledSendLogic.reconcile(listOf(exhausted), slot + 1_000L, zone)
        val restored = finalResult.tasks.single()
        assertEquals(Status.FAILED, restored.status)
        assertEquals(slot, restored.lastSlot)
        assertEquals(0L, restored.retrySlot)
        assertEquals(1, finalResult.interrupted.size)
        assertEquals(0L, ScheduledSendLogic.dueSlot(restored, slot + 1_000L, zone))

        val tooLate = task(plan, pendingSlot = slot, slotAttempts = 1, status = Status.PROCESSING)
        val lateResult = ScheduledSendLogic.reconcile(listOf(tooLate), slot + window + 1L, zone)
        assertEquals(0L, lateResult.tasks.single().retrySlot)
        assertEquals(slot, lateResult.tasks.single().lastSlot)
        assertEquals(1, lateResult.interrupted.size)
    }

    @Test
    fun `等待重试超窗后终结并通知`() {
        val slot = at(2026, 1, 1, 9, 0)
        val waiting = task(Plan(Repeat.ONCE, onceAt = slot), retrySlot = slot,
                retryAt = slot + 60_000L, slotAttempts = 1, status = Status.FAILED)
        val result = ScheduledSendLogic.reconcile(listOf(waiting), slot + window + 1L, zone)
        val missed = result.tasks.single()
        assertTrue(result.changed)
        assertEquals(Status.FAILED, missed.status)
        assertEquals(slot, missed.lastSlot)
        assertEquals(0L, missed.retrySlot)
        assertEquals("已超过重试时长，未自动重试", missed.result)
        assertEquals(1, result.missed.size)
        assertEquals(0L, ScheduledSendLogic.dueSlot(missed, slot + window + 1L, zone))
    }

    @Test
    fun `超过窗口的槽位只消耗不发送`() {
        val slot = at(2026, 1, 1, 9, 0)
        val item = task(Plan(Repeat.ONCE, onceAt = slot))
        val result = ScheduledSendLogic.reconcile(listOf(item), slot + window + 1L, zone)
        assertTrue(result.changed)
        val missed = result.tasks.single()
        assertEquals(Status.FAILED, missed.status)
        assertEquals(slot, missed.lastSlot)
        assertEquals(1, result.missed.size)
        assertEquals(0L, ScheduledSendLogic.dueSlot(missed, slot + window + 1L, zone))
        val repeating = task(Plan(Repeat.DAILY, times = listOf(9 * 3600)))
        val daily = ScheduledSendLogic.reconcile(listOf(repeating), slot + window + 1L, zone)
        assertEquals(Status.IDLE, daily.tasks.single().status)
        assertTrue(daily.missed.isEmpty())
    }

    @Test
    fun `下一次唤醒取重试与计划槽位的最早时间`() {
        val base = at(2026, 1, 1, 8, 0)
        val once = task(Plan(Repeat.ONCE, onceAt = at(2026, 1, 1, 10, 0)))
        val daily = task(Plan(Repeat.DAILY, times = listOf(9 * 3600)), lastSlot = at(2026, 1, 1, 9, 0))
        assertEquals(at(2026, 1, 1, 10, 0), ScheduledSendLogic.nextAlarmAt(listOf(once, daily), base, zone))
        val retrySlot = at(2026, 1, 1, 9, 0)
        val waiting = task(Plan(Repeat.ONCE, onceAt = retrySlot), retrySlot = retrySlot,
                retryAt = retrySlot + 60_000L, slotAttempts = 1, status = Status.FAILED)
        assertEquals(retrySlot + 60_000L,
                ScheduledSendLogic.nextAlarmAt(listOf(waiting, once), retrySlot, zone))
        assertEquals(0L, ScheduledSendLogic.nextAlarmAt(listOf(daily.copy(enabled = false)), base, zone))
    }

    @Test
    fun `校验规则覆盖会话内容与计划`() {
        val future = at(2026, 1, 1, 9, 0)
        val valid = task(Plan(Repeat.ONCE, onceAt = future))
        assertNull(ScheduledSendLogic.validate(valid))
        assertNotNull(ScheduledSendLogic.validate(valid.copy(targets = emptyList())))
        assertNotNull(ScheduledSendLogic.validate(valid.copy(targets = listOf(Target(" ")))))
        assertNotNull(ScheduledSendLogic.validate(valid.copy(targets = listOf(Target("a"), Target("a")))))
        assertNotNull(ScheduledSendLogic.validate(valid.copy(targets = List(ScheduledSendLogic.MAX_TARGETS + 1) { Target("t$it") })))
        assertNull(ScheduledSendLogic.validate(valid.copy(targets = List(ScheduledSendLogic.MAX_TARGETS) { Target("t$it") })))
        assertNotNull(ScheduledSendLogic.validate(valid.copy(segments = emptyList())))
        assertNotNull(ScheduledSendLogic.validate(valid.copy(segments = listOf(Segment(SegmentKind.TEXT, text = "  ")))))
        assertNotNull(ScheduledSendLogic.validate(valid.copy(segments = listOf(Segment(SegmentKind.MEDIA)))))
        assertNotNull(ScheduledSendLogic.validate(valid.copy(plan = Plan(Repeat.ONCE, onceAt = 0L))))
        assertNotNull(ScheduledSendLogic.validate(valid.copy(plan = Plan(Repeat.DAILY))))
        assertNotNull(ScheduledSendLogic.validate(valid.copy(plan = Plan(Repeat.WEEKLY, times = listOf(540)))))
        assertNull(ScheduledSendLogic.validate(valid.copy(
                plan = Plan(Repeat.WEEKLY, times = listOf(540), weekdays = setOf(1)))))
    }

    @Test
    fun `自动重试固定为五分钟内一次`() {
        assertEquals(5, ScheduledSendLogic.RETRY_WINDOW_MINUTES)
        assertEquals(300_000L, ScheduledSendLogic.RETRY_WINDOW_MS)
        assertEquals(1, ScheduledSendLogic.AUTO_RETRIES)
        assertEquals(2, ScheduledSendLogic.MAX_ATTEMPTS)
    }

    @Test
    fun `发送顺序文字在前附件保持相对顺序`() {
        val image = Segment(SegmentKind.MEDIA, path = "/tmp/a.jpg", name = "a.jpg")
        val text1 = Segment(SegmentKind.TEXT, text = "one")
        val file = Segment(SegmentKind.FILE, path = "/tmp/b.txt", name = "b.txt")
        val text2 = Segment(SegmentKind.TEXT, text = "two")
        assertEquals(listOf(text1, text2, image, file), ScheduledSendLogic.ordered(listOf(image, text1, file, text2)))
    }

    @Test
    fun `任务编码解码保持字段与秒级计划`() {
        val slot = at(2026, 1, 1, 9, 0, 30)
        val original = Task(
                id = "abc",
                targets = listOf(Target("123@chatroom", "群聊"), Target("alice", "Alice")),
                segments = listOf(
                        Segment(SegmentKind.TEXT, text = "文字\n换行"),
                        Segment(SegmentKind.MEDIA, path = "/data/a.png", name = "a.png"),
                        Segment(SegmentKind.MEDIA, path = "/data/e.gif", name = "e.gif"),
                        Segment(SegmentKind.MEDIA, path = "/data/v.mp4", name = "v.mp4"),
                        Segment(SegmentKind.FILE, path = "/data/f.pdf", name = "f.pdf")
                ),
                plan = Plan(Repeat.WEEKLY, times = listOf(60, 32415), weekdays = setOf(1, 3, 5)),
                enabled = false,
                createdAt = 100L,
                lastSlot = slot,
                pendingSlot = 0L,
                retrySlot = 0L,
                retryAt = 0L,
                slotAttempts = 0,
                status = Status.PARTIAL,
                result = "成功 1/2 个会话",
                updatedAt = 200L,
                deliveries = listOf(
                        Delivery("123@chatroom", Status.SUCCESS, "已发送 2 项", 0),
                        Delivery("alice", Status.FAILED, "文件发送失败", 1)
                )
        )
        val decoded = ScheduledSendLogic.decode(ScheduledSendLogic.encode(listOf(original))).single()
        assertEquals(original, decoded)
        assertTrue(ScheduledSendLogic.decode("bad json").isEmpty())
        assertTrue(ScheduledSendLogic.decode(null).isEmpty())
        assertTrue(ScheduledSendLogic.decode("""[{"id":"x","talker":"a"}]""").isEmpty())
    }

    @Test
    fun `多会话结果汇总区分全部成功部分失败与全部失败`() {
        val targets = listOf(Target("a", "A"), Target("b", "B"))
        assertEquals(Status.SUCCESS to "已发送 2 个会话", ScheduledSendLogic.summarize(targets, listOf(
                Delivery("a", Status.SUCCESS, "已发送 1 项"), Delivery("b", Status.SUCCESS, "已发送 1 项"))))
        assertEquals(Status.PARTIAL to "成功 1/2 个会话", ScheduledSendLogic.summarize(targets, listOf(
                Delivery("a", Status.SUCCESS, "已发送 1 项"), Delivery("b", Status.FAILED, "失败"))))
        assertEquals(Status.FAILED to "成功 0/2 个会话", ScheduledSendLogic.summarize(targets, listOf(
                Delivery("a", Status.FAILED, "失败"), Delivery("b", Status.FAILED, "失败"))))
        val single = listOf(Target("a"))
        assertEquals(Status.SUCCESS to "已发送 2 项", ScheduledSendLogic.summarize(single, listOf(
                Delivery("a", Status.SUCCESS, "已发送 2 项"))))
        assertEquals(Status.FAILED to "发送失败", ScheduledSendLogic.summarize(single, listOf(
                Delivery("a", Status.FAILED, ""))))
    }

    @Test
    fun `重试只补发未成功会话且全部成功时重新发送全部`() {
        val targets = listOf(Target("a"), Target("b"), Target("c"))
        val plan = Plan(Repeat.ONCE, onceAt = at(2026, 1, 1, 9, 0))
        val partial = task(plan, targets = targets, deliveries = listOf(
                Delivery("a", Status.SUCCESS, "已发送 1 项"),
                Delivery("b", Status.FAILED, "失败"),
                Delivery("c", Status.IDLE)))
        assertEquals(listOf(Target("b"), Target("c")), ScheduledSendLogic.pendingTargets(partial))
        assertEquals(targets, ScheduledSendLogic.pendingTargets(task(plan, targets = targets)))
        val allDone = task(plan, targets = targets,
                deliveries = targets.map { Delivery(it.talker, Status.SUCCESS, "已发送 1 项") })
        assertEquals(targets, ScheduledSendLogic.pendingTargets(allDone))
        assertEquals(targets, ScheduledSendLogic.pendingTargets(partial.copy(deliveries = emptyList())))
    }

    @Test
    fun `会话列表去空白去重并保留名称`() {
        assertEquals(listOf(Target("a", "A"), Target("b", "")),
                ScheduledSendLogic.normalizeTargets(listOf(
                        Target(" a ", " A "), Target("b", ""), Target("a", "A2"), Target("  ", "x"))))
    }

    @Test
    fun `附件引用路径只包含非文字段的路径`() {
        val tasks = listOf(
                task(Plan(), segments = listOf(
                        Segment(SegmentKind.TEXT, text = "hi"),
                        Segment(SegmentKind.MEDIA, path = "/a.jpg"),
                        Segment(SegmentKind.FILE, path = " /b.txt ")
                )),
                task(Plan(), segments = listOf(Segment(SegmentKind.MEDIA, path = "/a.jpg")))
        )
        assertEquals(setOf("/a.jpg", "/b.txt"), ScheduledSendLogic.referencedPaths(tasks))
    }

    @Test
    fun `选择器按文件名与类型区分媒体附件`() {
        assertTrue(ScheduledSendLogic.isMediaFile("photo.JPG", null))
        assertTrue(ScheduledSendLogic.isMediaFile("clip.mp4", "application/octet-stream"))
        assertTrue(ScheduledSendLogic.isMediaFile("noext", "image/png"))
        assertTrue(ScheduledSendLogic.isMediaFile("noext", "video/mp4"))
        assertTrue(!ScheduledSendLogic.isMediaFile("report.pdf", "application/pdf"))
        assertTrue(!ScheduledSendLogic.isMediaFile("notes.txt", null))
        assertTrue(ScheduledSendLogic.isVideoName("movie.MOV"))
        assertTrue(!ScheduledSendLogic.isVideoName("image.jpg"))
    }

    @Test
    fun `计划摘要统一显示秒`() {
        val zone = ZoneId.of("UTC")
        val daily = Plan(Repeat.DAILY, times = listOf(9 * 3600 + 5 * 60 + 7))
        assertEquals("每天 09:05:07", ScheduledSendLogic.planSummary(daily, zone))
        val weekly = Plan(Repeat.WEEKLY, times = listOf(23 * 3600 + 59 * 60 + 59), weekdays = setOf(1, 7))
        assertEquals("每周 一、日 23:59:59", ScheduledSendLogic.planSummary(weekly, zone))
        val once = Plan(Repeat.ONCE, onceAt = at(2026, 1, 1, 9, 0, 30))
        assertEquals("单次 2026-01-01 09:00:30", ScheduledSendLogic.planSummary(once, zone))
        assertEquals("09:05:07", ScheduledSendLogic.formatSecondOfDay(9 * 3600 + 5 * 60 + 7))
    }
}
