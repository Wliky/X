package com.x.feature.wechat

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import com.x.config.XConfig
import com.x.core.XLog
import com.x.data.EditBackup
import com.x.data.EditMessageIdentity
import com.x.data.QuotedEditBackup
import com.x.data.XDataStore
import com.x.diagnostics.FeatureCapability
import com.x.feature.Feature
import com.x.feature.FeatureContext
import com.x.feature.FeatureRegistry
import com.x.feature.FeatureSpec
import com.x.ui.MessageEditOverlay
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.util.concurrent.ConcurrentHashMap

/** 长按消息菜单「修改」：改掉本地消息内容并写回微信数据库。 */
class EditMessageFeature : Feature {

    /** 功能元数据。 */
    override val spec: FeatureSpec = FeatureRegistry.find(FEATURE_ID)!!

    private val binding = ChatMenuHost.binding
    private val lastTarget = MenuSnapshot<Target>()
    private val recovery = EditMessageRecovery(XDataStore.editBackups)
    private val timeSurface = MessageTimeSurface(binding)

    /** 主线程 handler：刷新与补通知复用同一个，不重复 new。 */
    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }

    /** 安装时留住宿主访问入口，供设置页批量恢复原文时借用。 */
    @Volatile
    private var hostApi: HostWriteApi? = null

    override fun install(context: FeatureContext) {
        val api = HostWriteApi(context)
        if (!api.available()) {
            XLog.w(TAG, "目标集未解析，跳过修改聊天记录")
            FeatureCapability.runtimeFailure(spec.id, "消息读写接口不可用", required = true)
            return
        }
        if (!api.supportsEditMessage()) {
            XLog.w(TAG, "消息存储更新入口未命中，跳过修改聊天记录")
            FeatureCapability.runtimeFailure(spec.id, "消息存储更新入口未命中", required = true)
            return
        }
        val menuCreates = context.targetList("message_menu_create")
        val menuClicks = context.targetList("message_menu_click")
        val chatBind = context.target("chat_bind")
        if (menuCreates.isEmpty() || menuClicks.isEmpty() || chatBind == null) {
            XLog.w(TAG, "长按菜单锚点未命中，修改聊天记录不可用")
            FeatureCapability.runtimeFailure(spec.id, "长按菜单锚点未命中", required = true)
            return
        }

        ChatMenuHost.install(context)
        ChatMenuHost.register(context, ChatMenuAction(
                id = MENU_ITEM_ID, title = MENU_TITLE, key = XConfig.KEY_EDIT_MESSAGE,
                diagId = FEATURE_ID, iconNames = MenuIcons.names(MenuIcons.ICON_EDIT),
                iconKind = MenuIconKind.EDIT, moveAfter = "复读", fallbackToFront = true,
                 prepare = { view, message, info ->
                    val identity = if (message != null && kindOf(info) != 0) api.editIdentity(message) { id, cached, stored ->
                        val backup = runCatching { recovery.read(id.key) }.getOrNull()
                        EditMessageRecovery.canRefresh(backup, id, cached, stored)
                    } else null
                    val fresh = if (identity != null) binding.read(message) else null
                    val msgId = api.localMessageId(message)
                    val target = if (fresh != null && kindOf(fresh) != 0 && message != null && identity != null && msgId > 0L) {
                        Target(fresh, msgId, message, UiSupport.activityOf(view), identity)
                    } else null
                    if (target == null) {
                        XLog.i(TAG, "修改菜单未准备：消息存在=${message != null} 类型=${kindOf(info)} " +
                                "身份有效=${identity != null} 绑定读取成功=${fresh != null} 消息编号有效=${msgId > 0L}")
                    }
                    lastTarget.capture(target)
                    target != null
                },
                proceedBeforeRun = true,
                run = { view, _, _ ->
                    val target = lastTarget.current()
                    if (target == null) toast(UiSupport.activityOf(view), "该消息暂不支持修改")
                    else showEditor(api, target)
                    target != null
                }
        ))
        timeSurface.install(context, XConfig.KEY_EDIT_MESSAGE, spec.defaultEnabled)
        hostApi = api
        FeatureCapability.clearRuntime(spec.id, "消息")
        FeatureCapability.clearRuntime(spec.id, "长按菜单锚点")
        installed = this
        context.hooks.onRollback {
            lastTarget.capture(null)
            timeSurface.dispose()
            hostApi = null
            if (installed === this) installed = null
        }
        XLog.i(TAG, "修改聊天记录已接入共享菜单")
    }

    override fun onConfigChanged(featureId: String, enabled: Boolean) {
        if (featureId == spec.id) timeSurface.refresh()
    }

    override fun onAppearanceChanged(featureId: String) {
        if (featureId == spec.id) timeSurface.refresh()
    }

    /** 设置页恢复全部消息时间显示。 */
    fun restoreTimeOverrides(): Int = timeSurface.restoreAll()

    /** 设置页按完整备份身份恢复原文。 */
    internal fun restoreContent(key: String): EditRestoreResult {
        val api = hostApi ?: return EditRestoreResult.MAIN_FAILED
        return recovery.restore(key,
                main = { api.writeBackedContent(it.identity,
                        listOf(it.content, it.expectedContent, it.previousContent), it.content) },
                quote = { _, quoted -> api.writeBackedContent(quoted.identity,
                        listOf(quoted.content, quoted.expectedContent, quoted.previousContent), quoted.content) })
    }

    /** 批量恢复前的可用性检查。 */
    fun ready(): Boolean = hostApi != null

    internal fun backupAccount(): String = hostApi?.editAccount().orEmpty()

    private fun showEditor(api: HostWriteApi, target: Target) {
        val activity = target.activity
        if (activity == null || activity.isFinishing || activity.isDestroyed) {
            return
        }
        val kind = kindOf(target.info)
        val body = MessageXml.bodyOf(target.info.content, target.info.isSend)
        val text: String
        var quoted = ""
        val title: String
        val summary: String
        var amountMode = false
        if (kind == TRANSFER) {
            text = MessageXml.transferAmountYuan(body)
            if (text.isEmpty()) {
                toast(activity, "没有读到转账金额")
                return
            }
            amountMode = true
            title = "修改转账金额"
            summary = MessageXml.transferDisplayText(body)
        } else if (kind == QUOTE) {
            text = MessageXml.xmlTag(body, "title")
            quoted = MessageXml.quoteReferText(body)
            title = "修改引用消息"
            summary = MessageXml.quoteDisplayText(body)
        } else {
            text = body
            title = "修改聊天记录"
            // 普通文本的摘要就是当前消息正文。
            summary = body
        }
        val hasBackup = readBackup(target) != null
        MessageEditOverlay.show(activity, title, summary, text, quoted, amountMode,
                kind == QUOTE, hasBackup, object : MessageEditOverlay.Callbacks {
            private var error = ""

            override fun onSave(text: String, quoted: String): Boolean =
                    apply(api, target, text, quoted) { error = it }

            override fun onRestore(): Boolean = restore(api, target) { error = it }
            override fun errorMessage(): String = error
        })
    }

    private fun apply(api: HostWriteApi, target: Target, text: String, quoted: String,
                      onError: (String) -> Unit): Boolean {
        val kind = kindOf(target.info)
        val body = MessageXml.bodyOf(target.info.content, target.info.isSend)
        val editedBody: String
        if (kind == TRANSFER) {
            editedBody = MessageXml.updateTransferBody(body, text) ?: run {
                onError("金额格式不正确，最多两位小数")
                return false
            }
        } else if (kind == QUOTE) {
            editedBody = MessageXml.updateQuoteBody(body, text, quoted)
        } else {
            if (text.trim().isEmpty()) {
                // 正文清空后这条消息在聊天列表里就没有可长按的内容了，等于被功能自己废掉。
                // 真要删消息请走微信自带的删除。
                onError("内容不能为空，删除消息请用微信自带的删除")
                return false
            }
            editedBody = text
        }
        val edited = MessageXml.withGroupPrefix(target.info.content,
                target.info.isSend, editedBody)
        if (edited == target.info.content) {
            // 转账这类消息如果 XML 里没有可写的金额字段，改完会跟原文一模一样，
            // 直接说成功会让用户以为已经生效。
            onError("没有可修改的内容")
            return false
        }
        val quotedChange = if (kind == QUOTE && quoted.trim().isNotEmpty() &&
                quoted != MessageXml.quoteReferText(body)) prepareQuotedMessage(api, target, body, quoted)
            else null
        if (api.editIdentity(target.message) != target.identity) {
            XLog.i(TAG, "编辑执行拒绝：原因=菜单消息身份快照不一致")
            onError("账号或消息身份已变化，内容未修改，请重新打开菜单")
            return false
        }
        val original = recovery.backup(EditBackup(target.msgId.toString(), target.info.content.orEmpty(),
                quotedChange?.backup, target.identity, edited, target.info.content.orEmpty())) ?: run {
            onError("备份未保存，内容未修改，请检查存储或备份数量后重试")
            return false
        }
        if (kind == QUOTE) {
            // refermsg 前后的长度能区分两种失败：没找到引用节点（长度 0），
            // 或者是 XML 写进去了、但宿主仍按旧对象渲染。
            XLog.i(TAG, "引用改写：原长度=" + target.info.content.orEmpty().length +
                    "，新长度=" + edited.length +
                    "，refermsg " + MessageXml.referLength(body) +
                    " → " + MessageXml.referLength(editedBody) +
                    "，引用内容长度 " + quoted.length)
        }
        if (!api.writeBackedContent(target.identity, listOf(target.info.content.orEmpty()),
                        edited, target.message)) {
            onError("修改失败，备份已保留，请重试")
            return false
        }
        val synced = quotedChange != null && api.writeBackedContent(quotedChange.backup.identity,
                listOf(quotedChange.backup.previousContent), quotedChange.content, quotedChange.message)
        if (edited == original.content && original.quoted == null) {
            XDataStore.editBackups.delete(target.identity.key, original)
        }
        target.info = ChatBinding.MessageInfo(
                createTimeSeconds = target.info.createTimeSeconds,
                type = target.info.type,
                isSend = target.info.isSend,
                talker = target.info.talker,
                content = edited,
                imgPath = target.info.imgPath,
                msgId = target.info.msgId,
                raw = target.message,
                msgSvrId = target.info.msgSvrId
        )
        notifyAdapter(target.msgId)
        toast(target.activity, when {
            synced -> "已修改，被引用的消息已同步更新"
            quotedChange != null -> "主消息已修改，引用原消息修改失败，备份已保留"
            else -> "已修改"
        })
        return true
    }

    /** 被引用原消息的修改快照。 */
    private data class QuotedChange(val message: Any, val backup: QuotedEditBackup, val content: String)

    /** 按 refermsg 的 svrid 准备被引用原消息的修改。 */
    private fun prepareQuotedMessage(
            api: HostWriteApi,
            target: Target,
            body: String,
            text: String
    ): QuotedChange? {
        val svrIdText = MessageXml.referSvrId(body)
        if (svrIdText.isEmpty()) {
            XLog.w(TAG, "引用改写：refermsg 里没有 svrid，无法定位原消息")
            return null
        }
        val svrId = try {
            svrIdText.trim().toLong()
        } catch (_: NumberFormatException) {
            XLog.w(TAG, "引用改写：svrid 不是数字，长度=" + svrIdText.length)
            return null
        }
        // 用当前会话查，不用 refermsg 里的 chatusr：群聊消息的 talker 是群 id。
        val original = api.byIdentity(target.info.talker, svrId)
        if (original == null) {
            XLog.w(TAG, "引用改写：会话 " + target.info.talker + " 里找不到 服务端号 " + svrId)
            return null
        }
        val info = binding.read(original) ?: return null
        val msgId = api.localMessageId(original).takeIf { it > 0L } ?: return null
        val content = info.content ?: return null
        val updated: String
        if ((info.type and 0xFFFF) == 1) {
            updated = MessageXml.withGroupPrefix(info.content, info.isSend, text)
        } else {
            // 图文、链接类引用，被引用的正文在外层 appmsg 的 title 里。
            updated = MessageXml.replaceFirstTag(info.content.orEmpty(), "title", text)
        }
        if (updated == info.content) {
            XLog.w(TAG, "引用改写：原消息没有可写的位置 服务端号 " + svrId)
            return null
        }
        val identity = api.editIdentity(original) ?: return null
        if (identity.account != target.identity.account || identity.databasePath != target.identity.databasePath ||
                identity.talker != target.identity.talker) return null
        return QuotedChange(original, QuotedEditBackup(msgId, content, identity, updated, content), updated)
    }

    private fun restore(api: HostWriteApi, target: Target, onError: (String) -> Unit): Boolean {
        val result = recovery.restore(target.identity.key, main = main@{ backup ->
            val original = backup.content
            if (!api.writeBackedContent(backup.identity,
                            listOf(backup.content, backup.expectedContent, backup.previousContent),
                            original, target.message)) return@main false
            target.info = ChatBinding.MessageInfo(
                createTimeSeconds = target.info.createTimeSeconds,
                type = target.info.type,
                isSend = target.info.isSend,
                talker = target.info.talker,
                content = original,
                imgPath = target.info.imgPath,
                msgId = target.info.msgId,
                raw = target.message,
                msgSvrId = target.info.msgSvrId
            )
            true
        }, quote = { _, quoted ->
            val identity = quoted.identity
            val message = identity?.let { api.byIdentity(it.talker, it.msgSvrId) }
            api.writeBackedContent(identity,
                    listOf(quoted.content, quoted.expectedContent, quoted.previousContent), quoted.content, message)
        })
        notifyAdapter(target.msgId)
        if (result != EditRestoreResult.COMPLETE) {
            onError(when (result) {
                EditRestoreResult.MISSING -> "没有可恢复的原内容"
                EditRestoreResult.QUOTE_FAILED -> "主消息已恢复，引用原消息恢复失败，备份已保留，可重试"
                EditRestoreResult.CLEANUP_FAILED -> "原文已恢复，备份清理失败，可重试"
                else -> "恢复失败，备份已保留，请重试"
            })
            return false
        }
        toast(target.activity, "已恢复")
        return true
    }

    private fun readBackup(target: Target): EditBackup? =
            runCatching { recovery.read(target.identity.key) }.getOrNull()

    private fun notifyAdapter(msgId: Long) {
        val current = ChatMenuHost.adapter()
        if (current == null) {
            XLog.w(TAG, "刷新聊天列表：适配器引用已失效")
            return
        }
        val label = current.javaClass.name + "@" + Integer.toHexString(System.identityHashCode(current))
        val refresh = Runnable {
            try {
                // 引用气泡的引用区是适配器 item 里缓存的引用模型，notify 只会重画，
                // 不会重新解析正文；先把这个缓存置空，下一次绑定才会按新正文重建。
                clearQuoteCache(current)
                if (callAdapter(current, "d1")) {
                    // d1 只重建 item 模型，已绑定的视图要按位置再通知一次才会重绘。
                    // 外部改库宿主不知情，不会走它的 update 刷新，只能靠这里补。
                    val position = positionOf(current, msgId)
                    if (position >= 0 && callAdapter(current, "notifyItemChanged", position)) {
                        XLog.i(TAG, "刷新聊天列表：d1 + 位置 $position $label")
                        rebindLater(current, msgId, position, label)
                    } else if (callAdapter(current, "notifyDataSetChanged")) {
                        XLog.i(TAG, "刷新聊天列表：d1 + 全量 $label")
                    } else {
                        XLog.w(TAG, "刷新聊天列表：d1 后重绑失败，消息 $msgId $label")
                    }
                } else if (callAdapter(current, "notifyDataSetChanged")) {
                    XLog.i(TAG, "刷新聊天列表：无 d1，全量 $label")
                } else {
                    XLog.w(TAG, "刷新聊天列表：适配器没有刷新入口 $label")
                }
            } catch (t: Throwable) {
                XLog.w(TAG, "刷新聊天列表失败：" + t)
            }
        }
        // 适配器在非主线程被通知会抛 "Cannot call this method while RecyclerView is computing a layout"。
        if (Looper.myLooper() == Looper.getMainLooper()) {
            refresh.run()
        } else {
            mainHandler.post(refresh)
        }
    }

    /**
     * 首帧通知常被宿主的布局并掉，表现为「第一次编辑没变化、再改一次才对」。
     * 隔一帧再通知一次：滚动不改位置，只有插入删除才会挪，先按原位置核对一次再决定要不要全表扫。
     */
    private fun rebindLater(adapter: Any, msgId: Long, position: Int, label: String) {
        mainHandler.postDelayed({
            val at = if (msgIdAt(adapter, position) == msgId) position else positionOf(adapter, msgId)
            if (at < 0) {
                XLog.w(TAG, "刷新聊天列表：补通知时已找不到消息 $msgId $label")
                return@postDelayed
            }
            val done = callAdapter(adapter, "notifyItemChanged", at)
            XLog.i(TAG, "刷新聊天列表：补通知${if (done) "成功" else "失败"} 位置 $at $label")
        }, REBIND_DELAY_MS)
    }

    /** 读某个位置的消息 id，越界或读不到返回 0。 */
    private fun msgIdAt(adapter: Any, position: Int): Long =
            if (position < 0) 0L else binding.msgIdOf(binding.messageAt(adapter, position))

    /** 调适配器的无参入口；方法缺失或抛错都算失败。 */
    private fun callAdapter(adapter: Any, name: String): Boolean =
            runCatching {
                adapter.javaClass.getMethod(name).apply { isAccessible = true }.invoke(adapter)
            }.isSuccess

    /** 调适配器的单 int 入口；方法缺失或抛错都算失败。 */
    private fun callAdapter(adapter: Any, name: String, value: Int): Boolean =
            runCatching {
                adapter.javaClass.getMethod(name, Int::class.javaPrimitiveType).invoke(adapter, value)
            }.isSuccess

    /** 在适配器里找这条消息的位置，从新到旧扫一次，找不到返回 -1。 */
    private fun positionOf(adapter: Any, msgId: Long): Int {
        if (msgId <= 0L) return -1
        val count = runCatching {
            adapter.javaClass.getMethod("getItemCount").invoke(adapter) as? Int
        }.getOrNull() ?: return -1
        for (position in count - 1 downTo 0) {
            if (msgIdAt(adapter, position) == msgId) return position
        }
        return -1
    }

    private class Target(
            var info: ChatBinding.MessageInfo,
            val msgId: Long,
            val message: Any,
            activity: Activity?,
            val identity: EditMessageIdentity
    ) {
        private val owner = WeakReference(activity)
        val activity: Activity? get() = owner.get()
    }

    internal companion object {

        const val TAG = "X/EditMessage"
        const val FEATURE_ID = "edit_message"

        /** 首帧通知被布局并掉后的补通知延迟。 */
        private const val REBIND_DELAY_MS = 150L

        /** 已安装的实例，设置页批量恢复原文要用。 */
        @Volatile
        private var installed: EditMessageFeature? = null

        /** 取已安装实例；未安装时返回 null。 */
        fun shared(): EditMessageFeature? = installed

        const val TEXT = 1
        const val QUOTE = 2
        const val TRANSFER = 3

        const val MENU_ITEM_ID = 0x584D4D45
        const val MENU_TITLE = "修改"

        val INT: Class<*> = Int::class.javaPrimitiveType!!

        /**
         * 可编辑类型：纯文本、引用回复（appmsg 57）、转账（appmsg 2000/2011）。
         * 其余返回 0，不显示菜单。
         */
        fun kindOf(info: ChatBinding.MessageInfo?): Int {
            if (info == null) {
                return 0
            }
            // 微信会把 appmsg 的标记写到 type 高位：转账读出来是 0x19000031，
            // 低 16 位才是真实类型 49，按原值比较会把它当成未知消息。
            val type = info.type and 0xFFFF
            if (type == 1) {
                // 撤回后原消息仍是 type=1，正文被换成撤回提示，允许改写回正常文字。
                return TEXT
            }
            if (type != 49 || info.content.isNullOrEmpty()) {
                return 0
            }
            val body = MessageXml.bodyOf(info.content, info.isSend)
            if (MessageXml.isTransfer(body)) {
                return TRANSFER
            }
            if (MessageXml.isQuote(body)) {
                return QUOTE
            }
            return 0
        }

        fun toast(context: Context?, text: String) {
            if (context == null) {
                return
            }
            try {
                com.x.core.XToast.show(context, text)
            } catch (_: Throwable) {
                // 后台不可见时 Toast 会失败，忽略。
            }
        }

        /**
         * 把适配器 item 上缓存的引用模型清空，让下一次绑定按最新正文重新解析。
         *
         * 引用模型类在宿主里没有稳定名字，字段名也被混淆，只能按类型名末尾匹配；
         * 拿不到就什么都不做——刷新退化成普通 notify，正文仍然是新的。
         */
        fun clearQuoteCache(adapter: Any) {
            try {
                val count = adapterItemCount(adapter)
                for (index in 0 until count) {
                    clearItemQuoteCache(adapterItemAt(adapter, index))
                }
            } catch (_: Throwable) {
                // 没有 getItem 的适配器走下面的集合字段分支。
            }
            try {
                var type: Class<*>? = adapter.javaClass
                while (type != null && type != Any::class.java) {
                    for (field in type.declaredFields) {
                        if (!Collection::class.java.isAssignableFrom(field.type)) {
                            continue
                        }
                        field.isAccessible = true
                        val value = field.get(adapter)
                        if (value !is Collection<*>) {
                            continue
                        }
                        for (item in value) {
                            clearItemQuoteCache(item)
                        }
                    }
                    type = type.superclass
                }
            } catch (_: Throwable) {
                // 字段不可读就放弃，不影响消息已经改好的事实。
            }
        }

        fun adapterItemCount(adapter: Any): Int {
            for (name in arrayOf("getItemCount", "getCount")) {
                try {
                    return (adapter.javaClass.getMethod(name).invoke(adapter) as Number).toInt()
                } catch (_: Throwable) {
                    // 换下一个方法名。
                }
            }
            return 0
        }

        fun adapterItemAt(adapter: Any, index: Int): Any? {
            return try {
                adapter.javaClass.getMethod("getItem", INT).invoke(adapter, index)
            } catch (_: Throwable) {
                null
            }
        }

        /** 「类型名含 Quote 的字段」按类缓存：一次刷新要扫全表 item，不能每条都重扫字段。 */
        private val quoteFields = ConcurrentHashMap<Class<*>, Array<Field>>()

        private fun quoteFieldsOf(type: Class<*>): Array<Field> = quoteFields.getOrPut(type) {
            try {
                type.declaredFields.mapNotNull { field ->
                    if (!field.type.name.contains("Quote")) return@mapNotNull null
                    // 不可写的字段留在清单里只会每次抛错，构建时直接筛掉。
                    if (runCatching { field.isAccessible = true }.isFailure) return@mapNotNull null
                    field
                }.toTypedArray()
            } catch (_: Throwable) {
                emptyArray()
            }
        }

        fun clearItemQuoteCache(item: Any?) {
            var current = item
            if (current is WeakReference<*>) {
                current = current.get()
            }
            if (current == null) {
                return
            }
            try {
                var type: Class<*>? = current.javaClass
                while (type != null && type != Any::class.java) {
                    for (field in quoteFieldsOf(type)) {
                        field.set(current, null)
                    }
                    type = type.superclass
                }
            } catch (_: Throwable) {
                // 个别 item 结构不同，跳过继续。
            }
        }
    }
}
