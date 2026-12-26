package com.x.feature.wechat

import android.app.Activity
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.View
import com.x.ai.AiRuntime
import com.x.config.XSettings
import com.x.core.Reflect
import com.x.core.XLog
import com.x.diagnostics.FeatureCapability
import com.x.diagnostics.XDiagnostics
import com.x.feature.Feature
import com.x.feature.FeatureContext
import com.x.host.SelfAccount
import io.github.libxposed.api.XposedInterface
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionHandler
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

private const val MAX_ROOM_DATA = 1_048_576
private const val MAX_PENDING_TASKS = 32

/** 群成员资料快照与变化计算。 */
internal object GroupActivity {
    data class Change(val member: String, val before: String, val after: String?) {
        val event: GroupNotice get() = if (after == null) GroupNotice.LEAVE else GroupNotice.RENAME
    }

    /** 解析群房间资料里的成员群昵称。 */
    fun names(data: ByteArray): Map<String, String>? {
        if (data.isEmpty() || data.size > MAX_ROOM_DATA) return null
        return runCatching {
            val room = ProtoReader(data)
            val names = LinkedHashMap<String, String>()
            for (field in room.fields()) {
                if (field.number != 1 || field.wire != 2) continue
                val member = room.fields(field)
                fun text(tag: Int) = member.lastOrNull { it.number == tag && it.wire == 2 }?.let(room::string).orEmpty()
                val id = text(1)
                if (id.isEmpty() || names.containsKey(id) || names.size >= MAX_MEMBERS) return null
                names[id] = WeChatNames.clean(text(2)).takeUnless { it == id }.orEmpty()
            }
            names
        }.getOrNull()
    }

    fun snapshot(account: String, memberList: String, data: ByteArray): Map<String, String>? {
        if (memberList.length > 128_000) return null
        val ids = HashSet<String>()
        for (id in memberList.splitToSequence(';')) {
            if (id.isBlank()) continue
            if (!ids.add(id) || ids.size > MAX_MEMBERS) return null
        }
        if (account !in ids) return null
        val names = names(data) ?: return null
        return names.takeIf { it.keys == ids }
    }

    /** 群房间资料中昵称发生变化的成员。 */
    fun renameChanges(oldData: ByteArray, newData: ByteArray): List<Change> {
        if (oldData.contentEquals(newData)) return emptyList()
        val before = names(oldData) ?: return emptyList()
        val after = names(newData) ?: return emptyList()
        val changes = ArrayList<Change>()
        for ((member, oldName) in before) {
            val newName = after[member] ?: continue
            if (oldName != newName) changes.add(Change(member, oldName, newName))
        }
        return if (changes.isEmpty() || changes.size > 3) emptyList() else changes
    }

    /** 旧成员列表中不在新列表里的非本人成员，最多保留 3 项。 */
    fun removedMembers(account: String, oldMembers: String, newMembers: List<String>): List<String> {
        if (oldMembers.isEmpty() || oldMembers.length > 128_000 || newMembers.size > MAX_MEMBERS) return emptyList()
        val current = HashSet<String>(newMembers.size * 2)
        for (id in newMembers) if (id.isNotBlank()) current.add(id)
        val seen = HashSet<String>()
        val removed = ArrayList<String>()
        for (id in oldMembers.splitToSequence(';')) {
            if (id.isBlank() || id == account || id in current || !seen.add(id)) continue
            removed.add(id)
            if (removed.size > 3) return emptyList()
        }
        return removed
    }

    /** 退群变化：昵称取旧快照里的群内昵称。 */
    fun leaveChanges(account: String, oldMembers: String, newMembers: List<String>,
                     oldData: ByteArray?): List<Change> {
        val removed = removedMembers(account, oldMembers, newMembers)
        if (removed.isEmpty()) return emptyList()
        val names = oldData?.let { snapshot(account, oldMembers, it) } ?: emptyMap()
        return removed.map { Change(it, names[it].orEmpty(), null) }
    }

    private const val MAX_MEMBERS = 1000
}

/** 监听群成员列表与群房间资料写入，触发后交给后台线程处理。 */
internal class GroupActivityFeature : Feature {
    override val spec = WeChatFeatures.GROUP_ACTIVITY
    @Volatile private var monitor: Monitor? = null
    private var inserter: SystemNoticeInserter? = null
    private var cardSender: GroupCardSender? = null
    private lateinit var context: FeatureContext

