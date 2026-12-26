package com.x.data

import android.content.Context
import android.content.SharedPreferences
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.x.core.MODULE_LOG_MAX_ENTRIES
import com.x.core.MODULE_LOG_RETENTION_MS
import com.x.core.ModuleLogEntry
import com.x.core.XLog
import java.io.File
import java.util.concurrent.ConcurrentHashMap


/** 模块业务数据、分区配置与消息编辑备份。 */
object XDataStore {

    private const val TAG = "X/Data"
    private const val DIR_NAME = "x_data"
    private const val DB_NAME = "x_data.db"
    private const val MAX_BACKUP = 100
    internal const val SNS_COMMENT_ARCHIVE_PREFIX = "sns_comment_anti_recall:"
    private const val FORCE_CLEAR_THRESHOLD = 2

    /** 数据库实例。 */
    @Volatile
    private var database: SQLiteDatabase? = null

    /** 数据库文件。 */
    @Volatile
    private var databaseFile: File? = null

    /** 内存删除记录集合。 */
    private val deletedIds: MutableSet<Long> = ConcurrentHashMap.newKeySet()

    /** 初始化数据仓库。 */
    fun init(context: Context) {
        if (database != null) return
        synchronized(this) {
            if (database != null) return
            var opened: SQLiteDatabase? = null
            var file: File? = null
            try {
                val dir = context.getDir(DIR_NAME, Context.MODE_PRIVATE)
                val dbFile = File(dir, DB_NAME)
                file = dbFile
                val db = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
                opened = db
                createTables(db)
                loadDeletedIds(db)
                XLog.d(TAG, "数据仓库已就绪：${dbFile.name}")
            } catch (throwable: Throwable) {
                XLog.w(TAG, "数据仓库打不开，删除记录与编辑备份本次不可用："
                        + throwable.message)
                if (opened != null) {
                    try {
                        opened.close()
                    } catch (_: Throwable) {
                    }
                }
                opened = null
            }
            database = opened
            databaseFile = file
        }
    }

    /** 取得配置分区。 */
    fun preferences(context: Context, namespace: String): SharedPreferences =
            databasePreferences(context, namespace)

    internal fun databasePreferences(context: Context, namespace: String): DatabasePreferences {
        init(context)
        val db = checkNotNull(database) { "数据仓库不可用" }
        return DatabasePreferences(db, namespace)
    }

    /** 建表与索引。 */
    private fun createTables(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS module_preferences("
                + "namespace TEXT NOT NULL,key TEXT NOT NULL,kind TEXT NOT NULL,value TEXT NOT NULL,"
                + "PRIMARY KEY(namespace,key))")
        db.execSQL("CREATE TABLE IF NOT EXISTS sns_deleted("
                + "sns_id INTEGER PRIMARY KEY,"
                + "deleted_at INTEGER NOT NULL)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_sns_deleted_at ON sns_deleted(deleted_at)")
        db.execSQL("CREATE TABLE IF NOT EXISTS edit_backup("
                + "msg_id TEXT PRIMARY KEY,"
                + "content TEXT NOT NULL,"
                + "created_at INTEGER NOT NULL,"
                + "fail_count INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_edit_backup_at ON edit_backup(created_at)")
        db.execSQL("CREATE TABLE IF NOT EXISTS edit_backup_quote("
                + "msg_id TEXT PRIMARY KEY,"
                + "quoted_msg_id INTEGER NOT NULL,"
                + "content TEXT NOT NULL,"
                + "created_at INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS edit_backup_v2("
                + "backup_key TEXT PRIMARY KEY,account TEXT NOT NULL,msg_id TEXT NOT NULL,"
                + "identity TEXT NOT NULL,content TEXT NOT NULL,expected_content TEXT NOT NULL,"
                + "previous_content TEXT NOT NULL,quoted_identity TEXT,quoted_content TEXT,"
                + "quoted_expected TEXT,quoted_previous TEXT,created_at INTEGER NOT NULL,"
                + "fail_count INTEGER NOT NULL DEFAULT 0)")
        ensureMessageTimeOverrideTable(db)
        db.execSQL("CREATE TABLE IF NOT EXISTS module_logs("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "created_at INTEGER NOT NULL,"
                + "priority INTEGER NOT NULL,"
                + "tag TEXT NOT NULL,"
                + "process TEXT NOT NULL,"
                + "message TEXT NOT NULL,"
                + "sampled INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_module_logs_time ON module_logs(created_at)")
        db.execSQL("CREATE TABLE IF NOT EXISTS module_log_state("
                + "k TEXT PRIMARY KEY,"
                + "v INTEGER NOT NULL)")
    }

