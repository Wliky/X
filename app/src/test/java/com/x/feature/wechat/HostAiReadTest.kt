package com.x.feature.wechat

import android.content.ContentValues
import android.database.Cursor
import com.x.feature.FeatureContext
import com.x.ai.AiReplyBatch
import com.x.ai.AiReplyTarget
import com.x.ai.AiTimeRange
import com.x.hook.HookManager
import io.github.libxposed.api.XposedInterface
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy

class HostAiReadTest {
    data class Row(val id: Long, val at: Long, val outgoing: Boolean = false, val text: String = "文字", val type: Int = 1,
                   val talker: String = "friend", val mediaPath: String = "")
    class Message
    class NativeContacts {
        companion object {
            @JvmStatic fun excluded(): HashSet<String> = hashSetOf("native_helper")
            @JvmStatic fun invisible(id: String): Boolean = id.startsWith("hidden_")
        }
    }
    class NativeNames {
        companion object {
            @JvmStatic fun display(id: String, group: String?): String = when {
                id == "named" -> "  备注 名称  "
                id == "member" && group == "group@chatroom" -> "群昵称"
                else -> id
            }
        }
    }
    class Database {
        val tables = linkedMapOf("message" to emptyList<Row>())
        var afterRead: () -> Unit = {}
        var broken = ""
        var conversations = emptyList<List<Any>>()
        val roomData = mutableMapOf<String, ByteArray>()
        var lastSql = ""
        fun update(table: String, values: ContentValues, where: String, args: Array<String>): Int = error("只读任务不应写入")
        fun query(sql: String, args: Array<String>): Cursor {
            lastSql = sql
            if (sql.contains("FROM chatroom WHERE chatroomname=?")) {
                return cursor(roomData[args.single()]?.let { listOf(listOf(it)) }.orEmpty(), afterRead)
            }
            if (sql.contains("sqlite_master")) return cursor(tables.keys.map { listOf(it) })
            if (sql.contains("FROM rconversation")) return cursor(conversations, afterRead)
            if (sql.startsWith("SELECT type,verifyFlag,")) return cursor(conversations.filter { it[0] == args.first() }.map { listOf(it[2], it[3], it[4]) }, afterRead)
            if (sql.startsWith("SELECT coalesce")) return cursor(conversations.filter { it[0] == args.first() }.map { listOf(it[1]) }, afterRead)
            val table = sql.substringAfter("FROM ").substringBefore(" WHERE")
            check(table != broken) { "分表不可读" }
            val textOnly = sql.contains("AND type=1")
            val replyContent = sql.contains("(type & 65535) IN (1,3,49)")
            val limit = if (sql.contains("LIMIT ")) sql.substringAfterLast("LIMIT ").toInt() else Int.MAX_VALUE
            val ids = if (sql.contains("msgId IN (")) sql.substringAfter("msgId IN (").substringBefore(')').split(',').map { it.toLong() } else null
            val bounded = sql.contains(" AND msgId<=?")
            val paged = sql.contains("AND (createTime>?")
            val replyPaged = sql.contains("AND (createTime<? OR (createTime=? AND msgId<?))")
            val replyContext = replyContent && sql.contains("(createTime<? OR (createTime<=? AND msgId<=?)")
            val replySince = replyContent && sql.contains(" AND createTime>=?")
            val outgoingSince = sql.contains("AND isSend=1 AND (createTime>=?")
            val offset = if (replySince) 5 else 4
            val filtered = tables.getValue(table).filter { it.talker == args.first() && (!textOnly || it.type == 1) &&
                    (!replyContent || it.type and 65535 in listOf(1, 3, 49)) &&
                    (!sql.contains("AND isSend=1") || it.outgoing) &&
                    (!outgoingSince || it.at >= args[1].toLong() || it.at < args[2].toLong() && it.at >= args[3].toLong()) &&
                    (ids == null || it.id in ids) &&
                    (if (replyContent) !replySince || it.at >= args[4].toLong() else !sql.contains("AND createTime<=?") || it.at in args[1].toLong()..args[2].toLong()) &&
                    (!replyPaged || it.at < args[offset].toLong() || it.at == args[offset + 1].toLong() && it.id < args[offset + 2].toLong()) &&
                    (!bounded || it.id <= args[3].toLong()) &&
                    (!paged || it.at > args[4].toLong() || it.at == args[5].toLong() && it.id > args[6].toLong()) &&
                    (!replyContext || it.at < args[1].toLong() || it.at <= args[2].toLong() && it.id <= args[3].toLong()) }
            val order = when {
                sql.contains("ORDER BY msgId DESC") -> compareByDescending<Row> { it.id }
                sql.contains("ORDER BY createTime ASC") -> compareBy<Row> { it.at }.thenBy { it.id }
                else -> compareByDescending<Row> { it.at }.thenByDescending { it.id }
            }
            val rows = filtered.sortedWith(order).take(limit)
            val values = rows.map { row -> if (sql.startsWith("SELECT msgId,createTime,isSend,content,type")) listOf(row.id, row.at, if (row.outgoing) 1 else 0, row.text, row.type, row.mediaPath)
                else if (textOnly) listOf(row.id, row.at, if (row.outgoing) 1 else 0, row.text)
                else if (ids != null) listOf(row.id, row.at, row.type, if (row.outgoing) 1 else 0, row.text)
                else listOf(row.id, row.at, row.type, if (row.outgoing) 1 else 0) }
            return cursor(values, afterRead)
        }

