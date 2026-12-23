package com.x.feature.wechat

import android.content.ClipData
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import com.x.compat.SnsCommentAccess
import com.x.config.XConfig
import com.x.config.XSettings
import com.x.core.Reflect
import com.x.core.XLog
import com.x.data.XDataStore
import com.x.feature.FeatureContext
import com.x.feature.wechat.SnsCommentDiagnostics.Event
import com.x.host.SelfAccount
import com.x.host.XActivity
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.LinkedList
import java.util.WeakHashMap

/** 真实朋友圈评论防删除：独立账本与临时显示副本。 */
object SnsCommentAntiRecallFeature {
    private const val TAG = "X/SnsCommentAntiRecall"
    private const val DIAGNOSTIC_TAG = "X/SnsCommentDiag"

    @Volatile private var context: FeatureContext? = null
    @Volatile private var store: SnsCommentStore? = null
    @Volatile private var diagnostics: SnsCommentDiagnostics? = null
    @Volatile private var commentClass: Class<*>? = null
    @Volatile private var archiveGeneration = 0L
    @Volatile private var clearingArchive = false
    private val projections = Collections.synchronizedMap(WeakHashMap<Any, Projection>())
    private val restored = Collections.synchronizedMap(WeakHashMap<Any, Restored>())
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val refreshTask = Runnable {
        val activity = XActivity.current()
        if (activity != null) activity.window?.decorView?.let(::refreshVisibleLists)
    }
    private data class Projection(val owner: String, val display: SnsCommentDisplayProjection<Any>)
    internal data class Restored(val owner: String, val snsId: String, val comment: SnsCommentOriginal,
                                 val generation: Long)
    private class DeletedSuffixSpan : ForegroundColorSpan(0xFF888888.toInt())

    /** 由朋友圈防删除功能安装，回调内实时读取独立评论开关。 */
    fun install(context: FeatureContext) {
        context.hooks.shared("wechat.sns_comment_anti_recall") { manager ->
            installShared(context.withHooks(manager))
        }
    }