    /** 时间覆盖表按当前字段建立，旧字段表直接重建。 */
    private fun ensureMessageTimeOverrideTable(db: SQLiteDatabase) {
        val columns = ArrayList<String>()
        db.rawQuery("PRAGMA table_info(message_time_override)", null).use { cursor ->
            while (cursor.moveToNext()) columns.add(cursor.getString(1))
        }
        if ("format" in columns) return
        if (columns.isNotEmpty()) db.execSQL("DROP TABLE IF EXISTS message_time_override")
        db.execSQL("CREATE TABLE IF NOT EXISTS message_time_override("
                + "account TEXT NOT NULL,msg_id INTEGER NOT NULL,format TEXT NOT NULL,talker TEXT NOT NULL,"
                + "create_time INTEGER NOT NULL,override_ms INTEGER NOT NULL,updated_at INTEGER NOT NULL,"
                + "PRIMARY KEY(account,msg_id,format))")
    }

    /** 载入删除记录到内存。 */
    private fun loadDeletedIds(db: SQLiteDatabase) {
        val ids = HashSet<Long>()
        try {
            db.rawQuery("SELECT sns_id FROM sns_deleted", null).use { cursor ->
                while (cursor.moveToNext()) {
                    ids.add(cursor.getLong(0))
                }
            }
        } catch (throwable: Throwable) {
            XLog.w(TAG, "读取删除记录失败：" + XLog.errorType(throwable))
        }
        deletedIds.clear()
        deletedIds.addAll(ids)
    }

    /** 该动态是否被记录为已删除。 */
    fun isDeleted(snsId: Long): Boolean = snsId != 0L && deletedIds.contains(snsId)

    /** 记录一条删除事件。 */
    @Synchronized
    fun markDeleted(snsId: Long) {
        val db = database ?: return
        if (snsId == 0L || deletedIds.contains(snsId)) return
        try {
            insertDeleted(db, snsId, System.currentTimeMillis())
            deletedIds.add(snsId)
            XLog.i(TAG, "删除记录已保存：动态 " + java.lang.Long.toUnsignedString(snsId))
        } catch (throwable: Throwable) {
            XLog.w(TAG, "写入删除记录失败：" + XLog.errorType(throwable))
        }
    }

    /** 删除记录数。 */
    fun deletedCount(): Int = deletedCountOrNull() ?: 0

    internal fun deletedCountOrNull(): Int? = queryCountOrNull("SELECT COUNT(*) FROM sns_deleted")

    /** 全部删除记录的 snsId 快照。 */
    fun deletedIdList(): List<Long> = ArrayList(deletedIds)

    /** 移除单条删除记录。 */
    @Synchronized
    fun removeDeleted(snsId: Long) {
        if (!deletedIds.contains(snsId)) {
            SnsMarkStore.remove(snsId)
            return
        }
        val db = database
        if (db == null) {
            deletedIds.remove(snsId)
            SnsMarkStore.remove(snsId)
            return
        }
        try {
            db.execSQL("DELETE FROM sns_deleted WHERE sns_id = ?", arrayOf<Any>(snsId))
            deletedIds.remove(snsId)
            SnsMarkStore.remove(snsId)
        } catch (throwable: Throwable) {
            XLog.w(TAG, "移除删除记录失败：" + XLog.errorType(throwable))
        }
    }

