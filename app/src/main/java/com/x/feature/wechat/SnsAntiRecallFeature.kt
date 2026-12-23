package com.x.feature.wechat

import com.x.config.ConfigSource
import com.x.compat.SnsStorageTargets
import com.x.config.XConfig
import com.x.core.Reflect
import com.x.core.XLog
import com.x.data.XDataStore
import com.x.diagnostics.XDiagnostics
import com.x.feature.Feature
import com.x.feature.FeatureContext
import com.x.feature.FeatureRegistry
import com.x.feature.FeatureSpec
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.regex.Matcher
import java.util.regex.Pattern

private const val TAG = "X/SnsAntiRecall"

/**
 * 朋友圈防删除：拦截 SnsInfo 的删除动作，让动态在本地始终保留。
 *
 * 时间线查询是 `where (sourceType & 2 != 0)`，bit 2 置位即时间线可见，删除就是清掉这个位；
 * 清位走 `UPDATE SnsInfo SET sourceType = sourceType & <mask>`，物理删除是 `delete(J)`。
 *
 * 拦截策略是「保住可见位 + 让查询条件恒真」，模块不主动清任何位：
 * - 查询改写：把可见位条件改成恒真，消除「补位—清位互刷」；
 * - `(J,SnsInfo)Z` 更新与 `(SnsInfo)Z` 覆盖写入：库里可见而新对象被清位 → 记账并补位；
 * - 清位 UPDATE：掩码清可见位时改写掩码保住它，并解析 snsId 记账；
 * - `delete(J)`：快照 → 记账 → 直接拦下。
 */
class SnsAntiRecallFeature : Feature {

    /** 功能元数据。 */
    override val spec: FeatureSpec = FeatureRegistry.find("sns_anti_recall")!!

    /** 开关来源，回调内实时读。 */
    private var config: ConfigSource? = null

    /** 安装删除、逻辑删除识别、清位改写、时间窗口与过期清理钩子。 */
    override fun install(context: FeatureContext) {
        config = context.config
        hookStorageDelete(context)
        runCatching { SnsCommentAntiRecallFeature.install(context) }.onFailure { error ->
            XLog.w(TAG, "评论防删除安装失败：${XLog.errorType(error)}")
            XDiagnostics.recordFeatureIssue(context.diagnostics, spec.id, "评论防删除暂不可用", required = false)
        }
    }

    override fun onAppearanceChanged(featureId: String) {
        if (featureId == spec.id) SnsCommentAntiRecallFeature.onAppearanceChanged()
    }

    private fun enabled(): Boolean {
        val current = config ?: return false
        return FeatureSwitch.on(
                current,
                XConfig.KEY_SNS_ANTI_RECALL,
                XConfig.DEFAULT_SNS_ANTI_RECALL
        )
    }

    /** 按 delete(J) 的声明类派生快照、写回、覆盖写入与时间线查询方法。 */
    private fun hookStorageDelete(context: FeatureContext) {
        val delete = context.target("sns_delete")
        if (delete == null) {
            XLog.w(TAG, "未定位到 SnsInfoStorage.delete(long)，物理删除拦截不可用")
            return
        }
        val owner = delete.declaringClass
        val targets = SnsStorageTargets.of(context)
        snsTargets = targets
        XLog.i(TAG, "朋友圈存储层：删除方法 " + delete.name +
                " snapshot=" + (targets.snapshot?.name ?: "无") +
                " update=" + targets.updates.size + " 个" +
                " replace=" + targets.replaces.size + " 个" +
                " filterUpdate=" + targets.filterUpdates.size + " 个" +
                " timelineCursor=" + targets.timelineCursors.size + " 个" +
                " cleanDbExpire=" + (targets.cleanDbExpire?.name ?: "无"))
        accessible(targets.snapshot)

        hookDeleteMethod(context, delete, targets.snapshot)
        for (method in targets.updates) hookUpdateMethod(context, method, targets.snapshot)
        for (method in targets.replaces) hookReplaceMethod(context, method, targets.snapshot)
        hookFilterUpdate(context, targets.filterUpdates)
        hookTimelineCursors(context, targets.timelineCursors)
        hookStorageQueries(context, owner, targets.timelineCursors)
        hookCleanDbExpire(context, targets.cleanDbExpire)
        hookStorageConstructor(context, owner)
    }