    private fun installShared(current: FeatureContext) {
        val targets = SnsCommentAccess.of(current)
        val evidence = SnsCommentDiagnostics(SystemClock::uptimeMillis,
                post = { action, delay ->
                    main.postDelayed(action, delay)
                },
                cancel = { main.removeCallbacks(it) }, emit = { XLog.trace(DIAGNOSTIC_TAG, it) })
        context = current
        diagnostics = evidence
        store = SnsCommentStore(current::dataPreferences,
                onLoaded = { if (context === current && enabled()) requestRefresh() },
                diagnostics = evidence)
        commentClass = targets.nodeType
        current.hooks.onRollback {
            evidence.close()
            revokeProjections()
            projections.clear()
            restored.clear()
            if (context === current) {
                context = null; store = null; commentClass = null; diagnostics = null
                main.removeCallbacksAndMessages(null)
            }
        }
        val serialize = targets.objectType.getMethod("toByteArray")
        check(current.hooks.hook(serialize, XposedInterface.Hooker { chain ->
            serializeOriginal(chain.thisObject) { chain.proceed() }
        }, "x.sns_comment.original_serialization") != null)
        val operation = targets.objectType.getMethod("op", Int::class.javaPrimitiveType, Array<Any>::class.java)
        check(current.hooks.hook(operation, XposedInterface.Hooker { chain ->
            if (chain.args.firstOrNull() == 0 || chain.args.firstOrNull() == 1)
                serializeOriginal(chain.thisObject) { chain.proceed() }
            else chain.proceed()
        }, "x.sns_comment.original_protocol_write") != null)
        val formatter = targets.formatter
        val canDisplay = formatter != null && current.hooks.optionalHook(formatter, XposedInterface.Hooker { chain ->
            val generation = archiveGeneration
            val account = owner()
            revokeInactiveProjections(account, enabled())
            val node = chain.args.getOrNull(1)
            val archived = node?.let(::restoredComment)
            evidence.formatterEntered(archived != null)
            if (archived != null && (!enabled() || account != archived.owner ||
                            archived.generation != archiveGeneration)) {
                evidence.record(if (!enabled()) Event.FORMATTER_SKIP_ENABLED else Event.FORMATTER_SKIP_ACCOUNT)
                return@Hooker ""
            }
            val result = chain.proceed()
            val nonempty = result is CharSequence && result.isNotEmpty()
            evidence.formatterReturned(archived != null, nonempty)
            if (archived == null) {
                val id = snsIdOf(chain.args.getOrNull(8))
                when {
                    !enabled() -> evidence.record(Event.FORMATTER_SKIP_ENABLED)
                    account.isBlank() || account != owner() -> evidence.record(Event.FORMATTER_SKIP_ACCOUNT)
                    !nonempty -> Unit
                    id == 0L -> evidence.record(Event.FORMATTER_SKIP_SNSID)
                    else -> {
                        val original = node?.let(SnsFakeCodec::toBytes)?.let(SnsCommentAntiRecallCore::decode)
                        if (original == null) evidence.record(Event.FORMATTER_SKIP_DECODE)
                        else {
                            when (SnsCommentAntiRecallCore.exclusion(account, original)) {
                                SnsCommentAntiRecallCore.Exclusion.IDENTITY -> evidence.record(Event.FORMATTER_SKIP_IDENTITY)
                                SnsCommentAntiRecallCore.Exclusion.FAKE -> evidence.record(Event.FORMATTER_SKIP_FAKE)
                                null -> Unit
                            }
                            synchronized(this) {
                                if (!clearingArchive && generation == archiveGeneration)
                                    store?.record(account, java.lang.Long.toUnsignedString(id), listOf(original))
                            }
                        }
                    }
                }
                result
            } else if (result !is CharSequence) result
            else SpannableStringBuilder(result).apply {
                val start = length
                append(deletedSuffix())
                setSpan(DeletedSuffixSpan(), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }, "x.sns_comment.history_suffix") != null
        var readers = 0
        for (method in targets.readers) {
            if (current.hooks.optionalHook(method, XposedInterface.Hooker { chain ->
                evidence.record(Event.READER)
                val original = chain.proceed()
                showSafely(chain.args.firstOrNull(), original, targets.objectType, canDisplay, evidence)
            }, "x.sns_comment.read.${method.name}") != null) readers++
        }
        val improve = targets.improveReader?.let { method ->
            val infoGetter = targets.improveInfo ?: return@let null
            current.hooks.optionalHook(method, XposedInterface.Hooker { chain ->
                evidence.record(Event.READER)
                val original = chain.proceed()
                val info = runCatching { infoGetter.invoke(chain.thisObject) }.getOrNull()
                showSafely(info, original, targets.objectType, canDisplay, evidence)
            }, "x.sns_comment.improve_read")
        } ?: false
        val binding = targets.binding?.let { method ->
            current.hooks.optionalHook(method, XposedInterface.Hooker { chain ->
                evidence.record(Event.BIND)
                val args = chain.args.toTypedArray()
                val original = args.getOrNull(1)
                val display = showSafely(args.firstOrNull(), original, targets.objectType, canDisplay, evidence)
                if (display === original) chain.proceed()
                else {
                    args[1] = display
                    chain.proceed(args)
                }
            }, "x.sns_comment.bind") != null
        } ?: false
        targets.deletion?.let { method ->
            current.hooks.optionalHook(method, XposedInterface.Hooker { chain ->
                val generation = archiveGeneration
                val active = enabled()
                val account = if (active) owner() else ""
                val result = chain.proceed()
                if (active && result == true && account.isNotBlank() && account == owner()) {
                    val id = (chain.args.getOrNull(0) as? Number)?.toLong() ?: 0L
                    val commentId = (chain.args.getOrNull(1) as? Number)?.toLong() ?: 0L
                    if (id != 0L && commentId != 0L) {
                        synchronized(this) {
                            if (!clearingArchive && generation == archiveGeneration)
                                store?.markDeleted(account, java.lang.Long.toUnsignedString(id),
                                        java.lang.Long.toUnsignedString(commentId))
                        }
                        requestRefresh()
                    }
                }
                result
            }, "x.sns_comment.deleted")
        }
        hookCopy(current)
        if (!canDisplay) XLog.w(TAG, "评论 formatter 不可用：无法确认已读评论，归档与补显均不可用")
        XLog.i(TAG, "评论防删除已安装：读取=$readers，信息流读取=$improve，列表绑定=$binding，补显=$canDisplay；宿主数据库不写入")
    }

    private fun enabled(): Boolean = !clearingArchive && (context?.let {
        FeatureSwitch.on(it.config, XConfig.KEY_SNS_ANTI_RECALL, XConfig.DEFAULT_SNS_ANTI_RECALL) &&
                FeatureSwitch.on(it.config, XSettings.KEY_SNS_COMMENT_ANTI_RECALL,
                        XSettings.DEFAULT_SNS_COMMENT_ANTI_RECALL)
    } ?: false)

    private fun deletedSuffix(): String = SnsCommentAntiRecallCore.deletedSuffix(
            context?.config?.getString(XSettings.KEY_SNS_COMMENT_DELETED_MARK,
                    XSettings.DEFAULT_SNS_COMMENT_DELETED_MARK))

    private fun owner(): String = SelfAccount.wxid(context?.appContext)

    private fun snsIdOf(info: Any?): Long = when (val value = SnsSupport.field(info, "field_snsId")) {
        is Number -> value.toLong()
        is String -> runCatching { java.lang.Long.parseUnsignedLong(value) }.getOrDefault(0L)
        else -> 0L
    }

    private fun showSafely(info: Any?, original: Any?, objectType: Class<*>, canDisplay: Boolean,
                           evidence: SnsCommentDiagnostics): Any? =
            runCatching {
                val generation = archiveGeneration
                val account = owner()
                val active = enabled()
                revokeInactiveProjections(account, active)
                if (!active) {
                    if (original != null && objectType.isInstance(original))
                        projection(original, historyNodes(original)).revoke()
                    return@runCatching original
                }
                val id = snsIdOf(info)
                if (account.isBlank() || id == 0L) return@runCatching original
                if (original != null && !objectType.isInstance(original)) return@runCatching original
                val snsId = java.lang.Long.toUnsignedString(id)
                val before = original?.let(::snapshot) ?: SnsCommentAntiRecallCore.Snapshot(emptyList(), 0, 0)
                val nodeType = commentClass
                if (!canDisplay || account != owner() || nodeType == null) original
                else {
                    val archive = store?.archive(account, snsId) ?: return@runCatching original
                    if (archive.state == SnsCommentStore.LoadState.LOADING && archive.comments.isEmpty()) {
                        if (original != null) projection(original, historyNodes(original)).revoke()
                        original
                    } else display(account, snsId, original, before, objectType, nodeType,
                            archive.comments, enabled(), evidence, generation)
                }
            }.getOrElse {
                evidence.record(Event.PROJECTION_FAILED)
                original
            }

    internal fun snapshot(value: Any): SnsCommentAntiRecallCore.Snapshot {
        val nodes = SnsSupport.field(value, "CommentUserList") as? List<*> ?: emptyList<Any>()
        val historyCount = nodes.count { it != null && restored.containsKey(it) }
        val comments = nodes.mapNotNull { node ->
            if (node == null || restored.containsKey(node)) return@mapNotNull null
            SnsFakeCodec.toBytes(node)?.let(SnsCommentAntiRecallCore::decode)
        }
        val count = (SnsSupport.field(value, "CommentCount") as? Number)?.toInt() ?: nodes.size
        val listCount = (SnsSupport.field(value, "CommentUserListCount") as? Number)?.toInt() ?: nodes.size
        return SnsCommentAntiRecallCore.Snapshot(comments, maxOf(0, count - historyCount),
                maxOf(0, listCount - historyCount))
    }

    internal fun restoredComment(node: Any): Restored? = restored[node]

    internal fun <T> serializeOriginal(value: Any?, action: () -> T): T {
        if (value == null) return action()
        val projected = projections[value]?.display ?: projection(value, historyNodes(value))
        return projected.serialize(action)
    }

    private fun historyNodes(value: Any): List<Any> =
            (SnsSupport.field(value, "CommentUserList") as? List<*>)
                    .orEmpty().filterNotNull().filter { restored.containsKey(it) }

    internal fun display(account: String, snsId: String, original: Any?,
                         before: SnsCommentAntiRecallCore.Snapshot, objectType: Class<*>,
                         nodeType: Class<*>, archived: List<SnsCommentOriginal>, active: Boolean,
                         evidence: SnsCommentDiagnostics? = diagnostics,
                         generation: Long = archiveGeneration): Any? {
        if (clearingArchive || generation != archiveGeneration) return original
        revokeInactiveProjections(account, active)
        val additions = SnsCommentAntiRecallCore.visible(account, active, before.comments, archived)
        if (additions.isEmpty()) {
            evidence?.record(Event.PROJECTION_NO_MISSING)
            if (original != null) projection(original, historyNodes(original)).revoke()
            return original
        }
        val copy = objectType.getDeclaredConstructor().newInstance()
        if (original != null) {
            val bytes = serializeOriginal(original) { SnsFakeCodec.toBytes(original) } ?: run {
                evidence?.record(Event.PROJECTION_FAILED)
                return original
            }
            objectType.getMethod("parseFrom", ByteArray::class.java).invoke(copy, bytes)
        }
        @Suppress("UNCHECKED_CAST")
        val nodes = SnsSupport.field(copy, "CommentUserList") as? MutableList<Any>
                ?: LinkedList<Any>().also { Reflect.field(copy.javaClass, "CommentUserList")?.set(copy, it) }
        val added = additions.map { comment ->
            nodeType.getDeclaredConstructor().newInstance().also { node ->
                nodeType.getMethod("parseFrom", ByteArray::class.java).invoke(node, comment.bytes)
            }
        }
        val ordered = nodes.map { node ->
            node to (SnsFakeCodec.toBytes(node)?.let(SnsCommentAntiRecallCore::decode)?.createTime ?: 0L)
        }.toMutableList()
        for ((index, node) in added.withIndex()) {
            val time = additions[index].createTime
            val position = ordered.indexOfFirst { it.second > time }.let { if (it < 0) ordered.size else it }
            ordered.add(position, node to time)
            nodes.add(position, node)
            restored[node] = Restored(account, snsId, additions[index], generation)
        }
        set(copy, "CommentCount", before.count + added.size)
        set(copy, "CommentUserListCount", before.listCount + added.size)
        val projected = Projection(account, projection(copy, added))
        val accepted = synchronized(this) {
            if (clearingArchive || generation != archiveGeneration) false
            else {
                projections[copy] = projected
                true
            }
        }
        if (!accepted) {
            projected.display.revoke()
            return original
        }
        evidence?.record(Event.PROJECTION_CREATED)
        evidence?.record(Event.RESTORED_NODES, added.size)
        return copy
    }

    private fun projection(value: Any, added: List<Any>): SnsCommentDisplayProjection<Any> {
        val reference = WeakReference(value)
        return SnsCommentDisplayProjection(
                nodes = {
                    @Suppress("UNCHECKED_CAST")
                    (SnsSupport.field(reference.get(), "CommentUserList") as? MutableList<Any>)
                },
                added = added,
                counts = {
                    ((SnsSupport.field(reference.get(), "CommentCount") as? Number)?.toInt() ?: 0) to
                            ((SnsSupport.field(reference.get(), "CommentUserListCount") as? Number)?.toInt() ?: 0)
                },
                writeCounts = { count, listCount -> reference.get()?.let {
                    set(it, "CommentCount", count)
                    set(it, "CommentUserListCount", listCount)
                } }
        )
    }

    /** 数据页清空归档并撤销临时补显，再恢复正常归档与列表绑定。 */
    internal fun clearArchive(
            clearStorage: () -> Int = XDataStore::clearSnsCommentArchive,
            dispatch: (() -> Unit) -> Unit = { action -> main.post(action); Unit }
    ): Int {
        synchronized(this) {
            check(!clearingArchive) { "评论历史归档正在清理，请稍后重试" }
            clearingArchive = true
        }
        val removed = try {
            store?.clear(clearStorage) ?: clearStorage()
        } catch (error: Throwable) {
            clearingArchive = false
            throw error
        }
        synchronized(this) { archiveGeneration++ }
        dispatch {
            try {
                revokeProjections()
            } finally {
                clearingArchive = false
                requestRefresh()
            }
        }
        return removed
    }

    /** 评论开关或删除标记改变时撤销旧副本并合并刷新可见列表。 */
    fun onAppearanceChanged() {
        main.post {
            revokeProjections()
            scheduleRefresh(120L)
        }
    }

    private fun requestRefresh() = scheduleRefresh(0L)

    private fun scheduleRefresh(delayMillis: Long) {
        main.removeCallbacks(refreshTask)
        main.postDelayed(refreshTask, delayMillis)
    }

    private fun refreshVisibleLists(view: View) {
        if (!view.isShown) return
        if (view is AbsListView) {
            view.invalidateViews()
            return
        }
        if (view.javaClass.name.contains("RecyclerView")) {
            try {
                val adapter = view.javaClass.getMethod("getAdapter").invoke(view) ?: return
                adapter.javaClass.getMethod("notifyDataSetChanged").invoke(adapter)
            } catch (_: Throwable) {
            }
            return
        }
        if (view is ViewGroup) for (index in 0 until view.childCount) {
            refreshVisibleLists(view.getChildAt(index))
        }
    }

    internal fun revokeInactiveProjections(account: String, active: Boolean) {
        val stale = synchronized(projections) {
            projections.entries.filter { !active || it.value.owner != account }
                    .map { it.key to it.value }
        }
        for ((value, projected) in stale) {
            projected.display.revoke()
            projections.remove(value)
        }
    }

    internal fun revokeProjections() {
        val snapshot = synchronized(projections) { projections.values.toList() }
        snapshot.forEach { it.display.revoke() }
        projections.clear()
    }

    private fun set(target: Any, name: String, value: Int) {
        Reflect.field(target.javaClass, name)?.set(target, value)
    }

    private fun hookCopy(current: FeatureContext) {
        val method = ClipData::class.java.getMethod("newPlainText", CharSequence::class.java, CharSequence::class.java)
        current.hooks.optionalHook(method, XposedInterface.Hooker { chain ->
            val text = chain.args.getOrNull(1) as? Spanned ?: return@Hooker chain.proceed()
            val spans = text.getSpans(0, text.length, DeletedSuffixSpan::class.java)
            if (spans.isEmpty()) return@Hooker chain.proceed()
            val clean = SpannableStringBuilder(text)
            for (span in spans.sortedByDescending { text.getSpanStart(it) }) {
                clean.delete(text.getSpanStart(span), text.getSpanEnd(span))
            }
            val args = chain.args.toTypedArray()
            args[1] = clean
            chain.proceed(args)
        }, "x.sns_comment.copy_original")
    }
}