    /** 编辑备份的事务存储。 */
    internal val editBackups: EditBackupStore = object : EditBackupStore {
        @Synchronized
        override fun read(msgId: String): EditBackup? {
            val db = checkNotNull(database) { "编辑备份数据库未就绪" }
            return db.rawQuery("SELECT * FROM edit_backup_v2 WHERE backup_key = ?",
                    arrayOf(msgId)).use { cursor ->
                if (cursor.moveToFirst()) readEditBackup(cursor) else null
            }
        }

        @Synchronized
        override fun save(backup: EditBackup): EditBackup? {
            val identity = requireNotNull(backup.identity) { "编辑消息身份未知" }
            require(identity.valid && backup.msgId == identity.msgId.toString())
            backup.quoted?.let {
                val quotedIdentity = requireNotNull(it.identity) { "引用消息身份未知" }
                require(quotedIdentity.valid && quotedIdentity.msgId == it.msgId &&
                        quotedIdentity.account == identity.account &&
                        quotedIdentity.databasePath == identity.databasePath &&
                        quotedIdentity.talker == identity.talker && quotedIdentity.key != identity.key)
            }
            val db = checkNotNull(database) { "编辑备份数据库未就绪" }
            db.beginTransaction()
            try {
                val key = backup.key
                val existing = read(key)
                if (existing == null) {
                    val count = db.rawQuery("SELECT COUNT(*) FROM edit_backup_v2 WHERE account = ?",
                            arrayOf(identity.account)).use {
                        check(it.moveToFirst())
                        it.getInt(0)
                    }
                    check(count < MAX_BACKUP) { "编辑备份已达上限，请先恢复或清理备份" }
                }
                val saved = existing?.update(backup) ?: backup
                val quoted = saved.quoted
                if (existing == null) {
                    db.execSQL("INSERT INTO edit_backup_v2(backup_key,account,msg_id,identity,content,"
                            + "expected_content,previous_content,quoted_identity,quoted_content,"
                            + "quoted_expected,quoted_previous,created_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                            arrayOf<Any?>(key, identity.account, saved.msgId, identity.encode(), saved.content,
                                    saved.expectedContent, saved.previousContent, quoted?.identity?.encode(),
                                    quoted?.content, quoted?.expectedContent, quoted?.previousContent,
                                    System.currentTimeMillis()))
                } else {
                    db.execSQL("UPDATE edit_backup_v2 SET expected_content=?,previous_content=?,"
                            + "quoted_identity=?,quoted_content=?,quoted_expected=?,quoted_previous=? "
                            + "WHERE backup_key=?", arrayOf<Any?>(saved.expectedContent, saved.previousContent,
                                    quoted?.identity?.encode(), quoted?.content, quoted?.expectedContent,
                                    quoted?.previousContent, key))
                }
                check(read(key) == saved) { "编辑备份写入校验失败" }
                db.setTransactionSuccessful()
                return saved
            } finally {
                db.endTransaction()
            }
        }

        @Synchronized
        override fun delete(msgId: String, expected: EditBackup?): Boolean {
            val db = database ?: return false
            return try {
                db.beginTransaction()
                try {
                    if (expected != null && read(msgId) != expected) return false
                    db.delete("edit_backup_v2", "backup_key = ?", arrayOf(msgId))
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
                true
            } catch (error: Exception) {
                XLog.w(TAG, "删除编辑备份失败：${XLog.errorType(error)}")
                false
            }
        }
    }

    private fun readEditBackup(cursor: Cursor): EditBackup {
        fun text(name: String): String = cursor.getString(cursor.getColumnIndexOrThrow(name))
        val identity = EditMessageIdentity.decode(text("identity"))
        check(text("backup_key") == identity.key && text("account") == identity.account &&
                text("msg_id") == identity.msgId.toString())
        val quoted = if (cursor.isNull(cursor.getColumnIndexOrThrow("quoted_identity"))) null else {
            val quotedIdentity = EditMessageIdentity.decode(text("quoted_identity"))
            check(quotedIdentity.account == identity.account && quotedIdentity.databasePath == identity.databasePath &&
                    quotedIdentity.talker == identity.talker && quotedIdentity.key != identity.key)
            QuotedEditBackup(quotedIdentity.msgId, text("quoted_content"), quotedIdentity,
                    text("quoted_expected"), text("quoted_previous"))
        }
        return EditBackup(identity.msgId.toString(), text("content"), quoted, identity,
                text("expected_content"), text("previous_content"))
    }