    /**
     * 所有带 SQL 参数的 Cursor 查询方法：调用前确保改写已挂载。
     *
     * 个人主页的首次查询不经过时间线入口，只靠存储构造挂载会漏掉冷启动那次，
     * 表现是必须先刷一次朋友圈，个人主页才看得到超出可见范围的动态。
     */
    private fun hookStorageQueries(
            context: FeatureContext,
            owner: Class<*>,
            timeLine: List<Method>
    ) {
        var hooked = 0
        for (method in SnsStorageTargets.declaredMatching(owner) { candidate ->
            !java.lang.reflect.Modifier.isStatic(candidate.modifiers) &&
                    android.database.Cursor::class.java.isAssignableFrom(candidate.returnType) &&
                    candidate.parameterTypes.any { it == String::class.java }
        }) {
            if (timeLine.contains(method)) continue
            try {
                context.hooks.hook(
                        method,
                        XposedInterface.Hooker { chain ->
                            ensureSqlRewrite(context, chain.thisObject)
                            chain.proceed()
                        },
                        "x.sns_anti_recall.query." + method.name
                )
                hooked++
            } catch (t: Throwable) {
                XLog.w(TAG, "挂接查询前置 " + method.name + " 失败：" + t.message)
            }
        }
        XLog.i(TAG, "查询前置挂载点 " + hooked + " 个（时间线入口另有 " + timeLine.size + " 个）")
    }

    /**
     * 存储实例一创建就挂 SQL 改写。
     *
     * 懒挂载会漏掉冷启动时个人主页先于时间线发起的那次查询，表现是重启微信后
     * 必须先进一次朋友圈，个人主页才看得到被删动态。
     */
    private fun hookStorageConstructor(context: FeatureContext, storageClass: Class<*>) {
        var hooked = 0
        for (constructor: Constructor<*> in storageClass.declaredConstructors) {
            try {
                context.hooks.hook(
                        constructor,
                        XposedInterface.Hooker { chain ->
                            val result = chain.proceed()
                            // 设置页要删动态时只有这里能拿到实例。
                            storageInstance = WeakReference(chain.thisObject)
                            ensureSqlRewrite(context, chain.thisObject)
                            result
                        },
                        "x.sns_anti_recall.sql.init"
                )
                hooked++
            } catch (t: Throwable) {
                XLog.w(TAG, "挂接存储构造失败：" + t.message)
            }
        }
        XLog.i(TAG, "已挂接存储构造 " + storageClass.name + " 共 " + hooked + " 个")
    }

    /**
     * 主列表 Cursor 查询 `(String,int,int)Cursor`：改写 SQL 并取消时间窗口。
     *
     * SQL 里的 `AND createTime >= <第二个 int>` 是「仅三天可见」在本地唯一的时间条件，
     * 只补 sourceType 位对它无效，必须把这个下界置 0。
     */
    private fun hookTimelineCursors(context: FeatureContext, cursors: List<Method>) {
        for (method in cursors) {
            try {
                context.hooks.hook(
                        method,
                        XposedInterface.Hooker { chain ->
                            ensureSqlRewrite(context, chain.thisObject)
                            val args = chain.args
                            val window = args.getOrNull(1)
                            // 受限查询才会带可见范围下界，记下来给详情页判断范围外动态。
                            if (window is Int) SnsSupport.recordTimelineFloor(window.toLong())
                            // 开关在回调内读：SQL 改写挂上后一直存在，关掉开关要立刻恢复原行为。
                            if (!enabled() || args.size < 3) {
                                chain.proceed()
                            } else {
                                if (window is Int && window >= SnsSupport.TIMELINE_WINDOW_MIN) {
                                    val mutated = args.toTypedArray()
                                    mutated[1] = 0
                                    XLog.i(TAG, "取消时间窗口：时间阈值 $window 秒 → 0（" +
                                            method.name + "）")
                                    XDiagnostics.hit(context.diagnostics, spec.id)
                                    proceedWith(chain, mutated)
                                } else {
                                    chain.proceed()
                                }
                            }
                        },
                        "x.sns_anti_recall.cursor." + method.name
                )
                XLog.i(TAG, "已挂接主列表 Cursor 查询：" + method.name)
            } catch (t: Throwable) {
                XLog.w(TAG, "挂接主列表 Cursor 查询 " + method.name + " 失败：" + t.message)
            }
        }
    }