    override fun install(context: FeatureContext) {
        this.context = context
        inserter = context.target("system_notice_insert")
                ?.takeIf(SystemNoticeSignature::matches)
                ?.let(::SystemNoticeInserter)
        if (inserter == null) {
            XLog.w(TAG, "系统提示入口未解析，本机提示回退本地构造写入")
            FeatureCapability.runtimeFailure(spec.id, "系统提示入口未解析")
        } else {
            FeatureCapability.clearRuntime(spec.id, "系统提示入口")
        }
        val memberWrite = requireNotNull(context.target("chatroom_memberlist_write")) { "群成员列表写入目标未解析" }
        val roomdataWrite = requireNotNull(context.target("chatroom_roomdata_write")) { "群成员资料写入目标未解析" }
        val memberField = requireNotNull(Reflect.field(memberWrite.declaringClass, "field_memberlist")) { "群成员字段未找到" }
        val roomField = requireNotNull(Reflect.field(memberWrite.declaringClass, "field_chatroomname")) { "群聊字段未找到" }
        val dataField = requireNotNull(Reflect.field(memberWrite.declaringClass, "field_roomdata")) { "群房间资料字段未找到" }
        context.hooks.hook(memberWrite, XposedInterface.Hooker { chain ->
            val current = monitor ?: return@Hooker chain.proceed()
            val self = chain.getThisObject()
            val room = Reflect.read(self, roomField) as? String
            val oldMembers = Reflect.read(self, memberField) as? String
            if (room.isNullOrBlank() || oldMembers == null) return@Hooker chain.proceed()
            val list = chain.getArgs().firstOrNull() as? List<*> ?: return@Hooker chain.proceed()
            val newMembers = ArrayList<String>(list.size)
            for (item in list) if (item is String && item.isNotBlank()) newMembers.add(item)
            if (GroupActivity.removedMembers(current.owner, oldMembers, newMembers).isEmpty()) {
                return@Hooker chain.proceed()
            }
            val oldData = (Reflect.read(self, dataField) as? ByteArray)
                    ?.takeIf { it.size <= MAX_ROOM_DATA }?.copyOf()
            val result = chain.proceed()
            if (monitor === current) current.onLeave(room, oldMembers, oldData, newMembers)
            return@Hooker result
        }, "x.group_activity.memberlist")
        context.hooks.hook(roomdataWrite, XposedInterface.Hooker { chain ->
            val current = monitor ?: return@Hooker chain.proceed()
            val self = chain.getThisObject()
            val oldData = (Reflect.read(self, dataField) as? ByteArray)
                    ?.takeIf { it.isNotEmpty() && it.size <= MAX_ROOM_DATA }?.copyOf()
            val result = chain.proceed()
            if (oldData != null && monitor === current) {
                val newData = (Reflect.read(self, dataField) as? ByteArray)
                        ?.takeIf { it.isNotEmpty() && it.size <= MAX_ROOM_DATA }
                if (newData != null && !oldData.contentEquals(newData)) {
                    val room = Reflect.read(self, roomField) as? String
                    if (room != null && room.isNotBlank()) {
                        current.onRename(room, oldData, newData)
                    }
                }
            }
            return@Hooker result
        }, "x.group_activity.roomdata")
        val link = requireNotNull(context.target("group_activity_link")) { "群成员动态链接目标未解析" }
        context.hooks.hook(link, XposedInterface.Hooker { chain ->
            if (!FeatureSwitch.on(context.config, spec.configKey, false)) {
                chain.proceed()
            } else {
                val args = chain.getArgs()
                val parsed = GroupActivityLinks.find(args)?.let(GroupActivityLinks::parse)
                val view = args.getOrNull(0) as? View
                if (parsed == null || !openProfile(context, view, parsed.first, parsed.second)) {
                    chain.proceed()
                } else {
                    XDiagnostics.hit(context.diagnostics, spec.id)
                    true
                }
            }
        }, "x.group_activity.link")
        if (context.has("chat_bind")) {
            runCatching { ChatMenuHost.install(context) }.onFailure {
                XLog.w(TAG, "聊天页绑定不可用")
                FeatureCapability.runtimeFailure(spec.id, "聊天页绑定不可用")
            }.onSuccess { FeatureCapability.clearRuntime(spec.id, "聊天页绑定") }
        }
        context.appContext?.let { app ->
            AiRuntime.bind(context)
            if (context.has("ai_text_scene") && context.has("net_scene_queue")) {
                runCatching { AiTextSender.install(context) }
                        .onFailure {
                            XLog.w(TAG, "群聊文字发送接口不可用")
                            FeatureCapability.runtimeFailure(spec.id, "群聊文字发送接口不可用")
                        }.onSuccess { FeatureCapability.clearRuntime(spec.id, "群聊文字发送") }
            }
            context.hooks.onRollback(SelfAccount.observe(app) { onAppearanceChanged(spec.id) })
        }
        context.hooks.onRollback { stop() }
        cardSender = runCatching {
            GroupCardSender(context.loader)
        }.onFailure {
            XLog.w(TAG, "群成员动态卡片发送接口初始化失败：${XLog.errorType(it)}")
            FeatureCapability.runtimeFailure(spec.id, "群成员动态卡片发送接口初始化失败")
        }.getOrNull()
        if (cardSender != null) FeatureCapability.clearRuntime(spec.id, "群成员动态卡片")
        onConfigChanged(spec.id, context.config.getBoolean(spec.configKey, false))
    }