    /** 全部消息时间显示覆盖记录。 */
    @Synchronized
    fun messageTimeOverrides(): List<MessageTimeOverride> {
        val entries = ArrayList<MessageTimeOverride>()
        val db = database ?: return entries
        try {
            db.rawQuery("SELECT account,msg_id,format,talker,create_time,override_ms FROM message_time_override", null)
                    .use { cursor ->
                        while (cursor.moveToNext()) {
                            val entry = MessageTimeOverride(cursor.getString(0), cursor.getLong(1),
                                    cursor.getString(2), cursor.getString(3), cursor.getLong(4),
                                    cursor.getLong(5))
                            if (entry.valid) entries.add(entry)
                        }
                    }
        } catch (throwable: Throwable) {
            XLog.w(TAG, "读取消息时间覆盖列表失败：" + XLog.errorType(throwable))
        }
        return entries
    }

    /** 保存一条消息时间显示覆盖。 */
    @Synchronized
    fun saveMessageTimeOverride(override: MessageTimeOverride): Boolean {
        if (!override.valid) return false
        val db = database ?: return false
        return try {
            db.execSQL("INSERT OR REPLACE INTO message_time_override"
                    + "(account,msg_id,format,talker,create_time,override_ms,updated_at) VALUES(?,?,?,?,?,?,?)",
                    arrayOf<Any>(override.account, override.msgId, override.format, override.talker,
                            override.createTimeSeconds, override.overrideMillis, System.currentTimeMillis()))
            true
        } catch (throwable: Throwable) {
            XLog.w(TAG, "保存消息时间覆盖失败：" + XLog.errorType(throwable))
            false
        }
    }

    /** 删除一条消息时间显示覆盖。 */
    @Synchronized
    fun deleteMessageTimeOverride(account: String, msgId: Long, format: String, talker: String,
                                  createTimeSeconds: Long): Boolean {
        if (account.isBlank() || msgId <= 0L || format.isBlank() || talker.isBlank() ||
                createTimeSeconds <= 0L) return false
        val db = database ?: return false
        return try {
            db.delete("message_time_override",
                    "account=? AND msg_id=? AND format=? AND talker=? AND create_time=?",
                    arrayOf(account, msgId.toString(), format, talker, createTimeSeconds.toString()))
            true
        } catch (throwable: Throwable) {
            XLog.w(TAG, "删除消息时间覆盖失败：" + XLog.errorType(throwable))
            false
        }
    }

    /** 消息时间显示覆盖条数。 */
    fun messageTimeOverrideCount(): Int = messageTimeOverrideCountOrNull() ?: 0

    internal fun messageTimeOverrideCountOrNull(): Int? =
            queryCountOrNull("SELECT COUNT(*) FROM message_time_override")

    /** 清空全部消息时间显示覆盖。 */
    @Synchronized
    fun clearMessageTimeOverrides(): Int {
        val db = checkNotNull(database) { "时间显示记录暂不可用，请重试" }
        return try {
            db.delete("message_time_override", null, null)
        } catch (throwable: Throwable) {
            XLog.w(TAG, "清空消息时间覆盖失败：" + XLog.errorType(throwable))
            throw IllegalStateException("恢复时间显示失败，记录已保留，请重试", throwable)
        }
    }

    /** 备份条数。 */
    fun backupCount(): Int = backupCountOrNull() ?: 0

    internal fun backupCountOrNull(): Int? = queryCountOrNull(
            "SELECT (SELECT COUNT(*) FROM edit_backup) + (SELECT COUNT(*) FROM edit_backup_v2)")

    /** 无账号归属的旧编辑备份数。 */
    fun legacyBackupCount(): Int = queryCountOrNull("SELECT COUNT(*) FROM edit_backup") ?: 0

    /** 全部编辑备份的快照。 */
    internal fun backupEntries(): List<EditBackup> {
        val entries = ArrayList<EditBackup>()
        val db = database ?: return entries
        try {
            db.rawQuery("SELECT * FROM edit_backup_v2", null).use { cursor ->
                while (cursor.moveToNext()) {
                    try {
                        entries.add(readEditBackup(cursor))
                    } catch (error: Exception) {
                        XLog.w(TAG, "备份身份记录不可读，已保留：${error.javaClass.simpleName}")
                    }
                }
            }
        } catch (throwable: Throwable) {
            XLog.w(TAG, "读取编辑备份失败：" + XLog.errorType(throwable))
        }
        return entries
    }

    /** 记录一次备份恢复失败。 */
    fun markBackupFailed(msgId: String?) {
        val db = database
        if (db == null || msgId == null) return
        try {
            db.execSQL("UPDATE edit_backup_v2 SET fail_count = fail_count + 1 WHERE backup_key = ?",
                    arrayOf<Any>(msgId))
        } catch (throwable: Throwable) {
            XLog.w(TAG, "记录备份失败次数失败：" + XLog.errorType(throwable))
        }
    }