    /**
     * 把存储层底下的数据库查询入口挂上 SQL 改写，每个数据库类只挂一次。
     *
     * 这里不判开关：关闭状态下也要挂好，否则「关着启动、再打开开关」必须重启微信
     * 才有改写。开关判断放在回调里，关闭时原样放行。
     */
    private fun ensureSqlRewrite(context: FeatureContext, storage: Any?) {
        if (storage == null) return
        // 去重放在解析之前：底层库只解析一次，之后每次查询都只是一次集合查找。
        val type = storage.javaClass
        if (!sqlRewriteHooked.add(type)) return
        val database = databaseOf(storage) ?: run {
            sqlRewriteHooked.remove(type)
            return
        }
        var hooked = 0
        for (candidate in database.javaClass.methods) {
            if (!isRawQuery(candidate)) continue
            try {
                context.hooks.hook(
                        candidate,
                        XposedInterface.Hooker { chain ->
                            if (!enabled()) {
                                chain.proceed()
                            } else {
                                val args = chain.args
                                var mutated: Array<Any?>? = null
                                for (index in args.indices) {
                                    val sql = args[index] as? String ?: continue
                                    val rewritten = rewriteSnsSql(sql) ?: continue
                                    val copy = mutated ?: args.toTypedArray().also { mutated = it }
                                    copy[index] = rewritten
                                    XDiagnostics.hit(context.diagnostics, spec.id)
                                }
                                val changed = mutated
                                if (changed == null) chain.proceed()
                                else proceedWith(chain, changed)
                            }
                        },
                        "x.sns_anti_recall.sql." + candidate.name
                )
                hooked++
            } catch (t: Throwable) {
                XLog.w(TAG, "挂接查询改写 " + candidate.name + " 失败：" + t.message)
            }
        }
        val deleted = hookSqlDelete(context, database)
        XLog.i(TAG, "查询改写已挂接：" + database.javaClass.name + " 共 " + hooked +
                " 个查询入口，" + deleted + " 个删除入口")
    }

    /** 拦下绕过 delete(J) 的裸 SQL 删除，避免动态被清走却不知情。 */
    private fun hookSqlDelete(context: FeatureContext, database: Any): Int {
        var hooked = 0
        for (candidate in database.javaClass.methods) {
            if (!isSqlDelete(candidate)) continue
            val returnsVoid = candidate.returnType == java.lang.Void.TYPE
            try {
                context.hooks.hook(
                        candidate,
                        XposedInterface.Hooker { chain ->
                            val sql = chain.args.firstOrNull { it is String } as? String
                            if (!enabled() || sql == null || !isSnsDeleteSql(sql)) {
                                chain.proceed()
                            } else {
                                XLog.i(TAG, "拦下 SQL 级删除：" + abbrev(sql))
                                XDiagnostics.hit(context.diagnostics, spec.id)
                                if (returnsVoid) null else 0
                            }
                        },
                        "x.sns_anti_recall.delete_sql." + candidate.name
                )
                hooked++
            } catch (t: Throwable) {
                XLog.w(TAG, "挂接 SQL 级删除 " + candidate.name + " 失败：" + t.message)
            }
        }
        return hooked
    }

    private fun isSqlDelete(method: Method): Boolean {
        val name = method.name
        if (name != "execSQL" && name != "execSQLWithArgs" && name != "delete") return false
        if (method.parameterTypes.none { it == String::class.java }) return false
        val type = method.returnType
        return type == java.lang.Void.TYPE || type == java.lang.Integer.TYPE ||
                type == java.lang.Long.TYPE
    }

    private fun isSnsDeleteSql(sql: String): Boolean =
            sql.contains("DELETE", ignoreCase = true) && sql.contains("SnsInfo", ignoreCase = true)

    /** 从存储实例取出底层 WCDB 数据库；拿不到返回 null。 */
    private fun databaseOf(storage: Any): Any? = try {
        val dbField = storage.javaClass.getDeclaredField("d")
        dbField.isAccessible = true
        val snsDb = dbField.get(storage)
        if (snsDb == null) {
            null
        } else {
            val innerField = snsDb.javaClass.getDeclaredField("a")
            innerField.isAccessible = true
            val inner = innerField.get(snsDb)
            when {
                inner == null -> null
                findRawQuery(inner) != null -> inner
                else -> invokeInnerDb(inner)
            }
        }
    } catch (_: Throwable) {
        null
    }

    private fun isRawQuery(method: Method): Boolean {
        val name = method.name
        if (name != "rawQuery" && name != "rawQueryWithFactory" && name != "B") return false
        if (!android.database.Cursor::class.java.isAssignableFrom(method.returnType)) return false
        return method.parameterTypes.any { it == String::class.java }
    }