    private fun openProfile(context: FeatureContext, view: View?, room: String, member: String): Boolean {
        val owner = view?.context ?: context.appContext ?: return false
        val intent = Intent().setClassName(owner.packageName, CONTACT_INFO_UI)
        intent.putExtra("Contact_User", member)
        intent.putExtra("Contact_ChatRoomId", room)
        intent.putExtra("room_name", room)
        intent.putExtra("Contact_Scene", 14)
        if (owner !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { owner.startActivity(intent) }.onFailure {
            XLog.w(TAG, "打开成员主页失败：${XLog.errorType(it)}")
        }.isSuccess
    }

    @Synchronized
    override fun onConfigChanged(featureId: String, enabled: Boolean) {
        val account = if (enabled) SelfAccount.wxid(context.appContext) else ""
        if (account.isBlank()) return stop()
        val raw = context.config.getString(XSettings.KEY_GROUP_ACTIVITY, "")
        if (monitor?.matches(account, raw) == true) return
        stop()
        val policy = GroupActivityPolicy.read(raw, account)
        if (!policy.local && !(policy.autoSend && policy.send.isNotEmpty())) return
        monitor = Monitor(account, raw, policy, inserter)
    }

    override fun onAppearanceChanged(featureId: String) {
        onConfigChanged(featureId, context.config.getBoolean(spec.configKey, false))
    }

    @Synchronized
    private fun stop() {
        val previous = monitor
        monitor = null
        previous?.close()
    }

    private inner class Monitor(
            val owner: String,
            private val settings: String,
            private val policy: GroupActivityPolicy,
            private val inserter: SystemNoticeInserter?
    ) {
        fun matches(account: String, raw: String) = account == owner && raw == settings

        private val worker = ThreadPoolExecutor(
                1, 1, 20, TimeUnit.SECONDS, ArrayBlockingQueue(MAX_PENDING_TASKS)
        ) { task ->
            Thread(task, "X-GroupActivity").apply { isDaemon = true }
        }.apply {
            allowCoreThreadTimeOut(true)
            rejectedExecutionHandler = RejectedExecutionHandler { _, _ ->
                XLog.w(TAG, "群成员动态待处理任务已满，丢弃本次变化")
            }
        }
        val api = HostWriteApi(context)

        @Synchronized
        fun close() {
            worker.shutdownNow()
        }

        fun onLeave(room: String, oldMembers: String, oldData: ByteArray?, newMembers: List<String>) {
            schedule {
                if (!active()) return@schedule
                val changes = GroupActivity.leaveChanges(owner, oldMembers, newMembers, oldData)
                if (changes.isEmpty()) return@schedule
                deliver(room, changes)
            }
        }

        fun onRename(room: String, oldData: ByteArray, newData: ByteArray) {
            val newCopy = newData.copyOf()
            schedule {
                if (!active()) return@schedule
                val changes = GroupActivity.renameChanges(oldData, newCopy)
                if (changes.isEmpty()) return@schedule
                XLog.i(TAG, "群昵称变化：${if (changes.any { it.member == owner }) "本人" else "成员"}")
                deliver(room, changes)
            }
        }

        private fun deliver(room: String, changes: List<GroupActivity.Change>) {
            policy.deliver(room, changes, ::active, api::groupName, api::publicNickname,
                    insert = { text ->
                        val inserted = insertSystem(room, text)
                        record(inserted)
                        inserted
                    },
                    submit = { text ->
                        val service = AiRuntime.current
                        if (service == null) {
                            record(false)
                            if (policy.localActive(room)) refreshChatAdapter()
                        } else service.sendText(owner, room, text, null, callback = { response ->
                            val sent = response.getOrDefault(false)
                            if (active()) {
                                record(sent)
                                if (!sent && policy.localActive(room)) refreshChatAdapter()
                            }
                        }, allowed = ::active)
                    },
                    memberLink = { name, member -> GroupActivityLinks.text(name, room, member) },
                    localRefresh = ::refreshChatAdapter,
                    submitCard = { title, subtitle, member -> sendCard(room, title, subtitle, member) })
        }

        private fun sendCard(room: String, title: String, subtitle: String, member: String) {
            if (!active()) return
            val sent = try {
                val sender = cardSender ?: throw IllegalStateException("卡片发送接口不可用")
                sender.send(room, title, subtitle, api.avatarUrl(member))
            } catch (error: Throwable) {
                XLog.w(TAG, "群成员动态卡片发送失败：${error.message ?: XLog.errorType(error)}")
                false
            }
            if (!active()) return
            record(sent)
            if (!sent && policy.localActive(room)) refreshChatAdapter()
        }

        private fun insertSystem(room: String, text: String): Boolean {
            val native = inserter
            if (native != null) {
                val called = native.insert(room, text)
                if (called && api.hasSystemNotice(room, text)) {
                    XLog.i(TAG, "系统提示已入库：微信入口")
                    return true
                }
                XLog.w(TAG, "微信入口未确认入库：${if (called) "无记录" else "调用失败"}，回退本地写入")
            }
            val rowId = api.insertSystemMessage(room, text, System.currentTimeMillis() / 1000L)
            XLog.i(TAG, "系统提示写入：本地行号 $rowId")
            return rowId > 0
        }

        private fun active() = monitor === this && context.hooks.isActive &&
                FeatureSwitch.on(context.config, spec.configKey, false) &&
                matches(api.editAccount(), context.config.getString(XSettings.KEY_GROUP_ACTIVITY, ""))

        private fun schedule(task: () -> Unit) {
            if (worker.isShutdown) return
            try {
                worker.execute {
                    try {
                        task()
                    } catch (error: Exception) {
                        if (active()) {
                            XDiagnostics.fail(spec.id)
                            XLog.w(TAG, "群成员动态处理失败：${XLog.errorType(error)}")
                        }
                    }
                }
            } catch (_: java.util.concurrent.RejectedExecutionException) {
            }
        }

        private fun record(ok: Boolean) {
            if (ok) XDiagnostics.hit(context.diagnostics, spec.id) else XDiagnostics.fail(spec.id)
        }

        /** 插入系统提示不会自动重排聊天页，主动通知当前适配器刷新。 */
        private fun refreshChatAdapter() {
            val adapter = ChatMenuHost.adapter()
            if (adapter == null) {
                XLog.w(TAG, "刷新聊天列表：适配器引用已失效")
                return
            }
            val refresh = Runnable {
                val entry = when {
                    callVoid(adapter, "g1") -> "g1"
                    callVoid(adapter, "notifyDataSetChanged") -> "notifyDataSetChanged"
                    else -> null
                }
                XLog.i(TAG, "刷新聊天列表：${if (entry == null) "无可用入口" else "已调用 $entry"}")
            }
            if (Looper.myLooper() == Looper.getMainLooper()) refresh.run()
            else Handler(Looper.getMainLooper()).post(refresh)
        }

        /** 调用适配器的无参 void 方法。 */
        private fun callVoid(adapter: Any, name: String): Boolean =
                try {
                    val method = adapter.javaClass.getMethod(name)
                    if (method.returnType != Void.TYPE) return false
                    method.isAccessible = true
                    method.invoke(adapter)
                    true
                } catch (_: Throwable) {
                    false
                }
    }

    private companion object {
        const val TAG = "X/GroupActivity"
        const val CONTACT_INFO_UI = "com.tencent.mm.plugin.profile.ui.ContactInfoUI"
    }
}