    /** 多次恢复失败的备份数。 */
    fun failedBackupCount(): Int = failedBackupCountOrNull() ?: 0

    internal fun failedBackupCountOrNull(): Int? = queryCountOrNull(
            "SELECT (SELECT COUNT(*) FROM edit_backup WHERE fail_count >= " + FORCE_CLEAR_THRESHOLD
                    + ") + (SELECT COUNT(*) FROM edit_backup_v2 WHERE fail_count >= "
                    + FORCE_CLEAR_THRESHOLD + ")"
    )

    /** 清除无法恢复的备份。 */
    fun clearFailedBackups(): Int {
        val db = database ?: return 0
        return try {
            db.beginTransaction()
            try {
                val args = arrayOf(FORCE_CLEAR_THRESHOLD.toString())
                db.execSQL("DELETE FROM edit_backup_quote WHERE msg_id IN"
                        + " (SELECT msg_id FROM edit_backup WHERE fail_count >= ?)", args)
                val removed = db.delete("edit_backup", "fail_count >= ?", args) +
                        db.delete("edit_backup_v2", "fail_count >= ?", args)
                db.setTransactionSuccessful()
                removed
            } finally {
                db.endTransaction()
            }
        } catch (throwable: Throwable) {
            XLog.w(TAG, "清除无法恢复的备份失败：" + XLog.errorType(throwable))
            0
        }
    }

    internal fun fileBytesOrNull(): Long? =
            databaseFile?.takeIf { database?.isOpen == true && it.isFile }?.length()

    /** 分区内的键数量，设置页按分区显示占用条数。 */
    fun namespaceCount(namespace: String): Int = namespaceCountOrNull(namespace) ?: 0

    internal fun namespaceCountOrNull(namespace: String): Int? = queryCountOrNull(
            "SELECT COUNT(*) FROM module_preferences WHERE namespace = ?",
            arrayOf(namespace))

    /** 本宿主全部账号的真实评论原文归档数。 */
    internal fun snsCommentArchiveCountOrNull(): Int? = queryCountOrNull(
            "SELECT COUNT(*) FROM module_preferences WHERE namespace GLOB ? AND key GLOB 'node:*'",
            arrayOf("$SNS_COMMENT_ARCHIVE_PREFIX*"))

    /** 清空真实评论归档、索引与删除标记，返回原文节点数。 */
    @Synchronized
    internal fun clearSnsCommentArchive(): Int {
        val db = checkNotNull(database) { "评论历史归档暂不可用，请重试" }
        db.beginTransaction()
        try {
            val removed = checkNotNull(snsCommentArchiveCountOrNull()) { "评论历史归档读取失败，请重试" }
            db.delete("module_preferences", "namespace GLOB ?", arrayOf("$SNS_COMMENT_ARCHIVE_PREFIX*"))
            db.setTransactionSuccessful()
            return removed
        } finally {
            db.endTransaction()
        }
    }

    /** 清空一个分区，返回删掉的键数量。 */
    fun clearNamespace(namespace: String): Int {
        val db = database ?: return 0
        return try {
            val before = namespaceCount(namespace)
            db.delete("module_preferences", "namespace = ?", arrayOf(namespace))
            before
        } catch (throwable: Throwable) {
            XLog.w(TAG, "清空数据分区失败：" + XLog.errorType(throwable))
            0
        }
    }

    /** 数据库是否已就绪。 */
    internal fun isOpen(): Boolean = database?.isOpen == true