    /** 取数据库包装器暴露的查询入口；拿不到返回 null。 */
    private fun invokeInnerDb(inner: Any): Any? = try {
        var getter: Method? = null
        for (candidate in inner.javaClass.methods) {
            if (candidate.parameterTypes.isEmpty() && candidate.name == "P") {
                getter = candidate
                break
            }
        }
        getter?.invoke(inner)
    } catch (_: Throwable) {
        null
    }

    /** 找能把原始 SQL 变成 Cursor 的方法：`rawQuery(String,String[])` 或混淆的 `B`。 */
    private fun findRawQuery(database: Any?): Method? {
        if (database == null) return null
        for (candidate in database.javaClass.methods) {
            val params = candidate.parameterTypes
            if (params.size == 2 && params[0] == String::class.java &&
                    android.database.Cursor::class.java.isAssignableFrom(candidate.returnType) &&
                    (candidate.name == "rawQuery" || candidate.name == "B")) {
                return candidate
            }
        }
        return null
    }

    /**
     * 设置页「清理朋友圈缓存」`cleanDbExpireExcludeSelf(JJString,CancellationSignal)V`：
     * 按 `createTime < ?` 批量物理删除旧动态。
     *
     * 这条不经过 delete(J) 与两个逻辑删除入口，行删掉后补位也救不回，所以直接吞掉调用。
     */
    private fun hookCleanDbExpire(context: FeatureContext, method: Method?) {
        if (method == null) {
            XLog.w(TAG, "未定位到过期清理入口，三天可见到期仍可能被物理删除")
            return
        }
        try {
            context.hooks.hook(
                    method,
                    XposedInterface.Hooker { chain ->
                        if (!enabled()) {
                            chain.proceed()
                        } else {
                            val args = chain.args
                            XLog.i(TAG, "拦下过期清理 createTime<" + (args.getOrNull(0) ?: "?") +
                                    " limit=" + (args.getOrNull(1) ?: "?") +
                                    " exclude=" + (args.getOrNull(2) ?: "?"))
                            XDiagnostics.hit(context.diagnostics, spec.id)
                            null
                        }
                    },
                    "x.sns_anti_recall.clean." + method.name
            )
            XLog.i(TAG, "已挂接过期清理拦截点：" + method.name)
        } catch (t: Throwable) {
            XLog.w(TAG, "挂接过期清理 " + method.name + " 失败：" + t.message)
        }
    }

    /**
     * 物理删除：快照 → 校验这一行确实是可见动态 → 记账 → 拦下删除。
     *
     * 发朋友圈时微信会先对尚未落库的 snsId 调一次 delete，库里查不到行；
     * 无条件拦下并记账会让刚发的动态立刻被标成「已删除」。草稿/发送中/已隐藏的行
     * 缺可见位，删掉不影响时间线，也不该记账。
     */
    private fun hookDeleteMethod(
            context: FeatureContext,
            deleteMethod: Method,
            snapshotMethod: Method?
    ) {
        try {
            context.hooks.hook(
                    deleteMethod,
                    XposedInterface.Hooker { chain ->
                        when {
                            // 设置页发起的清理，删的就是这些动态本身。
                            PURGE.get() == true -> chain.proceed()
                            !enabled() -> chain.proceed()
                            else -> {
                                val args = chain.args
                                val snsId = args.firstOrNull()
                                        ?.let { (it as? Number)?.toLong() } ?: 0L
                                val info = snapshot(chain.thisObject, snapshotMethod, snsId)
                                if (info == null) {
                                    // 行不在库里：删的是未落库的 id，不是可见动态。
                                    chain.proceed()
                                } else {
                                    val current = readSourceType(info)
                                    if (current and SnsSupport.SOURCE_TYPE_VISIBLE.toLong() != SnsSupport.SOURCE_TYPE_VISIBLE.toLong()) {
                                        XLog.i(TAG, "放行不可见行删除 动态 " +
                                                java.lang.Long.toUnsignedString(snsId) +
                                                " sourceType=" + current)
                                        chain.proceed()
                                    } else {
                                        recordDeleted(snsId)
                                        XDiagnostics.hit(context.diagnostics, spec.id)
                                        XLog.i(TAG, "拦下物理删除 动态 " +
                                                java.lang.Long.toUnsignedString(snsId) +
                                                " sourceType=" + current)
                                        true
                                    }
                                }
                            }
                        }
                    },
                    "x.sns_anti_recall.delete"
            )
        } catch (t: Throwable) {
            XLog.w(TAG, "挂接 delete(J) 失败：" + t.message)
        }
    }