        private fun cursor(values: List<List<Any>>, close: () -> Unit = {}): Cursor {
            var position = -1
            return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Cursor::class.java)) { _, method, args ->
                when (method.name) {
                    "moveToFirst" -> { position = 0; values.isNotEmpty() }
                    "moveToNext" -> { position++; position < values.size }
                    "isNull" -> false
                    "getBlob" -> values[position][args!![0] as Int] as ByteArray
                    "getString" -> values[position][args!![0] as Int].toString()
                    "getLong" -> (values[position][args!![0] as Int] as Number).toLong()
                    "getInt" -> (values[position][args!![0] as Int] as Number).toInt()
                    "close" -> { close(); null }
                    else -> error("Unexpected cursor call: ${method.name}")
                }
            } as Cursor
        }
    }
    class Storage(@JvmField val database: Database) {
        fun identity(talker: String, id: Long): Message = Message()
    }
    private class Setup(nativeNames: Boolean = false) {
        val db = Database()
        var owner = "self"
        val api: HostWriteApi
        init {
            val framework = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(XposedInterface::class.java)) { _, _, _ -> error("不安装钩子") } as XposedInterface
            val identity = Storage::class.java.getDeclaredMethod("identity", String::class.java, java.lang.Long.TYPE)
            val context = FeatureContext(HookManager(framework, "test"), FakeConfig(), mapOf("message_identity" to listOf(identity),
                    "ai_contact_exclusions" to listOf(NativeContacts::class.java.getDeclaredMethod("excluded")),
                    "ai_contact_invisible" to listOf(NativeContacts::class.java.getDeclaredMethod("invisible", String::class.java))) +
                    if (nativeNames) mapOf("display_name" to listOf(NativeNames::class.java.getDeclaredMethod("display", String::class.java, String::class.java))) else emptyMap(), javaClass.classLoader!!)
            val storage = Storage(db)
            api = HostWriteApi(context, { storage }, { owner })
        }
    }

    @Test fun groupPickerExcludesFriendsDeletedAndSystemContacts() {
        val s = Setup()
        s.db.conversations = listOf(
                listOf("friend", "好友", 3, 0, 0), listOf("a@chatroom", "甲", 3, 0, 0),
                listOf("hidden_b@chatroom", "乙", 3, 0, 0), listOf("deleted@chatroom", "丙", 3, 0, 1))
        assertEquals(listOf("a@chatroom"), s.api.aiConversations("self", groupsOnly = true).map { it.id })
        assertTrue(s.db.lastSql.contains("FROM rconversation WHERE username LIKE '%@chatroom'"))
        assertEquals(listOf("a@chatroom", "friend"), s.api.aiConversations("self", contacts = true).map { it.id }.sorted())
    }

    @Test fun `仅使用当前群的邀请信息且不复用旧查询或旧账号`() {
        val s = Setup()
        val group = "current@chatroom"
        s.db.roomData[group] = byteArrayOf(10, 6, 10, 1, 97, 34, 1, 98)
        s.db.conversations = listOf(listOf("b", "好友备注"))
        assertEquals("好友备注", s.api.groupMemberInviter("self", group, "a").label)
        assertEquals("无记录", s.api.groupMemberInviter("self", "other@chatroom", "a").label)
        s.db.roomData[group] = byteArrayOf(10, 6, 10, 1, 97, 34, 1, 99)
        assertEquals("c", s.api.groupMemberInviter("self", group, "a").label)
        s.db.afterRead = { s.owner = "other" }
        assertThrows(IllegalStateException::class.java) { s.api.groupMemberInviter("self", group, "a") }
    }

    @Test fun `总结名称先用与防撤回相同的宿主备注或群昵称`() {
        val s = Setup(nativeNames = true)
        assertEquals("备注 名称", s.api.aiName("self", "named"))
        assertEquals("群昵称", s.api.aiName("self", "member", "group@chatroom"))
        assertEquals("", s.db.lastSql)
    }

    @Test fun `宿主显示名未就绪时回退联系人名称并保留空格和完整内容`() {
        val s = Setup(nativeNames = true)
        val name = "好友 名称 " + "很长的昵称".repeat(12)
        s.db.conversations = listOf(listOf("friend", name, 3, 0, 0))
        assertEquals(name, s.api.aiName("self", "friend"))
        assertEquals("unknown", s.api.aiName("self", "unknown"))
    }

    @Test fun `会话选择器与总结标题使用同一宿主显示名`() {
        val s = Setup(nativeNames = true)
        s.db.conversations = listOf(listOf("named", "旧联系人名", 3, 0, 0))
        assertEquals("备注 名称", s.api.aiConversations("self").single().name)
    }

    @Test fun `取名过程中切号会拒绝旧账号的联系人结果`() {
        val s = Setup()
        s.db.conversations = listOf(listOf("friend", "好友", 3, 0, 0))
        s.db.afterRead = { s.owner = "other" }
        assertTrue(runCatching { s.api.aiName("self", "friend") }.isFailure)
    }

    @Test fun `跨全部消息分表读取最近文字并排除其它会话`() {
        val s = Setup()
        s.db.tables["message"] = listOf(Row(1, 10), Row(100, 100, talker = "other"), Row(101, 101, type = 3))
        for (id in 2L..20L) s.db.tables["message_$id"] = listOf(Row(id, id * 10))
        s.db.tables["message_fts"] = listOf(Row(999, 999))
        val messages = s.api.aiMessages("self", "friend", 10)
        assertEquals((11L..20L).toList(), messages.map { it.id })
        assertEquals(200_000L, messages.last().at)
    }

    @Test fun `同编号在分表存在不同正文时拒绝猜测`() {
        val s = Setup()
        s.db.tables["message"] = listOf(Row(1, 10, text = "原文"))
        s.db.tables["message_2"] = listOf(Row(1, 10, text = "另一条"))
        assertTrue(runCatching { s.api.aiMessages("self", "friend", 10) }.isFailure)
    }

    @Test fun `完全相同的跨表记录只纳入一次`() {
        val s = Setup()
        s.db.tables["message"] = listOf(Row(1, 10))
        s.db.tables["message_2"] = listOf(Row(1, 10))
        assertEquals(1, s.api.aiMessages("self", "friend", 10).size)
    }

    @Test fun `发送前检查能发现最近的非文字消息`() {
        val s = Setup()
        s.db.tables["message"] = listOf(Row(1, 10))
        assertTrue(s.api.aiCanReply("self", "friend", 1))
        s.db.tables["message_2"] = listOf(Row(2, 20, outgoing = true, type = 3))
        assertFalse(s.api.aiCanReply("self", "friend", 1))
        assertFalse(s.api.aiCanReply("self", "friend", 2))
    }

    @Test fun `读取中切换账号会丢弃结果`() {
        val s = Setup()
        s.db.tables["message"] = listOf(Row(1, 10))
        s.db.afterRead = { s.owner = "other" }
        assertTrue(runCatching { s.api.aiMessages("self", "friend", 10) }.isFailure)
        s.owner = "self"
        assertFalse(s.api.aiCanReply("self", "friend", 1))
    }

    @Test fun `某个消息分表失败时不使用不完整上下文发送`() {
        val s = Setup()
        s.db.tables["message"] = listOf(Row(1, 10))
        s.db.tables["message_2"] = listOf(Row(2, 20))
        s.db.broken = "message_2"
        assertTrue(runCatching { s.api.aiMessages("self", "friend", 10) }.isFailure)
        assertTrue(runCatching { s.api.aiCanReply("self", "friend", 1) }.isFailure)
    }

    @Test fun `没有消息表或当前账号不符时拒绝读取`() {
        val s = Setup()
        assertTrue(runCatching { s.api.aiMessages("other", "friend", 10) }.isFailure)
        s.db.tables.clear()
        assertTrue(runCatching { s.api.aiMessages("self", "friend", 10) }.isFailure)
        assertTrue(runCatching { s.api.aiCanReply("self", "friend", 1) }.isFailure)
    }

    @Test fun `选择器只返回普通好友和群聊并排除服务会话`() {
        val s = Setup()
        s.db.conversations = listOf(
                listOf("friend", "好友", 3, 0, 0), listOf("stranger", "陌生人", 2, 0, 0),
                listOf("verified", "认证账号", 3, 24, 0), listOf("notifymessage", "通知", 3, 0, 0),
                listOf("group@chatroom", "群聊", 3, 0, 0)
        )
        val conversations = s.api.aiConversations("self")
        assertEquals(setOf("friend", "group@chatroom"), conversations.map { it.id }.toSet())
        assertTrue(conversations.all { it.canAutoReply })
    }

    @Test fun `联系人列表超过一百条仍能选择后面的好友`() {
        val s = Setup()
        s.db.conversations = (1..500).map { listOf("friend$it", "好友$it", 3, 0, 0) } + listOf(listOf("gh_brand", "公众号", 3, 0, 0))
        assertEquals(500, s.api.aiConversations("self", contacts = true).size)
        assertFalse(s.db.lastSql.contains("LIMIT"))
        assertTrue(s.db.lastSql.contains("UNION SELECT username FROM rcontact"))
    }

    @Test fun `群里后续普通文字图片不影响原提及校验`() {
        val s = Setup()
        val now = 1_800_000_000_000L
        val batch = AiReplyBatch(listOf(AiReplyTarget(1, now, "alice", "@我 问题")))
        s.db.tables["message"] = listOf(Row(1, now, text = "alice:\n@我 问题", talker = "group@chatroom")) +
                (2L..100L).map { Row(it, now + it * 1000, type = if (it % 2 == 0L) 1 else 3, talker = "group@chatroom") }
        assertTrue(s.api.aiCanReply("self", "group@chatroom", batch))
        s.db.tables["message_2"] = listOf(Row(101, now + 101_000, outgoing = true, type = 3, talker = "group@chatroom"))
        assertFalse(s.api.aiCanReply("self", "group@chatroom", batch))
    }

    @Test fun `群提及被撤回或内容修改后拒绝发送`() {
        val s = Setup()
        val now = 1_800_000_000_000L
        val batch = AiReplyBatch(listOf(AiReplyTarget(1, now, "alice", "问题")))
        s.db.tables["message"] = listOf(Row(1, now, text = "alice:\n另一条", talker = "group@chatroom"))
        assertFalse(s.api.aiCanReply("self", "group@chatroom", batch))
        s.db.tables["message"] = listOf(Row(1, now, text = "alice:\n问题", type = 10000, talker = "group@chatroom"))
        assertFalse(s.api.aiCanReply("self", "group@chatroom", batch))
        s.db.tables["message"] = emptyList()
        assertFalse(s.api.aiCanReply("self", "group@chatroom", batch))
    }

    @Test fun `回复上下文固定到提问不被繁忙群的新聊天挤掉`() {
        val s = Setup()
        val now = 1_800_000_000_000L
        s.db.tables["message"] = (1L..100L).map { Row(it, now + it * 1000, talker = "group@chatroom") }
        val context = s.api.aiReplyMessages("self", "group@chatroom", AiReplyTarget(10, now + 10_000))
        assertEquals(10L, context.last().id)
        assertFalse(context.any { it.id > 10 })
    }

    @Test fun `图片上下文保留微信媒体路径且不丢图片后的问题`() {
        val s = Setup()
        val now = 1_800_000_000_000L
        s.db.tables["message"] = listOf(
                Row(1, now, text = "<msg><img md5=\"0123456789abcdef0123456789abcdef\"/></msg>", type = 3,
                        mediaPath = "THUMBNAIL_DIRPATH://th_local_image"),
                Row(2, now + 1000, text = "这张图是什么"))
        val messages = s.api.aiReplyMessages("self", "friend", AiReplyTarget(2, now + 1000), 10)
        assertEquals(listOf(1L, 2L), messages.map { it.id })
        assertEquals("THUMBNAIL_DIRPATH://th_local_image", messages.first().mediaPath)
    }

    @Test fun `聊天总结含时间边界和媒体类型且排除其它会话`() {
        val s = Setup()
        val now = System.currentTimeMillis()
        val range = AiTimeRange(now - 3_600_000, now)
        s.db.tables["message"] = listOf(Row(1, range.start - 1), Row(2, range.start), Row(3, range.end), Row(4, range.end + 1),
                Row(5, range.start + 100, type = 3), Row(6, range.start + 200, talker = "other"))
        val actual = s.api.aiSummaryMessages("self", "friend", range)
        assertEquals(listOf(2L, 5L, 3L), actual.map { it.id })
        assertEquals(3, actual[1].type)
    }

    @Test fun `时间范围仍校验但长消息完整保留`() {
        val s = Setup()
        val now = System.currentTimeMillis()
        assertTrue(runCatching { s.api.aiSummaryMessages("self", "friend", AiTimeRange.recent(721, now)) }.isFailure)
        s.db.tables["message"] = listOf(Row(1, now, text = "x".repeat(32_001)))
        assertEquals("x".repeat(32_001), s.api.aiSummaryMessages("self", "friend", AiTimeRange.recent(1, now)).single().text)
    }

    @Test fun `宿主系统排除隐藏删除屏蔽规则在列表和发送检查一致`() {
        val s = Setup()
        s.db.conversations = listOf(listOf("friend", "好友", 3, 0, 0), listOf("native_helper", "宿主助手", 3, 0, 0),
                listOf("hidden_friend", "隐藏", 3, 0, 0), listOf("deleted", "已删除", 3, 0, 1),
                listOf("blocked", "已屏蔽", 3 or 8, 0, 0), listOf("hidden_type", "隐藏类型", 3 or 32, 0, 0),
                listOf("message_fold", "折叠消息", 3, 0, 0))
        assertEquals(listOf("friend"), s.api.aiConversations("self", true).map { it.id })
        for (row in s.db.conversations) assertEquals(row[0].toString(), row[0] == "friend", s.api.aiConversationAllowed("self", row[0] as String))
    }

    @Test fun `同一秒内较早的本人消息不误取消后来的群提问`() {
        val s = Setup()
        val now = 1_800_000_000_000L
        val batch = AiReplyBatch(listOf(AiReplyTarget(10, now, "alice", "问题")))
        val question = Row(10, now + 700, text = "alice:\n问题", talker = "group@chatroom")
        s.db.tables["message"] = listOf(Row(9, now + 500, outgoing = true, talker = "group@chatroom"), question)
        assertTrue(s.api.aiCanReply("self", "group@chatroom", batch))
        s.db.tables["message"] = listOf(question, Row(11, now + 900, outgoing = true, talker = "group@chatroom"))
        assertFalse(s.api.aiCanReply("self", "group@chatroom", batch))
    }

    @Test fun `秒级旧消息时间下仍核对后续手动回复`() {
        val s = Setup()
        val now = 1_800_000_000_000L
        val batch = AiReplyBatch(listOf(AiReplyTarget(1, now, text = "问题")))
        s.db.tables["message"] = listOf(Row(1, now, text = "问题"))
        assertTrue(s.api.aiCanReply("self", "friend", batch))
        s.db.tables["message"] = listOf(Row(1, now, text = "问题"), Row(2, now / 1000 + 2, outgoing = true))
        assertFalse(s.api.aiCanReply("self", "friend", batch))
    }

    @Test fun `三十天总结可完整读取起止边界`() {
        val s = Setup()
        val range = AiTimeRange.recent(720)
        s.db.tables["message"] = listOf(Row(1, range.start), Row(2, range.end))
        assertEquals(listOf(1L, 2L), s.api.aiSummaryMessages("self", "friend", range).map { it.id })
    }

    @Test fun `私聊新来信不取消前一条且模块回复不算手动回复`() {
        val s = Setup()
        val now = 1_800_000_000_000L
        val first = AiReplyBatch(listOf(AiReplyTarget(1, now, text = "问题1")))
        val second = AiReplyBatch(listOf(AiReplyTarget(2, now + 1000, text = "问题2")))
        s.db.tables["message"] = listOf(Row(1, now, text = "问题1"), Row(2, now + 1000, text = "问题2"))
        assertTrue(s.api.aiCanReply("self", "friend", first))
        s.db.tables["message"] = s.db.tables.getValue("message") + Row(3, now + 2000, outgoing = true, text = "自动回复")
        assertTrue(s.api.aiCanReply("self", "friend", second, setOf(3)))
        assertFalse(s.api.aiCanReply("self", "friend", second))
        s.db.tables["message"] = s.db.tables.getValue("message") + Row(4, now + 3000, outgoing = true, text = "手动回复")
        assertFalse(s.api.aiCanReply("self", "friend", second, setOf(3)))
    }

    @Test fun `长队列中较早的手动回复不会被较新的模块回复遮住`() {
        val s = Setup()
        val now = 1_800_000_000_000L
        val batch = AiReplyBatch(listOf(AiReplyTarget(1, now, text = "问题")))
        val ids = (3L..700L).toSet()
        s.db.tables["message"] = listOf(Row(1, now, text = "问题")) + ids.map { Row(it, now + it * 1000, outgoing = true) }
        assertTrue(s.api.aiCanReply("self", "friend", batch, ids))
        s.db.tables["message"] = s.db.tables.getValue("message") + Row(2, now + 1000, outgoing = true)
        assertFalse(s.api.aiCanReply("self", "friend", batch, ids))
    }

    @Test fun `总结跨表分页读取超过两千条及同毫秒边界不遗漏或重复`() {
        val s = Setup()
        val now = System.currentTimeMillis()
        val rows = (1L..2600L).map { Row(it, now - 5000 + it / 600, text = "内容$it") }
        s.db.tables["message"] = rows.filter { it.id % 2 == 0L }
        s.db.tables["message_2"] = rows.filter { it.id % 2 != 0L } + rows[1]
        val actual = s.api.aiSummarySequence("self", "friend", AiTimeRange.recent(24, now)).toList()
        assertEquals((1L..2600L).toList(), actual.map { it.id })
        assertEquals("内容2600", actual.last().text)
    }

    @Test fun `总结分页回报读取行数和查询耗时而不影响完整顺序`() {
        val s = Setup()
        val now = System.currentTimeMillis()
        s.db.tables["message"] = (1L..1100L).map { Row(it, now - 2000 + it) }
        val pages = ArrayList<Triple<Int, Long, Long>>()
        val actual = s.api.aiSummarySequence("self", "friend", AiTimeRange.recent(24, now),
                onPage = { rows, query, cursor -> pages.add(Triple(rows, query, cursor)) }).toList()
        assertEquals((1L..1100L).toList(), actual.map { it.id })
        assertTrue(pages.size >= 3)
        assertEquals(1100, pages.sumOf { it.first })
        assertTrue(pages.all { it.second >= 0 && it.third >= 0 })
    }

    @Test fun `分页固定入库编号上界不纳入处理中新增记录`() {
        val s = Setup()
        val now = System.currentTimeMillis()
        s.db.tables["message"] = (1L..600L).map { Row(it, now - 1000, text = "内容$it") }
        var reads = 0
        s.db.afterRead = {
            reads++
            if (reads == 3) s.db.tables["message"] = s.db.tables.getValue("message") + Row(601, now - 1000)
        }
        assertEquals((1L..600L).toList(), s.api.aiSummaryMessages("self", "friend", AiTimeRange.recent(24, now)).map { it.id })
    }

    @Test fun `分页中切号取消或重复编号内容不同都不能报完整成功`() {
        val s = Setup()
        val now = System.currentTimeMillis()
        s.db.tables["message"] = (1L..600L).map { Row(it, now - 1000) }
        val iterator = s.api.aiSummarySequence("self", "friend", AiTimeRange.recent(24, now)).iterator()
        assertEquals(1L, iterator.next().id); s.owner = "other"
        assertTrue(runCatching { iterator.next() }.isFailure)
        s.owner = "self"
        s.db.tables["message_2"] = listOf(Row(1, now - 1000, text = "冲突"))
        assertTrue(runCatching { s.api.aiSummaryMessages("self", "friend", AiTimeRange.recent(24, now)) }.isFailure)
        assertTrue(runCatching { s.api.aiSummarySequence("self", "friend", AiTimeRange.recent(24, now)) { error("取消") }.toList() }.isFailure)
    }

    @Test fun `回复上下文跳过大量支付卡片后仍取足可读文字且清空起点生效`() {
        val s = Setup()
        val now = 1_800_000_000_000L
        val rows = (1L..20L).map { Row(it, now + it * 1000, text = "文字$it") } +
                (21L..400L).map { Row(it, now + it * 1000, type = 49, text = "<appmsg><type>2000</type></appmsg>") } +
                listOf(Row(401, now + 401_000, text = "新提问"))
        s.db.tables["message"] = rows
        val target = AiReplyTarget(401, now + 401_000)
        assertEquals(listOf(17L, 18L, 19L, 20L, 401L), s.api.aiReplyMessages("self", "friend", target, 5).map { it.id })
        assertEquals(listOf(401L), s.api.aiReplyMessages("self", "friend", target, 5, now + 100_000).map { it.id })
    }
}