    /** 追加模块日志并滚动清理过期与超出上限的记录。 */
    @Synchronized
    internal fun appendModuleLogs(entries: List<ModuleLogEntry>): Boolean {
        if (entries.isEmpty()) return true
        val db = database ?: return false
        return try {
            db.beginTransaction()
            try {
                val cutoff = logClearBefore(db)
                val accepted = entries.filter { it.time > cutoff }
                if (accepted.isNotEmpty()) {
                    val statement = db.compileStatement("INSERT INTO module_logs"
                            + "(created_at,priority,tag,process,message,sampled) VALUES(?,?,?,?,?,?)")
                    try {
                        for (entry in accepted) {
                            statement.clearBindings()
                            statement.bindLong(1, entry.time)
                            statement.bindLong(2, entry.priority.toLong())
                            statement.bindString(3, entry.tag)
                            statement.bindString(4, entry.process)
                            statement.bindString(5, entry.message)
                            statement.bindLong(6, if (entry.sampled) 1L else 0L)
                            statement.executeInsert()
                        }
                    } finally {
                        statement.close()
                    }
                }
                val now = System.currentTimeMillis()
                db.delete("module_logs", "created_at < ?",
                        arrayOf((now - MODULE_LOG_RETENTION_MS).toString()))
                db.execSQL("DELETE FROM module_logs WHERE id NOT IN "
                        + "(SELECT id FROM module_logs ORDER BY id DESC LIMIT $MODULE_LOG_MAX_ENTRIES)")
                db.setTransactionSuccessful()
                true
            } finally {
                db.endTransaction()
            }
        } catch (_: Throwable) {
            false
        }
    }

    /** 读取最近保留的模块日志，按时间倒序。 */
    @Synchronized
    internal fun moduleLogs(): List<ModuleLogEntry> {
        val db = database ?: return emptyList()
        val entries = ArrayList<ModuleLogEntry>()
        val minTime = System.currentTimeMillis() - MODULE_LOG_RETENTION_MS
        try {
            db.rawQuery("SELECT id,created_at,priority,tag,process,message,sampled FROM module_logs "
                    + "WHERE created_at >= ? ORDER BY created_at DESC, id DESC LIMIT $MODULE_LOG_MAX_ENTRIES",
                    arrayOf(minTime.toString())).use { cursor ->
                while (cursor.moveToNext()) {
                    entries.add(ModuleLogEntry(cursor.getLong(0), cursor.getLong(1), cursor.getInt(2),
                            cursor.getString(3), cursor.getString(4), cursor.getString(5),
                            cursor.getInt(6) != 0))
                }
            }
        } catch (_: Throwable) {
            entries.clear()
        }
        return entries
    }

    /** 清空全部进程的模块日志，返回删除条数。 */
    @Synchronized
    fun clearModuleLogs(): Int {
        val db = checkNotNull(database) { "模块数据库不可用" }
        db.beginTransaction()
        try {
            val removed = db.delete("module_logs", null, null)
            markLogClear(db, System.currentTimeMillis())
            db.setTransactionSuccessful()
            return removed
        } finally {
            db.endTransaction()
        }
    }

    private fun logClearBefore(db: SQLiteDatabase): Long =
            db.rawQuery("SELECT v FROM module_log_state WHERE k = ?",
                    arrayOf("clear_before")).use { cursor ->
                if (cursor.moveToFirst()) cursor.getLong(0) else 0L
            }

    private fun markLogClear(db: SQLiteDatabase, time: Long) {
        db.execSQL("INSERT OR REPLACE INTO module_log_state(k,v) VALUES(?,?)",
                arrayOf<Any>("clear_before", time))
    }

    /** 清空模块全部业务数据，返回删除的记录数。 */
    @Synchronized
    fun clearAll(): Int {
        val db = checkNotNull(database) { "模块数据库不可用" }
        var removed = 0
        db.beginTransaction()
        try {
            for (table in listOf("module_preferences", "sns_deleted", "edit_backup",
                    "edit_backup_quote", "edit_backup_v2", "message_time_override", "module_logs")) {
                removed += db.delete(table, null, null)
            }
            markLogClear(db, System.currentTimeMillis())
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        deletedIds.clear()
        return removed
    }

    /** 插入删除记录。 */
    private fun insertDeleted(db: SQLiteDatabase, snsId: Long, deletedAt: Long) {
        db.execSQL("INSERT OR REPLACE INTO sns_deleted(sns_id, deleted_at) VALUES(?,?)",
                arrayOf<Any>(snsId, deletedAt))
    }

    /** 查询失败时返回空，区别于有效计数 0。 */
    private fun queryCountOrNull(sql: String, args: Array<String>? = null): Int? {
        val db = database ?: return null
        return try {
            db.rawQuery(sql, args).use { cursor ->
                if (cursor.moveToFirst()) cursor.getInt(0) else null
            }
        } catch (_: Throwable) {
            null
        }
    }
}