    /**
     * 逻辑删除识别：库里可见位齐全而新对象被清位才算删除。
     * 命中则记账并补位再放行，其余更新原样放行，绝不主动清任何位。
     */
    private fun hookUpdateMethod(
            context: FeatureContext,
            updateMethod: Method,
            snapshotMethod: Method?
    ) {
        try {
            context.hooks.hook(
                    updateMethod,
                    XposedInterface.Hooker { chain ->
                        val args = chain.args
                        val snsIdArg = args.getOrNull(0) as? Number
                        val info = args.getOrNull(1)
                        if (!enabled() || args.size < 2 || snsIdArg == null || info == null) {
                            chain.proceed()
                        } else {
                            val snsId = snsIdArg.toLong()
                            val tracked = XDataStore.isDeleted(snsId)
                            val incoming = readSourceType(info)
                            when {
                                incoming and SnsSupport.SOURCE_TYPE_VISIBLE.toLong() ==
                                        SnsSupport.SOURCE_TYPE_VISIBLE.toLong() -> {
                                    val result = chain.proceed()
                                    restoreVisible(snsId, incoming, result == true)
                                    result
                                }
                                // 未记账且新对象 bit2 置位 = 正常同步/可见更新。
                                !tracked && incoming and SnsSupport.SOURCE_TYPE_TIMELINE.toLong() != 0L ->
                                    chain.proceed()
                                else -> {
                                    val stored = snapshot(chain.thisObject, snapshotMethod, snsId)
                                    val current = if (stored == null) 0L else readSourceType(stored)
                                    if (stored == null) {
                                        XLog.w(TAG, "删除对象在库中不存在 动态 " +
                                                java.lang.Long.toUnsignedString(snsId) +
                                                " tracked=" + tracked + " incoming=" + incoming)
                                    }
                                    if (!tracked &&
                                            current and SnsSupport.SOURCE_TYPE_TIMELINE.toLong() == 0L) {
                                        // 未记账且库里不可见：不是新的删除动作。
                                        chain.proceed()
                                    } else {
                                        recordDeleted(snsId)
                                        setTimelineBit(info, incoming)
                                        XDiagnostics.hit(context.diagnostics, spec.id)
                                        XLog.i(TAG, "拦下逻辑删除 动态 " +
                                                java.lang.Long.toUnsignedString(snsId) +
                                                " incoming=" + incoming + " stored=" + current)
                                        chain.proceed()
                                    }
                                }
                            }
                        }
                    },
                    "x.sns_anti_recall.update." + updateMethod.name
            )
        } catch (t: Throwable) {
            XLog.w(TAG, "挂接 " + updateMethod.name + " 失败：" + t.message)
        }
    }

    /**
     * 清位 UPDATE（`UPDATE SnsInfo SET sourceType = sourceType & <mask>`）：
     * 掩码清可见位时改写为保住它们，范围清理不作为删除事件记账。
     */
    private fun hookFilterUpdate(context: FeatureContext, methods: List<Method>) {
        if (methods.isEmpty()) {
            XLog.w(TAG, "未找到清位 UPDATE 入口")
            return
        }
        for (method in methods) hookFilterUpdateMethod(context, method)
        XLog.i(TAG, "已挂接 " + methods.size + " 个清位 UPDATE 入口")
    }

    private fun hookFilterUpdateMethod(context: FeatureContext, method: Method) {
        try {
            context.hooks.hook(
                    method,
                    XposedInterface.Hooker { chain ->
                        if (!enabled()) {
                            chain.proceed()
                        } else {
                            val args = chain.args.toTypedArray()
                            var changed = false
                            for (index in args.indices) {
                                val sql = args[index] as? String ?: continue
                                if (!sql.contains(FILTER_UPDATE_ANCHOR)) continue
                                XLog.i(TAG, "清位 UPDATE[" + method.name + "]: " + abbrev(sql))
                                val rewritten = preserveTimelineBit(sql)
                                if (rewritten != null) {
                                    args[index] = rewritten
                                    changed = true
                                    XDiagnostics.hit(context.diagnostics, spec.id)
                                    XLog.i(TAG, "保住时间线可见位：" + abbrev(rewritten))
                                }
                            }
                            if (changed) proceedWith(chain, args) else chain.proceed()
                        }
                    },
                    "x.sns_anti_recall.filter." + method.name
            )
        } catch (t: Throwable) {
            XLog.w(TAG, "挂接清位 UPDATE " + method.name + " 失败：" + t.message)
        }
    }

