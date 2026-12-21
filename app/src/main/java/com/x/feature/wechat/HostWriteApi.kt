package com.x.feature.wechat

import android.content.ContentValues
import com.x.adapt.wechat.WeChatSymbols
import com.x.core.Reflect
import com.x.core.XLog
import com.x.feature.FeatureContext
import com.x.data.EditMessageIdentity
import com.x.host.SelfAccount
import com.x.ai.*
import java.lang.reflect.Field
import java.lang.reflect.Method

private const val TAG = "X/HostWrite"
private val messageTablePattern = Regex("message(?:_[0-9]+)?")

/** 微信消息读写：查原文、正文改写、状态复位、按编号恢复原文。 */
class HostWriteApi internal constructor(private val context: FeatureContext,
                                       private val storageProvider: (() -> Any?)? = null,
                                       private val accountProvider: (() -> String)? = null) {

    internal fun editAccount(): String = accountProvider?.invoke() ?: SelfAccount.wxid(context.appContext)

    @Volatile
    private var storage: Any? = null

    @Volatile
    private var db: Any? = null

    @Volatile
    private var dbUpdate: Method? = null

    @Volatile
    private var dbQuery: Method? = null

    @Volatile
    private var messageTable: Method? = null

    @Volatile
    private var updateMessage: Method? = null

    /** 本进程写入过的正文：数据库已是新值、宿主机内还留着旧对象时，用它确认差异来自本模块。 */
    private val ownWrites = object : LinkedHashMap<String, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
                size > 64
    }

    /** 查原文能力是否就绪。 */
    fun available(): Boolean = context.target("message_identity") != null

    /**
     * 修改聊天记录所需的反射目标是否齐全。
     *
     * 只校验消息存储类本身，不触发存储实例解析：安装发生在消息模块初始化之前，
     * 那时实例还不存在，提前解析会把空结果缓存下来。
     */
    fun supportsEditMessage(): Boolean = messageStorageClass() != null

    /** 消息存储类：消息查询锚点方法所在的类。 */
    private fun messageStorageClass(): Class<*>? =
            context.target("message_identity")?.declaringClass

    /** 消息实体类：消息查询锚点方法的返回类型。 */
    private fun messageClass(): Class<*>? =
            context.target("message_identity")?.returnType

    /** 按服务端消息编号查原消息。 */
    fun byIdentity(talker: String?, svrId: Long): Any? {
        if (talker.isNullOrEmpty() || svrId <= 0L) return null
        val method = context.target("message_identity") ?: return null
        return try {
            Reflect.invoke(messageStorage(), method, talker, svrId)
        } catch (_: Throwable) {
            null
        }
    }

    /** 按消息序号查原消息；自己撤回的载荷里 msgid 常是序号。 */
    fun bySeq(talker: String?, seq: Long): Any? {
        if (talker.isNullOrEmpty() || seq <= 0L) return null
        val method = context.target("message_by_seq") ?: return null
        return try {
            Reflect.invoke(messageStorage(), method, talker, seq)
        } catch (_: Throwable) {
            null
        }
    }

    /** 按时间点查会话最后一条消息。 */
    fun lastBefore(talker: String?, beforeMillis: Long): Any? {
        if (talker.isNullOrEmpty() || beforeMillis <= 0L) return null
        val method = context.target("message_last_before") ?: return null
        return try {
            Reflect.invoke(messageStorage(), method, talker, beforeMillis)
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 本地构造系统消息并落库，返回行编号；系统提示入口不可用时的兜底写入。
     * 直接写秒级时间会被排到 1970 年，先用宿主的换算方法保证新值大于会话最后一条。
     */
    fun insertSystemMessage(talker: String, content: String, createTimeSeconds: Long): Long {
        return try {
            val type = messageClass() ?: return -1L
            val constructor = type.getDeclaredConstructor()
            constructor.isAccessible = true
            val message = constructor.newInstance()
            val convert = Reflect.methodByCount(type, "convertFrom", 2) ?: return -1L
            val values = ContentValues()
            values.put("msgId", 0L)
            values.put("msgSvrId", 0L)
            values.put("type", 10000)
            values.put("status", 3)
            values.put("isSend", 0)
            values.put("createTime", resolveCreateTime(talker, createTimeSeconds))
            values.put("talker", talker)
            values.put("content", content)
            Reflect.invoke(message, convert, values, false)
            val insert = context.target("message_insert") ?: return -1L
            val result = Reflect.invoke(null, insert, message)
            (result as? Number)?.toLong() ?: -1L
        } catch (t: Throwable) {
            XLog.w(TAG, "构造系统消息失败 $t")
            -1L
        }
    }

    private fun resolveCreateTime(talker: String, createTimeSeconds: Long): Long {
        val seconds = if (createTimeSeconds > 0) createTimeSeconds
        else System.currentTimeMillis() / 1000L
        val method = context.target("message_resolve_create_time") ?: return seconds * 1000L
        return try {
            val value = Reflect.invoke(null, method, talker, seconds) as? Number
            value?.toLong()?.takeIf { it > 0L } ?: seconds * 1000L
        } catch (_: Throwable) {
            seconds * 1000L
        }
    }

    /** 改写消息正文并写回本地库；纯文本消息的正文本身就是给用户看的摘要。 */
    fun updateMessageContent(message: Any?, content: String?): Boolean =
            updateMessageContent(message, content, content)

    /** 改写消息正文并写回本地库，预览文本单独给。 */
    fun updateMessageContent(message: Any?, content: String?, preview: String?): Boolean {
        if (message == null || content == null) return false
        val fieldContent = fieldOf(message, "field_content")
        if (fieldContent == null) {
            XLog.w(TAG, "修改消息：目标缺失 内容字段不可写")
            return false
        }
        val msgId = localMessageId(message)
        if (msgId <= 0L) {
            XLog.w(TAG, "修改消息：msgId 无效 $msgId")
            return false
        }
        val original = try {
            val value = fieldContent.get(message)
            fieldContent.set(message, content)
            value
        } catch (t: Throwable) {
            XLog.w(TAG, "修改消息：写内存字段失败 $t")
            return false
        }
        val database = messageDb()
        val table = messageTable(msgId, message)
        val wrote = database != null && writeContent(database, table, msgId, content)
        var updated = -1
        val store = messageStorage()
        val updater = updateMessage()
        if (store != null && updater != null) {
            try {
                val result = updater.invoke(store, msgId, message)
                updated = (result as? Number)?.toInt() ?: -1
                XLog.i(TAG, "修改消息：storage#${updater.name} 返回 $updated")
            } catch (t: Throwable) {
                XLog.w(TAG, "修改消息：update 入口异常 $t")
            }
        }
        if (wrote) {
            syncConversationPreview(database, message, preview)
            return true
        }
        if (updated > 0) {
            val stored = if (database == null) null else readContent(database, table, msgId)
            if (stored == null || stored == content) {
                return true
            }
            XLog.w(TAG, "修改消息：update 返回 $updated，但 $table 里仍是旧内容，改走直接写表")
        }
        if (database != null && writeContent(database, table, msgId, content)) {
            syncConversationPreview(database, message, preview)
            return true
        }
        try {
            fieldContent.set(message, original)
        } catch (_: Throwable) {
        }
        return false
    }

    /** 把一行消息改写成系统提示（type=10000、isSend=0），用于替换原生撤回提示。 */
    fun updateMessageAsSystemNotice(message: Any?, content: String?): Boolean {
        if (message == null || content == null) return false
        val fieldContent = fieldOf(message, "field_content")
        val fieldType = fieldOf(message, "field_type")
        if (fieldContent == null || fieldType == null) {
            XLog.w(TAG, "改写系统提示：目标缺失字段")
            return false
        }
        val msgId = localMessageId(message)
        if (msgId <= 0L) {
            XLog.w(TAG, "改写系统提示：msgId 无效 $msgId")
            return false
        }
        try {
            fieldType.setInt(message, 10000)
            fieldOf(message, "field_isSend")?.setInt(message, 0)
            fieldContent.set(message, content)
        } catch (t: Throwable) {
            XLog.w(TAG, "改写系统提示：写内存字段失败 $t")
            return false
        }
        val database = messageDb()
        var wrote = false
        if (database != null) {
            val updater = dbUpdate
            if (updater != null) {
                try {
                    val values = ContentValues()
                    values.put("type", 10000)
                    values.put("isSend", 0)
                    values.put("content", content)
                    val result = updater.invoke(database, *arrayOf<Any?>(
                            messageTable(msgId, message), values, "msgId=?",
                            arrayOf(msgId.toString())))
                    wrote = ((result as? Number)?.toInt() ?: -1) > 0
                } catch (_: Throwable) {
                }
            }
        }
        var updated = -1
        val store = messageStorage()
        val updater = updateMessage()
        if (store != null && updater != null) {
            try {
                val result = updater.invoke(store, msgId, message)
                updated = (result as? Number)?.toInt() ?: -1
            } catch (_: Throwable) {
            }
        }
        return if (wrote || updated > 0) {
            syncConversationPreview(database, message, content)
            true
        } else {
            false
        }
    }

    /** 可编辑消息在当前账号数据库中的唯一身份。 */
    @Synchronized
    internal fun editIdentity(message: Any,
                              knownEdit: (EditMessageIdentity, String, String) -> Boolean = { _, _, _ -> false }
    ): EditMessageIdentity? {
        val account = editAccount().takeIf { it.isNotBlank() }
                ?: return rejectEditIdentity("当前账号缺失")
        val database = messageDb() ?: return rejectEditIdentity("消息数据库未就绪")
        val path = databasePath(database) ?: return rejectEditIdentity("数据库路径缺失")
        val content = Reflect.read(message, fieldOf(message, "field_content")) as? String
                ?: return rejectEditIdentity("内存正文缺失")
        val matches = messageTables(database).mapNotNull { table ->
            val identity = identityOf(message, account, path, table) ?: return@mapNotNull null
            val stored = verifiedContent(database, identity) ?: return@mapNotNull null
            if (stored != content && !knownEdit(identity, content, stored) &&
                    ownWrites[identity.key] != stored) return@mapNotNull null
            identity to stored
        }
        val (identity, stored) = matches.singleOrNull() ?: run {
            return rejectEditIdentity("唯一身份匹配数=${matches.size}")
        }
        if (editAccount() != account || databasePath(database) != path)
            return rejectEditIdentity("账号或数据库路径已变化")
        if (stored != content && !Reflect.write(message, fieldOf(message, "field_content"), stored))
            return rejectEditIdentity("缓存正文刷新失败")
        return identity
    }

    private fun rejectEditIdentity(reason: String): EditMessageIdentity? {
        XLog.i(TAG, "编辑菜单身份拒绝：原因=$reason")
        return null
    }

    /** 按账号、消息身份和预期正文修改一条已备份消息。 */
    @Synchronized
    internal fun writeBackedContent(identity: EditMessageIdentity?, expected: Collection<String>,
                                    content: String, message: Any? = null): Boolean {
        if (identity?.valid != true || expected.isEmpty()) return rejectBackedWrite("身份或预期正文无效")
        if (editAccount() != identity.account) return rejectBackedWrite("当前账号已变化")
        val database = messageDb() ?: return rejectBackedWrite("消息数据库未就绪")
        val updater = dbUpdate ?: return rejectBackedWrite("条件更新入口缺失")
        if (databasePath(database) != identity.databasePath) return rejectBackedWrite("数据库路径已变化")
        if (message != null && identityOf(message, identity.account, identity.databasePath,
                        identity.table) != identity) return rejectBackedWrite("消息身份已变化")
        val previous = verifiedContent(database, identity) ?: return rejectBackedWrite("数据库正文读取失败")
        if (previous !in expected) return rejectBackedWrite("数据库正文与预期不符")
        val store = storage ?: return rejectBackedWrite("消息存储未就绪")
        val type = messageClass() ?: return rejectBackedWrite("消息实体类型缺失")
        val notification = HostMessageNotification.resolve(store, type,
                context.target("message_change_notify")) ?: return rejectBackedWrite("宿主变更通知入口不可用")
        val current = message ?: loadEditMessage(database, identity)
                ?: return rejectBackedWrite("消息快照读取失败")
        if (identityOf(current, identity.account, identity.databasePath, identity.table) != identity)
            return rejectBackedWrite("消息快照身份不符")
        if (editAccount() != identity.account ||
                databasePath(database) != identity.databasePath) return rejectBackedWrite("写入前账号或数据库路径变化")
        return try {
            val values = ContentValues().apply {
                put("content", content)
                put("status", 3)
            }
            val result = updater.invoke(database, identity.table, values,
                    identity.selection + " AND content=?", identity.arguments + previous)
            if ((result as? Number)?.toInt() != 1) return rejectBackedWrite("条件更新影响行数不为一")
            if (verifiedContent(database, identity) != content || editAccount() != identity.account ||
                    databasePath(database) != identity.databasePath) return rejectBackedWrite("写入回读或身份复核失败")
            if (!Reflect.write(current, fieldOf(current, "field_content"), content) ||
                    !Reflect.write(current, fieldOf(current, "field_status"), 3))
                return rejectBackedWrite("消息内存快照更新失败")
            notification.send(store, identity.talker, current)
            syncConversationPreview(database, current, MessageXml.previewText(content, identity.isSend))
            ownWrites[identity.key] = content
            XLog.i(TAG, "编辑消息条件写入回读及宿主通知完成")
            true
        } catch (error: Exception) {
            XLog.w(TAG, "编辑消息身份校验或条件写入失败：类型=${error.javaClass.simpleName}")
            false
        }
    }

    private fun rejectBackedWrite(reason: String): Boolean {
        XLog.i(TAG, "编辑条件写入拒绝：原因=$reason")
        return false
    }

    private fun loadEditMessage(database: Any, identity: EditMessageIdentity): Any? {
        val type = messageClass() ?: return null
        val query = dbQuery ?: return null
        val cursor = Reflect.invoke(database, query,
                "SELECT * FROM ${identity.table} WHERE ${identity.selection}", identity.arguments)
                as? android.database.Cursor ?: return null
        return try {
            cursor.use {
                if (!it.moveToFirst()) return null
                val message = type.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
                val convert = type.getMethod("convertFrom", android.database.Cursor::class.java)
                convert.invoke(message, it)
                if (it.moveToNext()) null else message
            }
        } catch (error: Exception) {
            XLog.w(TAG, "编辑消息快照读取失败：${error.javaClass.simpleName}")
            null
        }
    }

    private fun identityOf(message: Any, account: String, path: String, table: String): EditMessageIdentity? {
        fun number(name: String): Long? = Reflect.longOf(Reflect.read(message, fieldOf(message, name)))
        val identity = EditMessageIdentity(account, path, table,
                number("field_msgId") ?: return null,
                Reflect.read(message, fieldOf(message, "field_talker")) as? String ?: return null,
                number("field_msgSvrId") ?: return null,
                number("field_createTime") ?: return null,
                number("field_type")?.toInt() ?: return null,
                number("field_isSend")?.toInt() ?: return null)
        return identity.takeIf { it.valid }
    }

    private fun databasePath(database: Any): String? =
            (Reflect.invoke(database, Reflect.methodUp(database.javaClass, "getPath")) as? String)
                    ?.takeIf { it.isNotBlank() }

    private fun verifiedContent(database: Any, identity: EditMessageIdentity): String? {
        val query = dbQuery ?: return null
        val cursor = Reflect.invoke(database, query,
                "SELECT content FROM ${identity.table} WHERE ${identity.selection}", identity.arguments)
                as? android.database.Cursor ?: return null
        return try {
            cursor.use {
                if (!it.moveToFirst() || it.isNull(0)) return null
                val content = it.getString(0)
                if (it.moveToNext()) null else content
            }
        } catch (_: Exception) {
            null
        }
    }

    /** 取消息本地编号。 */
    fun localMessageId(message: Any?): Long {
        if (message == null) return 0L
        return Reflect.longOf(
                Reflect.read(message, fieldOf(message, "field_msgId"))) ?: 0L
    }

    private fun fieldOf(message: Any, name: String): Field? =
            Reflect.field(message.javaClass, name)

    private fun messageStorage(): Any? {
        ensureResolved()
        return storage
    }

    private fun updateMessage(): Method? {
        ensureResolved()
        return updateMessage
    }

    private fun messageDb(): Any? {
        ensureResolved()
        return db
    }

    /** 会话里是否已有相同内容的系统提示。 */
    @Synchronized
    internal fun hasSystemNotice(talker: String, content: String): Boolean {
        if (talker.isBlank() || content.isEmpty()) return false
        val database = messageDb() ?: return false
        val query = dbQuery ?: return false
        return try {
            aiMessageTables(database, query).any { table ->
                val cursor = query.invoke(database,
                        "SELECT 1 FROM $table WHERE talker=? AND type=10000 AND content=? LIMIT 1",
                        arrayOf(talker, content)) as? android.database.Cursor ?: return@any false
                cursor.use { it.moveToFirst() }
            }
        } catch (_: Throwable) {
            false
        }
    }

    /** 当前账号的最近文字消息。 */
    @Synchronized
    internal fun aiMessages(account: String, talker: String, limit: Int): List<com.x.ai.AiMessage> {
        require(account.isNotBlank() && editAccount() == account) { "当前登录账号已变化" }
        require(talker.isNotBlank() && talker.length <= 256)
        val database = messageDb() ?: error("消息数据库尚未就绪")
        val query = dbQuery ?: error("消息查询接口未就绪")
        val count = limit.coerceIn(10, 200)
        val messages = ArrayList<com.x.ai.AiMessage>()
        for (table in aiMessageTables(database, query)) {
            val cursor = query.invoke(database, "SELECT msgId,createTime,isSend,content FROM $table WHERE talker=? AND type=1 ORDER BY createTime DESC,msgId DESC LIMIT $count", arrayOf(talker))
                    as? android.database.Cursor ?: error("当前版本的消息表无法读取")
            cursor.use {
                while (it.moveToNext()) {
                    val time = it.getLong(1).let { value -> if (value < 100_000_000_000L) value * 1000 else value }
                    messages.add(com.x.ai.AiMessage(it.getLong(0), time, it.getInt(2) == 1, it.getString(3).orEmpty()))
                }
            }
        }
        check(editAccount() == account) { "当前登录账号已变化" }
        val unique = messages.distinct()
        check(unique.map { it.id }.toSet().size == unique.size) { "消息分表存在重复编号，暂无法确定处理范围" }
        return unique.sortedWith(compareBy<com.x.ai.AiMessage> { it.at }.thenBy { it.id }).takeLast(count)
    }

    /** 会话最后一条消息是否仍为待回复的来信。 */
    @Synchronized
    internal fun aiCanReply(account: String, talker: String, expected: Long): Boolean {
        require(account.isNotBlank() && editAccount() == account) { "当前登录账号已变化" }
        require(talker.isNotBlank() && talker.length <= 256 && expected > 0)
        val database = messageDb() ?: error("消息数据库尚未就绪")
        val query = dbQuery ?: error("消息查询接口未就绪")
        var latestId = 0L
        var latestAt = Long.MIN_VALUE
        var incomingText = false
        for (table in aiMessageTables(database, query)) {
            val cursor = query.invoke(database,
                    "SELECT msgId,createTime,type,isSend FROM $table WHERE talker=? ORDER BY createTime DESC,msgId DESC LIMIT 1", arrayOf(talker))
                    as? android.database.Cursor ?: error("当前版本的消息表无法读取")
            cursor.use {
                if (it.moveToFirst()) {
                    val id = it.getLong(0)
                    val at = it.getLong(1).let { value -> if (value < 100_000_000_000L) value * 1000 else value }
                    if (at > latestAt || at == latestAt && id > latestId) {
                        latestAt = at
                        latestId = id
                        incomingText = it.getInt(2) == 1 && it.getInt(3) == 0
                    }
                }
            }
        }
        return editAccount() == account && latestId == expected && incomingText
    }

    /** 回复前核对原消息及本人后续操作。 */
    @Synchronized
    internal fun aiCanReply(account: String, talker: String, batch: AiReplyBatch, automated: Set<Long> = emptySet()): Boolean {
        val group = AiText.groupChat(talker)
        require(account.isNotBlank() && editAccount() == account) { "当前登录账号已变化" }
        require(AiText.conversation(talker) && batch.targets.size in 1..4 &&
                batch.targets.all { it.id > 0 && (!group || AiText.singleChat(it.sender)) } && automated.all { it > 0 })
        val database = messageDb() ?: error("消息数据库尚未就绪")
        val query = dbQuery ?: error("消息查询接口未就绪")
        val found = HashSet<Long>()
        for (table in aiMessageTables(database, query)) {
            val cursor = query.invoke(database,
                    "SELECT msgId,createTime,type,isSend,content FROM $table WHERE talker=? AND msgId IN (${batch.targets.joinToString(",") { it.id.toString() }})", arrayOf(talker))
                    as? android.database.Cursor ?: error("原消息无法核对")
            cursor.use {
                while (it.moveToNext()) {
                    val id = it.getLong(0)
                    val target = batch.targets.firstOrNull { item -> item.id == id } ?: return false
                    val at = aiTime(it.getLong(1))
                    if (!target.matches(at, it.getInt(2), it.getInt(3) != 0, it.getString(4).orEmpty(), group)) return false
                    found.add(id)
                }
            }
            val first = batch.targets.first()
            val outgoing = query.invoke(database,
                    "SELECT msgId,createTime,type,isSend FROM $table WHERE talker=? AND isSend=1 AND (createTime>=? OR (createTime<? AND createTime>=?)) ORDER BY createTime DESC,msgId DESC",
                    arrayOf(talker, (first.at / 1000 * 1000).toString(), "100000000000", (first.at / 1000).toString()))
                    as? android.database.Cursor ?: error("本人回复无法核对")
            outgoing.use {
                while (it.moveToNext()) {
                    val at = aiTime(it.getLong(1)) / 1000
                    val id = it.getLong(0)
                    if (at < first.at / 1000 || at == first.at / 1000 && id <= first.id) break
                    if (id !in automated) return false
                }
            }
        }
        return editAccount() == account && found.containsAll(batch.targets.map { it.id })
    }

    /** 指定时段全部消息的分表分页与时间合并。 */
    internal fun aiSummarySequence(account: String, talker: String, range: AiTimeRange,
                                   onPage: (rows: Int, queryNanos: Long, cursorNanos: Long) -> Unit = { _, _, _ -> },
                                   cancelled: () -> Unit = {}): Sequence<AiMessage> = sequence {
        data class Part(val table: String, val upperId: Long, var at: Long = Long.MIN_VALUE, var id: Long = 0,
                        var page: List<Pair<Long, AiMessage>> = emptyList(), var index: Int = 0)
        fun verify() {
            cancelled()
            check(account.isNotBlank() && editAccount() == account && AiText.conversation(talker)) { "当前账号或会话已变化" }
        }
        fun read(table: String, bound: Long?, after: Pair<Long, Long>?): List<Pair<Long, AiMessage>> = synchronized(this@HostWriteApi) {
            verify()
            val database = messageDb() ?: error("消息数据库尚未就绪")
            val query = dbQuery ?: error("消息查询接口未就绪")
            val args = arrayListOf(talker, range.start.toString(), range.end.toString())
            var sql = "SELECT msgId,createTime,isSend,content,type FROM $table WHERE talker=? AND createTime>=? AND createTime<=?"
            if (bound != null) { sql += " AND msgId<=?"; args.add(bound.toString()) }
            if (after != null) {
                sql += " AND (createTime>? OR (createTime=? AND msgId>?))"
                args.add(after.first.toString()); args.add(after.first.toString()); args.add(after.second.toString())
            }
            sql += if (bound == null) " ORDER BY msgId DESC LIMIT 1" else " ORDER BY createTime ASC,msgId ASC LIMIT 1024"
            val queryStarted = System.nanoTime()
            val cursor = query.invoke(database, sql, args.toTypedArray()) as? android.database.Cursor ?: error("消息时间范围无法读取")
            val queryNanos = System.nanoTime() - queryStarted
            val rows = ArrayList<Pair<Long, AiMessage>>()
            var scanned = 0
            val cursorStarted = System.nanoTime()
            cursor.use {
                while (it.moveToNext()) {
                    if (++scanned % 64 == 0) cancelled()
                    val rawTime = it.getLong(1)
                    rows.add(rawTime to AiMessage(it.getLong(0), aiTime(rawTime), it.getInt(2) == 1, it.getString(3).orEmpty(), it.getInt(4)))
                }
            }
            onPage(if (bound == null) 0 else rows.size, queryNanos, System.nanoTime() - cursorStarted)
            verify()
            rows
        }
        range.validate()
        verify()
        val tables = synchronized(this@HostWriteApi) {
            aiMessageTables(messageDb() ?: error("消息数据库尚未就绪"), dbQuery ?: error("消息查询接口未就绪"))
        }
        val parts = tables.mapNotNull { table -> read(table, null, null).singleOrNull()?.let { Part(table, it.second.id) } }
        fun advance(part: Part): AiMessage? {
            verify()
            if (part.index == part.page.size) {
                part.page = read(part.table, part.upperId, if (part.at == Long.MIN_VALUE) null else part.at to part.id)
                part.index = 0
                if (part.page.isEmpty()) return null
            }
            val (rawTime, value) = part.page[part.index++]
            check(rawTime > part.at || rawTime == part.at && value.id > part.id) { "消息分页顺序异常" }
            part.at = rawTime; part.id = value.id
            return value
        }
        val queue = java.util.PriorityQueue<Pair<AiMessage, Part>>(compareBy<Pair<AiMessage, Part>> { it.first.at }.thenBy { it.first.id })
        parts.forEach { part -> advance(part)?.let { queue.add(it to part) } }
        val seen = HashSet<Long>()
        var previous: AiMessage? = null
        while (queue.isNotEmpty()) {
            verify()
            val (message, part) = queue.remove()
            if (seen.add(message.id)) { previous = message; yield(message) }
            else check(previous == message) { "消息分表存在重复编号，暂无法确定处理范围" }
            advance(part)?.let { queue.add(it to part) }
        }
        verify()
    }

    internal fun aiSummaryMessages(account: String, talker: String, range: AiTimeRange): List<AiMessage> =
            aiSummarySequence(account, talker, range).toList()

    /** 回复上下文固定在提问发生时。 */
    @Synchronized
    internal fun aiReplyMessages(account: String, talker: String, target: AiReplyTarget, count: Int = 100, since: Long = 0): List<AiMessage> {
        require(account.isNotBlank() && editAccount() == account && AiText.conversation(talker))
        require(count > 0)
        val database = messageDb() ?: error("消息数据库尚未就绪")
        val query = dbQuery ?: error("消息查询接口未就绪")
        val rows = ArrayList<AiMessage>()
        for (table in aiMessageTables(database, query)) {
            var before: Pair<Long, Long>? = null
            var accepted = 0
            while (accepted < count) {
                check(editAccount() == account) { "当前登录账号已变化" }
                val args = arrayListOf(talker, target.at.toString(), target.at.toString(), target.id.toString())
                var sql = "SELECT msgId,createTime,isSend,content,type,imgPath FROM $table WHERE talker=? AND (type & 65535) IN (1,3,49) AND (createTime<? OR (createTime<=? AND msgId<=?))"
                if (since > 0) { sql += " AND createTime>=?"; args.add(since.toString()) }
                before?.let { (at, id) ->
                    sql += " AND (createTime<? OR (createTime=? AND msgId<?))"
                    args.add(at.toString()); args.add(at.toString()); args.add(id.toString())
                }
                sql += " ORDER BY createTime DESC,msgId DESC LIMIT 256"
                val cursor = query.invoke(database, sql, args.toTypedArray()) as? android.database.Cursor ?: error("回复上下文无法读取")
                var read = 0
                cursor.use {
                    while (accepted < count && it.moveToNext()) {
                        read++
                        val rawTime = it.getLong(1)
                        val message = AiMessage(it.getLong(0), aiTime(rawTime), it.getInt(2) == 1,
                                it.getString(3).orEmpty(), it.getInt(4), it.getString(5).orEmpty())
                        before = rawTime to message.id
                        // 图片没有可读文字，但正文里的 md5 能定位本地文件，照样收进上下文。
                        val readable = AiMessageContent.readable(message, AiText.groupChat(talker))
                        if (readable.isNotBlank() || AiMessageContent.kind(message) == AiMessageKind.IMAGE) {
                            rows.add(message); accepted++
                        }
                    }
                }
                if (read < 256) break
            }
        }
        check(editAccount() == account)
        val unique = rows.distinct()
        check(unique.map { it.id }.toSet().size == unique.size) { "消息分表存在重复编号" }
        return unique.sortedWith(compareBy<AiMessage> { it.at }.thenBy { it.id }).takeLast(count)
    }

    private fun aiTime(at: Long): Long = if (at < 100_000_000_000L) at * 1000 else at

    @Synchronized
    internal fun aiConversationAllowed(account: String, talker: String): Boolean {
        require(account.isNotBlank() && editAccount() == account)
        if (account == talker || !AiText.conversation(talker)) return false
        val database = messageDb() ?: error("联系人数据库尚未就绪")
        val query = dbQuery ?: error("联系人查询接口未就绪")
        if (aiSystemContact(talker)) return false
        val cursor = query.invoke(database, "SELECT type,verifyFlag,coalesce(deleteFlag,0) FROM rcontact WHERE username=?", arrayOf(talker))
                as? android.database.Cursor ?: error("联系人无法读取")
        var found = false
        var allowed = cursor.use {
            found = it.moveToFirst()
            found && AiText.selectable(talker, it.getInt(0), it.getInt(1), it.getInt(2))
        }
        if (!found && AiText.groupChat(talker)) {
            val conversation = query.invoke(database, "SELECT username FROM rconversation WHERE username=? LIMIT 1", arrayOf(talker))
                    as? android.database.Cursor ?: error("群会话无法读取")
            allowed = conversation.use { it.moveToFirst() }
        }
        return editAccount() == account && allowed
    }

    @Synchronized
    internal fun aiName(account: String, username: String, talker: String? = null): String {
        require(account.isNotBlank() && editAccount() == account)
        val name = contactName(username, talker)
        check(editAccount() == account)
        return name
    }

    /** 群内公开提示可使用的微信昵称，排除本机备注。 */
    @Synchronized
    internal fun publicNickname(member: String): String {
        val database = messageDb() ?: return ""
        val query = dbQuery ?: return ""
        val cursor = query.invoke(database,
                "SELECT nickname FROM rcontact WHERE username=? LIMIT 1",
                arrayOf(member)) as? android.database.Cursor ?: return ""
        return cursor.use {
            if (!it.moveToFirst()) ""
            else WeChatNames.clean(it.getString(0).orEmpty()).takeUnless { name -> name == member }.orEmpty()
        }
    }

    /** 群聊本机显示名称：优先本机群备注，其次公开群名。 */
    @Synchronized
    internal fun groupName(room: String): String {
        val database = messageDb() ?: return ""
        val query = dbQuery ?: return ""
        val remark = query.invoke(database,
                "SELECT coalesce(nullif(conRemark,''),nullif(nickname,'')) FROM rcontact WHERE username=? LIMIT 1",
                arrayOf(room)) as? android.database.Cursor
        remark?.use {
            if (it.moveToFirst()) {
                val name = WeChatNames.clean(it.getString(0).orEmpty()).takeUnless { value -> value == room }
                if (!name.isNullOrEmpty()) return name
            }
        }
        val cursor = query.invoke(database,
                "SELECT displayname FROM chatroom WHERE chatroomname=? LIMIT 1",
                arrayOf(room)) as? android.database.Cursor ?: return ""
        return cursor.use {
            if (!it.moveToFirst()) ""
            else WeChatNames.clean(it.getString(0).orEmpty()).takeUnless { name -> name == room }.orEmpty()
        }
    }

    /** 当前群成员的邀请人。 */
    @Synchronized
    internal fun groupMemberInviter(account: String, room: String, member: String): GroupMemberInviter.Inviter {
        require(account.isNotBlank() && editAccount() == account)
        require(ProfilePageLogic.isRoom(room) && member.isNotBlank() && !ProfilePageLogic.isRoom(member))
        val database = messageDb() ?: error("群资料尚未就绪")
        val query = dbQuery ?: error("群资料查询接口未就绪")
        val cursor = query.invoke(database, "SELECT roomdata FROM chatroom WHERE chatroomname=? LIMIT 1", arrayOf(room))
                as? android.database.Cursor ?: error("群资料无法读取")
        val data = cursor.use { if (it.moveToFirst() && !it.isNull(0)) it.getBlob(0) else null }
        check(editAccount() == account)
        val inviter = data?.let { GroupMemberInviter.resolve(it, member) { id -> contactName(id, room) } }
                ?: GroupMemberInviter.Inviter()
        check(editAccount() == account)
        return inviter
    }

    @Synchronized
    internal fun contactName(username: String, talker: String? = null): String {
        return WeChatNames.display(context.target("display_name"), username, talker) { runCatching {
            val database = messageDb() ?: return@runCatching username
            val query = dbQuery ?: return@runCatching username
            val cursor = query.invoke(database, "SELECT coalesce(nullif(conRemark,''),nullif(nickname,''),username) FROM rcontact WHERE username=?", arrayOf(username))
                    as? android.database.Cursor ?: return@runCatching username
            cursor.use { if (it.moveToFirst()) it.getString(0).orEmpty() else username }
        }.getOrDefault(username) }
    }

    /** 好友删除检测的候选好友列表。 */
    @Synchronized
    internal fun friendCheckFriends(account: String): List<FriendCheckLogic.Friend> {
        require(account.isNotBlank() && editAccount() == account) { "当前登录账号已变化" }
        val database = messageDb() ?: error("联系人数据库尚未就绪")
        val query = dbQuery ?: error("联系人查询接口未就绪")
        val cursor = query.invoke(database,
                "SELECT r.username,coalesce(nullif(r.conRemark,''),nullif(r.nickname,''),r.username) " +
                        "FROM rcontact r WHERE (r.encryptUsername!='' OR r.username=(SELECT value FROM userinfo WHERE id=2)) " +
                        "AND r.verifyFlag=0 AND (r.type & 1)!=0 AND (r.type & 8)=0 AND (r.type & 32)=0 " +
                        "AND r.username NOT LIKE '%chatroom' ORDER BY r.username",
                emptyArray<String>()) as? android.database.Cursor ?: error("联系人无法读取")
        val rows = ArrayList<FriendCheckLogic.Friend>()
        cursor.use {
            while (it.moveToNext()) {
                val id = it.getString(0).orEmpty().trim()
                if (id.isEmpty()) continue
                val name = it.getString(1).orEmpty().trim().ifBlank { id }
                rows.add(FriendCheckLogic.Friend(id, name))
            }
        }
        check(editAccount() == account) { "当前登录账号已变化" }
        return rows
    }

    /** 联系人已有标签名称，按联系人的标签 ID 映射。 */
    @Synchronized
    internal fun contactLabelNames(username: String): List<String> {
        if (username.isBlank()) return emptyList()
        return try {
            val database = messageDb() ?: return emptyList()
            val query = dbQuery ?: return emptyList()
            val raw = queryLabelIds(query, database, username)
            val ids = FriendCheckLogic.splitLabelIds(raw)
            if (ids.isEmpty()) return emptyList()
            val names = HashMap<String, String>()
            val labels = queryLabelTable(query, database) ?: return emptyList()
            labels.use {
                while (it.moveToNext()) {
                    val id = it.getString(0).orEmpty().trim()
                    val name = it.getString(1).orEmpty().trim()
                    if (id.isNotEmpty() && name.isNotEmpty()) names[id] = name
                }
            }
            ids.mapNotNull { names[it] }.distinct()
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /** 与指定联系人是否已有聊天消息。 */
    @Synchronized
    internal fun hasMessageWith(talker: String): Boolean {
        if (talker.isBlank()) return true
        return try {
            val database = messageDb() ?: return true
            val query = dbQuery ?: return true
            val list = query.invoke(database,
                    "SELECT name FROM sqlite_master WHERE type='table' AND name LIKE 'message%'",
                    emptyArray<String>()) as? android.database.Cursor ?: return true
            val tables = ArrayList<String>()
            list.use {
                while (it.moveToNext()) {
                    val name = it.getString(0).orEmpty()
                    if (messageTablePattern.matches(name)) tables.add(name)
                }
            }
            for (table in tables) {
                val cursor = try {
                    query.invoke(database, "SELECT 1 FROM $table WHERE talker=? LIMIT 1",
                            arrayOf(talker)) as? android.database.Cursor ?: continue
                } catch (_: Throwable) {
                    continue
                }
                if (cursor.use { it.moveToFirst() }) return true
            }
            false
        } catch (_: Throwable) {
            true
        }
    }

    private fun queryLabelIds(query: Method, database: Any, username: String): String? {
        for (column in listOf("contactLabelIds", "contactLabelids")) {
            try {
                val cursor = query.invoke(database,
                        "SELECT $column FROM rcontact WHERE username=? LIMIT 1",
                        arrayOf(username)) as? android.database.Cursor ?: continue
                return cursor.use { if (it.moveToFirst() && !it.isNull(0)) it.getString(0) else null }
            } catch (_: Throwable) {
            }
        }
        return null
    }

    private fun queryLabelTable(query: Method, database: Any): android.database.Cursor? {
        for (table in listOf("ContactLabel", "contactlabel")) {
            try {
                val cursor = query.invoke(database,
                        "SELECT labelID,labelName FROM $table",
                        emptyArray<String>()) as? android.database.Cursor
                if (cursor != null) return cursor
            } catch (_: Throwable) {
            }
        }
        return null
    }

    private fun aiMessageTables(database: Any, query: Method): List<String> {
        val cursor = query.invoke(database, "SELECT name FROM sqlite_master WHERE type='table' AND name LIKE 'message%'", emptyArray<String>())
                as? android.database.Cursor ?: error("消息分表列表无法读取")
        val tables = ArrayList<String>()
        cursor.use {
            while (it.moveToNext()) {
                val name = it.getString(0).orEmpty()
                if (messageTablePattern.matches(name)) tables.add(name)
            }
        }
        check(tables.isNotEmpty()) { "当前版本的消息表无法读取" }
        return tables.distinct()
    }

    /** 用户头像地址，优先大图，读取失败时返回空串。 */
    @Synchronized
    fun avatarUrl(username: String): String {
        if (username.isBlank()) return ""
        return try {
            val database = messageDb() ?: return ""
            val query = dbQuery ?: return ""
            val cursor = query.invoke(database,
                    "SELECT reserved1, reserved2 FROM img_flag WHERE username=? LIMIT 1",
                    arrayOf(username)) as? android.database.Cursor ?: return ""
            cursor.use {
                if (!it.moveToFirst()) return ""
                val big = if (it.isNull(0)) "" else it.getString(0).orEmpty().trim()
                val small = if (it.isNull(1)) "" else it.getString(1).orEmpty().trim()
                big.ifBlank { small }
            }
        } catch (_: Throwable) {
            ""
        }
    }

    /** 最近会话的联系人名称。 */
    @Synchronized
    internal fun aiConversations(account: String, contacts: Boolean = false, groupsOnly: Boolean = false): List<AiConversation> {
        require(account.isNotBlank() && editAccount() == account) { "当前登录账号已变化" }
        val database = messageDb() ?: error("消息数据库尚未就绪")
        val query = dbQuery ?: error("消息查询接口未就绪")
        val rows = ArrayList<com.x.ai.AiConversation>()
        val source = when {
            groupsOnly -> "(SELECT username FROM rconversation WHERE username LIKE '%@chatroom' " +
                    "UNION SELECT username FROM rcontact WHERE username LIKE '%@chatroom')"
            contacts -> "(SELECT username FROM rconversation UNION SELECT username FROM rcontact WHERE (type & 1)!=0 OR username LIKE '%@chatroom')"
            else -> "rconversation"
        }
        val cursor = query.invoke(database,
                "SELECT c.username,coalesce(nullif(r.conRemark,''),nullif(r.nickname,''),c.username),coalesce(r.type,0),coalesce(r.verifyFlag,0),coalesce(r.deleteFlag,0) FROM $source c LEFT JOIN rcontact r ON r.username=c.username ORDER BY c.username",
                emptyArray<String>()) as? android.database.Cursor ?: error("最近会话无法读取")
        cursor.use {
            while (it.moveToNext()) {
                val id = it.getString(0).orEmpty()
                if (groupsOnly && !AiText.groupChat(id)) continue
                if (id != account && AiText.selectable(id, it.getInt(2), it.getInt(3), it.getInt(4)) && !aiSystemContact(id)) rows.add(AiConversation(id,
                        it.getString(1).orEmpty().ifBlank { id }, true))
            }
        }
        check(editAccount() == account) { "当前登录账号已变化" }
        return rows.distinctBy { it.id }.map { row ->
            row.copy(name = WeChatNames.display(context.target("display_name"), row.id, null) { row.name })
        }.also { check(editAccount() == account) { "当前登录账号已变化" } }
                .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
    }

    private val aiExcluded by lazy {
        context.target("ai_contact_exclusions")?.let { method ->
            check(java.lang.reflect.Modifier.isStatic(method.modifiers) && method.parameterTypes.isEmpty() && Set::class.java.isAssignableFrom(method.returnType))
            (method.invoke(null) as? Set<*>)?.filterIsInstance<String>()?.toSet() ?: error("系统会话范围无法读取")
        }.orEmpty()
    }

    private val aiInvisible by lazy {
        context.target("ai_contact_invisible")?.apply {
            check(java.lang.reflect.Modifier.isStatic(modifiers) && parameterTypes.contentEquals(arrayOf(String::class.java)) && returnType == java.lang.Boolean.TYPE)
            isAccessible = true
        }
    }

    private fun aiSystemContact(id: String): Boolean = id in aiExcluded || aiInvisible?.invoke(null, id) == true

    @Synchronized
    private fun ensureResolved() {
        val previous = storage
        storage = null
        db = null
        dbUpdate = null
        dbQuery = null
        messageTable = null
        updateMessage = null
        try {
            val store = (if (storageProvider == null) resolveStorageByLocator()
                else storageProvider.invoke()) ?: return
            storage = store
            updateMessage = runCatching { findUpdateMessage(store) }.getOrNull()
            resolveDatabase(store, store !== previous)
        } catch (t: Throwable) {
            storage = null
            db = null
            dbUpdate = null
            dbQuery = null
            messageTable = null
            updateMessage = null
            XLog.w(TAG, "消息存储解析失败 $t")
        }
    }

    private fun findServiceLocator(): Method? {
        val clazz = Reflect.classOf(WeChatSymbols.SERVICE_LOCATOR, context.loader) ?: return null
        return Reflect.matchingMethods(clazz) {
            Reflect.isStatic(it) && it.name == "v" && it.parameterTypes.size == 1 &&
                    it.parameterTypes[0] == Class::class.java
        }.firstOrNull()
    }

    /**
     * 存储服务的无参工厂。消息存储是 g9 的实例，h2 上还有一堆返回别的存储的
     * 无参方法（会话、联系人……），只按「无参非 void」取第一个会拿错对象，
     * 后面 update 入口就会报 receiver 类型不匹配。
     */
    private fun findMessageStorage(): Method? {
        val clazz = Reflect.classOf(WeChatSymbols.MESSAGE_SERVICE, context.loader) ?: return null
        val identity = messageStorageClass()
        val candidates = Reflect.matchingMethods(clazz) {
            it.parameterTypes.isEmpty() && !Reflect.isVoid(it)
        }
        return candidates.firstOrNull { identity != null && identity.isAssignableFrom(it.returnType) }
    }

    /**
     * 用服务定位表拿消息存储。
     *
     * 定位表按接口取实例，key 选错会拿到别的存储对象；这里把所有可能的 key
     * 依次试一遍，只接受消息存储类型的实例，全部不匹配时返回 null，
     * 写库退化成直接改表。
     */
    private fun resolveStorageByLocator(): Any? {
        val locator = findServiceLocator()
        val storageMethod = findMessageStorage()
        if (locator == null || storageMethod == null) {
            XLog.w(TAG, "消息存储：定位表或工厂缺失")
            return null
        }
        val identity = messageStorageClass()
        for (key in storageKeys(storageMethod, identity)) {
            val service = try {
                Reflect.invoke(null, locator, key)
            } catch (t: Throwable) {
                XLog.w(TAG, "消息存储：键 ${key.name} 取服务失败 $t")
                continue
            } ?: continue
            val candidate = try {
                Reflect.invoke(service, storageMethod)
            } catch (t: Throwable) {
                XLog.w(TAG, "消息存储：键 ${key.name} 解实例失败 $t")
                continue
            } ?: continue
            if (identity != null && !identity.isInstance(candidate)) {
                XLog.w(TAG, "消息存储：键 ${key.name} 返回 ${candidate.javaClass.name}，类型不匹配")
                continue
            }
            return candidate
        }
        return null
    }

    private fun storageKeys(storageMethod: Method, identity: Class<*>?): List<Class<*>> {
        val keys = LinkedHashSet<Class<*>>()
        if (identity != null) keys.add(identity)
        keys.add(storageMethod.returnType)
        var owner: Class<*>? = storageMethod.declaringClass
        while (owner != null && owner != Any::class.java) {
            keys.add(owner)
            keys.addAll(owner.interfaces)
            owner = owner.superclass
        }
        keys.addAll(storageMethod.returnType.interfaces)
        return keys.toList()
    }

    internal fun findUpdateMessage(store: Any?): Method? {
        val entity = messageClass() ?: return null
        var type: Class<*>? = store?.javaClass ?: messageStorageClass() ?: return null
        val matched = LinkedHashMap<String, Method>()
        while (type != null && type != Any::class.java) {
            for (method in type.declaredMethods) {
                val params = method.parameterTypes
                if (method.isBridge || method.isSynthetic || java.lang.reflect.Modifier.isStatic(method.modifiers) ||
                        java.lang.reflect.Modifier.isAbstract(method.modifiers)) continue
                if (params.size != 2 || params[0] != java.lang.Long.TYPE || params[1] != entity ||
                        method.returnType != java.lang.Integer.TYPE) continue
                matched.putIfAbsent(com.x.core.MethodDescriptor.of(method).substringAfter("->"), method)
            }
            type = type.superclass
        }
        return matched.values.singleOrNull()?.apply { isAccessible = true }
    }

    private class DatabaseField(val field: Field, val value: Any, val update: Method)

    private fun databaseField(store: Any): DatabaseField? {
        var current: Class<*>? = store.javaClass
        while (current != null && current != Any::class.java) {
            for (candidate in current.declaredFields) {
                val update = findDbUpdate(candidate.type) ?: continue
                candidate.isAccessible = true
                val value = runCatching { candidate.get(store) }.getOrNull() ?: continue
                return DatabaseField(candidate, value, update)
            }
            current = current.superclass
        }
        return null
    }

    private fun resolveDatabase(store: Any?, report: Boolean) {
        if (store == null) return
        val resolved = databaseField(store) ?: return
        val field = resolved.field
        db = resolved.value
        dbUpdate = resolved.update
        dbQuery = findDbQuery(field.type)
        messageTable = runCatching { findMessageTable(store.javaClass) }.getOrNull()
        if (report) XLog.i(TAG, "消息库句柄已解析：${field.type.name}")
    }

    private fun findDbUpdate(type: Class<*>): Method? = type.methods.firstOrNull {
        val params = it.parameterTypes
        params.size == 4 && params[0] == String::class.java &&
                params[1] == ContentValues::class.java && params[2] == String::class.java &&
                params[3] == Array<String>::class.java && it.returnType == java.lang.Integer.TYPE
    }?.apply { isAccessible = true }

    private fun findDbQuery(type: Class<*>): Method? = type.methods.firstOrNull {
        val params = it.parameterTypes
        params.size == 2 && params[0] == String::class.java &&
                params[1] == Array<String>::class.java &&
                android.database.Cursor::class.java.isAssignableFrom(it.returnType)
    }?.apply { isAccessible = true }

    private fun findMessageTable(storageClass: Class<*>): Method? =
            Reflect.matchingMethods(storageClass) {
                it.parameterTypes.size == 2 && it.parameterTypes[0] == java.lang.Long.TYPE &&
                        it.parameterTypes[1] == String::class.java &&
                        it.returnType == String::class.java
            }.firstOrNull()

    private fun messageTable(msgId: Long, message: Any?): String {
        val method = messageTable
        val store = storage
        if (method != null && store != null && message != null) {
            val talker = Reflect.read(message, fieldOf(message, "field_talker")) as? String
            val result = Reflect.invoke(store, method, msgId, talker.orEmpty()) as? String
            if (!result.isNullOrEmpty()) return result
        }
        return "message"
    }

    private fun messageTables(database: Any?): List<String> {
        val tables = ArrayList<String>()
        tables.add("message")
        val query = dbQuery ?: return tables
        val cursor = Reflect.invoke(database, query,
                "select name from sqlite_master where type='table' and name like 'message%'",
                arrayOf<String>()) ?: return tables
        val move = Reflect.methodByCount(cursor.javaClass, "moveToNext", 0)
        val get = Reflect.methodByCount(cursor.javaClass, "getString", 1)
        val close = Reflect.methodByCount(cursor.javaClass, "close", 0)
        try {
            while (Reflect.invoke(cursor, move) == true) {
                val name = Reflect.invoke(cursor, get, 0) as? String
                if (!name.isNullOrEmpty() && !tables.contains(name)) tables.add(name)
            }
        } finally {
            Reflect.invoke(cursor, close)
        }
        return tables
    }

    private fun writeContent(database: Any?, table: String, msgId: Long, content: String): Boolean {
        if (writeContentTo(database, table, msgId, content)) return true
        for (name in messageTables(database)) {
            if (name == table) continue
            if (writeContentTo(database, name, msgId, content)) {
                XLog.i(TAG, "修改消息：命中分表 $name")
                return true
            }
        }
        return false
    }

    private fun writeContentTo(
            database: Any?,
            table: String,
            msgId: Long,
            content: String
    ): Boolean {
        val updater = dbUpdate ?: return false
        return try {
            val values = ContentValues()
            values.put("content", content)
            val result = updater.invoke(database, *arrayOf<Any?>(
                    table, values, "msgId=?", arrayOf(msgId.toString())))
            val rows = (result as? Number)?.toInt() ?: -1
            if (rows > 0) XLog.i(TAG, "修改消息：写表 $table 影响 $rows 行")
            rows > 0
        } catch (_: Throwable) {
            false
        }
    }

    private fun readContent(database: Any?, table: String, msgId: Long): String? {
        val direct = readContentFrom(database, table, msgId)
        if (direct != null) return direct
        for (name in messageTables(database)) {
            if (name == table) continue
            val value = readContentFrom(database, name, msgId)
            if (value != null) return value
        }
        return null
    }

    private fun readContentFrom(database: Any?, table: String, msgId: Long): String? {
        val query = dbQuery ?: return null
        val cursor = Reflect.invoke(database, query,
                "select content from $table where msgId=?", arrayOf(msgId.toString()))
                ?: return null
        val move = Reflect.methodByCount(cursor.javaClass, "moveToFirst", 0)
        val get = Reflect.methodByCount(cursor.javaClass, "getString", 1)
        val close = Reflect.methodByCount(cursor.javaClass, "close", 0)
        return try {
            if (Reflect.invoke(cursor, move) == true) {
                Reflect.invoke(cursor, get, 0) as? String
            } else {
                null
            }
        } finally {
            Reflect.invoke(cursor, close)
        }
    }

    private fun syncConversationPreview(database: Any?, message: Any, preview: String?) {
        if (preview.isNullOrEmpty() || preview[0] == '<') return
        if (dbQuery == null) return
        val updater = dbUpdate ?: return
        val talker = Reflect.read(message, fieldOf(message, "field_talker")) as? String
        if (talker.isNullOrEmpty()) return
        try {
            val latest = queryLong(database, "select max(msgId) from message where talker=?", talker)
            if (latest != localMessageId(message)) return
            val values = ContentValues()
            values.put("content", preview)
            values.put("digest", preview)
            values.put("msgType", messageType(message))
            values.put("isSend", if (isSend(message)) 1 else 0)
            val rows = updater.invoke(database, *arrayOf<Any?>(
                    "rconversation", values, "username=?", arrayOf(talker)))
            XLog.i(TAG, "会话预览同步：$talker 影响 $rows 行")
        } catch (t: Throwable) {
            XLog.w(TAG, "会话预览同步失败：$t")
        }
    }

    private fun queryLong(database: Any?, sql: String, argument: String): Long {
        val query = dbQuery ?: return -1L
        val cursor = Reflect.invoke(database, query, sql, arrayOf(argument)) ?: return -1L
        val move = Reflect.methodByCount(cursor.javaClass, "moveToFirst", 0)
        val get = Reflect.methodByCount(cursor.javaClass, "getLong", 1)
        val close = Reflect.methodByCount(cursor.javaClass, "close", 0)
        return try {
            if (Reflect.invoke(cursor, move) == true) {
                Reflect.longOf(Reflect.invoke(cursor, get, 0)) ?: -1L
            } else {
                -1L
            }
        } finally {
            Reflect.invoke(cursor, close)
        }
    }

    private fun messageType(message: Any): Int =
            Reflect.intOf(Reflect.read(message, fieldOf(message, "field_type"))) ?: 0

    private fun isSend(message: Any): Boolean =
            Reflect.intOf(Reflect.read(message, fieldOf(message, "field_isSend"))) == 1
}