    /**
     * 单参 (SnsInfo)Z 覆盖写入（REPLACE INTO）：与 update 同样按
     * 「库里可见位齐全而新对象被清位」认定删除，记账后补位再放行。
     */
    private fun hookReplaceMethod(
            context: FeatureContext,
            method: Method,
            snapshotMethod: Method?
    ) {
        try {
            context.hooks.hook(
                    method,
                    XposedInterface.Hooker { chain ->
                        val info = chain.args.firstOrNull()
                        val snsId = if (info == null) 0L else readSnsId(info)
                        if (!enabled() || info == null || snsId == 0L) {
                            chain.proceed()
                        } else {
                            val tracked = XDataStore.isDeleted(snsId)
                            val incoming = readSourceType(info)
                            when {
                                incoming and SnsSupport.SOURCE_TYPE_VISIBLE.toLong() ==
                                        SnsSupport.SOURCE_TYPE_VISIBLE.toLong() -> {
                                    val result = chain.proceed()
                                    restoreVisible(snsId, incoming, result == true)
                                    result
                                }
                                // 未记账且新对象可见：正常覆盖/新增。
                                !tracked && incoming and SnsSupport.SOURCE_TYPE_TIMELINE.toLong() != 0L ->
                                    chain.proceed()
                                else -> {
                                    val stored = snapshot(chain.thisObject, snapshotMethod, snsId)
                                    val current = if (stored == null) 0L else readSourceType(stored)
                                    if (!tracked &&
                                            current and SnsSupport.SOURCE_TYPE_TIMELINE.toLong() == 0L) {
                                        chain.proceed()
                                    } else {
                                        recordDeleted(snsId)
                                        setTimelineBit(info, incoming)
                                        XDiagnostics.hit(context.diagnostics, spec.id)
                                        XLog.i(TAG, "拦下覆盖写入（" + method.name + "）动态 " +
                                                java.lang.Long.toUnsignedString(snsId) +
                                                " incoming=" + incoming + " stored=" + current)
                                        chain.proceed()
                                    }
                                }
                            }
                        }
                    },
                    "x.sns_anti_recall.replace." + method.name
            )
        } catch (t: Throwable) {
            XLog.w(TAG, "挂接 replace 入口 " + method.name + " 失败：" + t.message)
        }
    }

    private fun snapshot(storage: Any?, method: Method?, snsId: Long): Any? {
        if (storage == null || method == null || snsId == 0L) return null
        return try {
            method.invoke(storage, snsId)
        } catch (t: Throwable) {
            XLog.w(TAG, "读取 SnsInfo 快照失败：" + XLog.errorType(t))
            null
        }
    }

    private fun recordDeleted(snsId: Long) {
        if (snsId != 0L) XDataStore.markDeleted(snsId)
    }

    companion object {

        /** 重新可见的数据写入成功后撤销删除记录与列表状态。 */
        internal fun restoreVisible(snsId: Long, incoming: Long, saved: Boolean) {
            if (!saved || incoming and SnsSupport.SOURCE_TYPE_VISIBLE.toLong() !=
                    SnsSupport.SOURCE_TYPE_VISIBLE.toLong()) return
            val tracked = XDataStore.isDeleted(snsId)
            XDataStore.removeDeleted(snsId)
            if (tracked) {
                XLog.i(TAG, "恢复可见，撤销删除记录 动态 " +
                        java.lang.Long.toUnsignedString(snsId))
            }
        }

        /** 清位 UPDATE 的锚点。 */
        private const val FILTER_UPDATE_ANCHOR = "UPDATE SnsInfo SET sourceType = sourceType &"

        private val MASK_PATTERN = Pattern.compile(
                "sourceType\\s*=\\s*sourceType\\s*&\\s*(-?\\d+)",
                Pattern.CASE_INSENSITIVE
        )
        private val SNS_SELECT_PATTERN = Pattern.compile(
                "select\\s+\\*,\\s*rowid\\s+from\\s+SnsInfo",
                Pattern.CASE_INSENSITIVE
        )
        private val PROFILE_WHERE_PATTERN = Pattern.compile(
                "\\bWHERE\\b[\\s\\S]*?(?:SnsInfo\\.)?userName\\s*=",
                Pattern.CASE_INSENSITIVE
        )
        private val TIMELINE_CONDITION = Pattern.compile(
                "\\(\\s*(?:SnsInfo\\.)?sourceType\\s*&\\s*2\\s*!=\\s*0\\s*\\)",
                Pattern.CASE_INSENSITIVE
        )
        private val PROFILE_CONDITION = Pattern.compile(
                "\\(\\s*(?:SnsInfo\\.)?sourceType\\s*&\\s*128\\s*!=\\s*0\\s*\\)",
                Pattern.CASE_INSENSITIVE
        )
        private val SNS_ID_LOWER_BOUND = Pattern.compile(
                "\\(\\s*snsId\\s*>=",
                Pattern.CASE_INSENSITIVE
        )
        private val SNS_ID_BOUND_VALUE = Pattern.compile(
                "snsId\\s*>=\\s*(\\d+)",
                Pattern.CASE_INSENSITIVE
        )
        private val SOURCE_TYPE_IN = Pattern.compile(
                "\\(\\s*((?:SnsInfo\\.)?sourceType)\\s+in\\s*\\(([^)]*)\\)\\s*\\)",
                Pattern.CASE_INSENSITIVE
        )

        /** 已挂过查询改写的存储类，避免每次刷新重复挂。 */
        private val sqlRewriteHooked: MutableSet<Class<*>> =
                Collections.synchronizedSet(HashSet<Class<*>>())

        private val SNS_ID_METHODS = ConcurrentHashMap<Class<*>, Method>()

        /** 已定位的存储层反射成员，设置页删动态时复用。 */
        @Volatile
        private var snsTargets: SnsStorageTargets? = null

        /** 最近创建出来的存储实例；设置页要动手时只有这里能拿到它。 */
        @Volatile
        private var storageInstance = WeakReference<Any>(null)

        /**
         * 「清空并删除动态」的放行开关。
         *
         * 删除走微信自己的 delete(J)，那正是本功能拦得最死的地方，
         * 不给自己开口子的话设置页点「删除」一行都删不掉。
         */
        private val PURGE = ThreadLocal<Boolean>()

        /** 把改过的参数数组交回宿主；proceed 收的是 Object[]。 */
        @Suppress("UNCHECKED_CAST")
        private fun proceedWith(chain: XposedInterface.Chain, args: Array<Any?>): Any? =
                chain.proceed(args as Array<Any>)

        /**
         * 物理删除这些动态，让它们从时间线和相册一起消失。
         *
         * 走微信自己的 delete(J) 而不是裸 SQL：附件与关联行的级联清理在它内部。
         * 处理过的 snsId 逐条从删除记录里移除，删失败的留下，调用方不需要整体清表。
         *
         * @return 实际删掉的数量；存储实例还没创建（没进过朋友圈）时返回 -1。
         */
        fun purgeMoments(snsIds: Collection<Long>?): Int {
            val storage = storageInstance.get()
            val delete = accessible(snsTargets?.delete)
            if (storage == null || delete == null || snsIds.isNullOrEmpty()) return -1
            var removed = 0
            PURGE.set(true)
            try {
                for (snsId in snsIds) {
                    if (snsId == 0L) continue
                    var handled = false
                    try {
                        handled = delete.invoke(storage, snsId) == true
                    } catch (t: Throwable) {
                        XLog.w(TAG, "删除动态失败 动态 " + java.lang.Long.toUnsignedString(snsId) +
                                ": " + t.message)
                    }
                    if (handled) {
                        XDataStore.removeDeleted(snsId)
                        removed++
                    }
                }
            } finally {
                PURGE.remove()
            }
            XLog.i(TAG, "设置页清理：请求 " + snsIds.size + " 条，实际删除 " + removed + " 条")
            return removed
        }

        /** 改写朋友圈查询 SQL：可见位条件恒真、个人主页白名单补 0/2、取消分页下界。 */
        internal fun rewriteSnsSql(sql: String?): String? {
            if (sql == null || !SNS_SELECT_PATTERN.matcher(sql).find()) return null
            var rewritten = sql
            if (PROFILE_WHERE_PATTERN.matcher(sql).find()) {
                val bound = SNS_ID_BOUND_VALUE.matcher(sql)
                SnsSupport.recordProfileFloor(if (bound.find()) bound.group(1)?.toLongOrNull() ?: 0L else 0L)
                rewritten = enhanceSourceTypeIn(rewritten)
                rewritten = PROFILE_CONDITION.matcher(rewritten).replaceAll("(1=1)")
                if (!rewritten.lowercase(Locale.ROOT).contains("1=1 or snsid")) {
                    rewritten = SNS_ID_LOWER_BOUND.matcher(rewritten).replaceAll("(1=1 or snsId >=")
                }
            } else {
                SnsSupport.recordProfileFloor(0L)
            }
            rewritten = TIMELINE_CONDITION.matcher(rewritten).replaceAll("(1=1)")
            return if (rewritten == sql) null else rewritten
        }

        /** 个人主页的 sourceType 白名单补上 0 与 2，保住被清位的动态。 */
        private fun enhanceSourceTypeIn(sql: String): String {
            val matcher = SOURCE_TYPE_IN.matcher(sql)
            val out = StringBuffer()
            while (matcher.find()) {
                val column = matcher.group(1)
                val values = matcher.group(2)?.trim().orEmpty()
                val existing = HashSet<Int>()
                for (part in values.split(",")) {
                    part.trim().toIntOrNull()?.let { existing.add(it) }
                }
                val replacement = if (existing.contains(0) && existing.contains(2)) {
                    matcher.group(0)
                } else {
                    "(" + column + " in (0,2" +
                            (if (values.isEmpty()) "" else ",$values") + "))"
                }
                matcher.appendReplacement(out, Matcher.quoteReplacement(replacement))
            }
            matcher.appendTail(out)
            return out.toString()
        }

        /** 清位 UPDATE 的掩码若清掉可见位，改写为保住它们。 */
        internal fun preserveTimelineBit(sql: String?): String? {
            if (sql == null) return null
            val matcher = MASK_PATTERN.matcher(sql)
            if (!matcher.find()) return null
            val whole = matcher.group(0) ?: return null
            val digits = matcher.group(1) ?: return null
            val mask = digits.toLongOrNull() ?: return null
            if (mask and SnsSupport.SOURCE_TYPE_VISIBLE.toLong() ==
                    SnsSupport.SOURCE_TYPE_VISIBLE.toLong()) {
                return null
            }
            val kept = whole.replace(
                    digits,
                    (mask or SnsSupport.SOURCE_TYPE_VISIBLE.toLong()).toString()
            )
            return matcher.replaceFirst(Matcher.quoteReplacement(kept))
        }

        private fun abbrev(sql: String?): String {
            if (sql == null) return "null"
            val flat = sql.replace('\n', ' ').replace('\r', ' ').trim()
            return if (flat.length <= 180) flat else flat.substring(0, 180) + "…"
        }

        private fun accessible(method: Method?): Method? {
            if (method == null) return null
            try {
                method.isAccessible = true
            } catch (_: Throwable) {
                // 宿主方法可能被模块化限制，保持原样即可。
            }
            return method
        }

        private fun readSourceType(info: Any?): Long =
                SnsSupport.readLong(info, "field_sourceType")
                        ?: SnsSupport.sourceType(info).toLong()

        private fun setTimelineBit(info: Any?, current: Long) {
            if (info == null) return
            val next = current or SnsSupport.SOURCE_TYPE_VISIBLE.toLong()
            val field = Reflect.field(info.javaClass, "field_sourceType") ?: return
            try {
                if (field.type == java.lang.Long.TYPE) field.setLong(info, next)
                else field.setInt(info, next.toInt())
            } catch (t: Throwable) {
                XLog.w(TAG, "补时间线可见位失败：" + XLog.errorType(t))
            }
        }

        /** 兼容 `field_snsId` 为字符串的版本：读不到数字就走 `getSnsId()`。 */
        private fun readSnsId(info: Any?): Long {
            val direct = Reflect.longOf(
                    Reflect.read(info, Reflect.field(info?.javaClass, "field_snsId"))
            )
            if (direct != null && direct != 0L) return direct
            val type = info?.javaClass ?: return 0L
            val text = Reflect.invoke(
                    info,
                    SNS_ID_METHODS.getOrPut(type) { Reflect.methodByCount(type, "getSnsId", 0) ?: return 0L }
            ) as? String
            if (text.isNullOrEmpty()) return 0L
            return try {
                java.lang.Long.parseUnsignedLong(text)
            } catch (_: Throwable) {
                text.toLongOrNull() ?: 0L
            }
        }
    }
}
