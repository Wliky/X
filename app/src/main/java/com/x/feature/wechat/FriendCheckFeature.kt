package com.x.feature.wechat

import android.app.Activity
import android.content.Intent
import android.content.SharedPreferences
import com.x.adapt.wechat.WeChatSymbols
import com.x.config.ConfigSource
import com.x.config.XConfig
import com.x.core.Reflect
import com.x.core.XLog
import com.x.diagnostics.FeatureCapability
import com.x.feature.Feature
import com.x.feature.FeatureContext
import com.x.feature.FeatureRuntime
import com.x.host.SelfAccount
import com.x.ui.SettingsOverlay
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.util.ArrayDeque
import java.util.LinkedHashSet
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

private const val TAG = "X/FriendCheck"
private const val WECHAT_LAUNCHER = "com.tencent.mm.ui.LauncherUI"
private const val EXTRA_OPEN_FRIEND_CHECK = "x_open_friend_check"
private const val OPEN_REQUEST_CODE = 0x584643

/** 好友删除检测：逐个探查好友关系并记录结果。 */
class FriendCheckFeature : Feature {

    override val spec = WeChatFeatures.FRIEND_CHECK

    private var runtimeRef: FriendCheckRuntime? = null

    internal companion object {
        fun current(): FriendCheckRuntime? =
                (FeatureRuntime.find(WeChatFeatures.FRIEND_CHECK.id) as? FriendCheckFeature)?.runtimeRef
    }

    override fun install(context: FeatureContext) {
        val scene = requireNotNull(context.targetClass("remittance_scene")) { "转账下单场景未解析" }
        val ctor = findProbeConstructor(scene) ?: error("转账下单场景缺少可用构造器")
        val callback = requireNotNull(context.target("remittance_callback")) { "转账下单回调未解析" }
        val delete = requireNotNull(context.target("contact_delete")) { "删除好友接口未解析" }
        val labelList = requireNotNull(context.target("contact_label_list")) { "联系人标签列表接口未解析" }
        val labelAdd = requireNotNull(context.target("contact_label_add")) { "新增联系人标签接口未解析" }
        val labelApply = requireNotNull(context.target("contact_label_apply")) { "设置联系人标签接口未解析" }
        val profile = requireNotNull(context.target("profile_contact_init")) { "联系人资料页入口未解析" }
        val queueInstalled = WeChatNetQueue.install(context)
        if (!queueInstalled) {
            XLog.w(TAG, "网络队列捕获点未就绪")
            FeatureCapability.runtimeFailure(spec.id, "网络队列捕获点未就绪")
        } else {
            FeatureCapability.clearRuntime(spec.id, "网络队列捕获点")
        }
        val api = HostWriteApi(context)
        val host = WeChatFriendCheckHost(
                context, api, ctor, delete, labelList, labelAdd, labelApply, profile.declaringClass
        )
        val app = context.appContext
        val notifier = app?.let { FriendCheckNotifier(it, openContentIntent(it)) }
        val runtime = FriendCheckRuntime(
                config = context.config,
                host = host,
                account = { SelfAccount.wxid(context.appContext) },
                store = { owner -> context.dataPreferences("friend_check:$owner") },
                onSnapshot = { snapshot -> notifier?.update(snapshot) }
        )
        runtimeRef = runtime
        context.hooks.onRollback {
            if (runtimeRef === runtime) runtimeRef = null
            runtime.close()
            notifier?.clear()
        }
        context.hooks.hook(callback, XposedInterface.Hooker { chain ->
            val self = chain.getThisObject()
            val args = chain.getArgs()
            val errCode = (args.getOrNull(0) as? Number)?.toInt() ?: 0
            val errMsg = args.getOrNull(1)?.toString().orEmpty()
            val json = args.getOrNull(2) as? JSONObject
            val result = chain.proceed()
            runtime.onProbeCallback(self, errCode, errMsg, json)
            result
        }, "x.friend_check.callback")
        installOpenHooks(context)
        XLog.d(TAG, "好友删除检测已接管：${scene.name}#${callback.name}")
    }

    private fun openContentIntent(app: android.content.Context): android.app.PendingIntent? {
        return runCatching {
            val intent = Intent().apply {
                setClassName(app.packageName, WECHAT_LAUNCHER)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(EXTRA_OPEN_FRIEND_CHECK, true)
            }
            android.app.PendingIntent.getActivity(
                    app, OPEN_REQUEST_CODE, intent,
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
            )
        }.getOrNull()
    }

    private fun installOpenHooks(context: FeatureContext) {
        val launcher = runCatching { Class.forName(WECHAT_LAUNCHER, false, context.loader) }.getOrNull()
        if (launcher == null) {
            XLog.w(TAG, "主界面入口未命中，无法从通知打开好友检测")
            FeatureCapability.runtimeFailure(spec.id, "主界面入口未命中")
            return
        }
        FeatureCapability.clearRuntime(spec.id, "主界面入口")
        val onCreate = Reflect.methodUp(launcher, "onCreate", android.os.Bundle::class.java)
        if (onCreate != null) {
            context.hooks.hook(onCreate, XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                (chain.getThisObject() as? Activity)?.let(::openFromIntent)
                result
            }, "x.friend_check.open.create")
        }
        val onNewIntent = Reflect.methodUp(launcher, "onNewIntent", Intent::class.java)
        if (onNewIntent != null) {
            context.hooks.hook(onNewIntent, XposedInterface.Hooker { chain ->
                val intent = chain.getArgs().getOrNull(0) as? Intent
                val result = chain.proceed()
                (chain.getThisObject() as? Activity)?.let { openFromIntent(it, intent) }
                result
            }, "x.friend_check.open.new")
        }
    }

    private fun openFromIntent(activity: Activity, incoming: Intent? = null) {
        val intent = incoming ?: activity.intent ?: return
        val request = runCatching {
            intent.getBooleanExtra(EXTRA_OPEN_FRIEND_CHECK, false)
        }.getOrDefault(false)
        if (!request) return
        intent.removeExtra(EXTRA_OPEN_FRIEND_CHECK)
        try {
            activity.intent?.removeExtra(EXTRA_OPEN_FRIEND_CHECK)
        } catch (_: Throwable) {
        }
        val decor = activity.window?.decorView ?: return
        fun attempt(delay: Long, remaining: Int) {
            decor.postDelayed({
                if (activity.isFinishing || activity.isDestroyed) return@postDelayed
                if (decor.isAttachedToWindow || remaining <= 0) {
                    SettingsOverlay.showFeature(activity, WeChatFeatures.FRIEND_CHECK.id)
                } else {
                    attempt(200L, remaining - 1)
                }
            }, delay)
        }
        attempt(200L, 15)
    }

    override fun onConfigChanged(featureId: String, enabled: Boolean) {
        runtimeRef?.configChanged(enabled)
    }

    private fun findProbeConstructor(scene: Class<*>): Constructor<*>? =
            scene.declaredConstructors.firstOrNull { ctor ->
                val types = ctor.parameterTypes
                types.size in 30..31 &&
                        types[0] == java.lang.Double.TYPE &&
                        types[1] == String::class.java &&
                        types[2] == String::class.java &&
                        types[3] == String::class.java &&
                        types[19].name == "com.tencent.mm.autogen.events.F2fDynamicStartPayEvent" &&
                        types[29] == java.lang.Boolean.TYPE
            }?.apply { isAccessible = true }
}

/** 宿主侧的探查、删除、标签与好友列表访问。 */
internal interface FriendCheckHost {
    fun ready(): Boolean
    fun createProbe(wxid: String): Any?
    fun send(scene: Any): Boolean
    fun deleteFriend(wxid: String, clearRecord: Boolean): Boolean
    fun friends(account: String): List<FriendCheckLogic.Friend>
    fun appendLabel(wxid: String, labelName: String): Boolean
    fun openProfile(activity: Activity, wxid: String)
}

private class WeChatFriendCheckHost(
        private val context: FeatureContext,
        private val api: HostWriteApi,
        private val probeCtor: Constructor<*>,
        private val deleteMethod: Method,
        private val labelListMethod: Method,
        private val labelAddMethod: Method,
        private val labelApplyMethod: Method,
        private val profileClass: Class<*>
) : FriendCheckHost {

    @Volatile
    private var processNameMethod: Method? = null
    @Volatile
    private var processNameResolved = false
    @Volatile
    private var deleteService: Any? = null
    @Volatile
    private var labelManager: Any? = null
    @Volatile
    private var labelManagerResolved = false

    override fun ready(): Boolean = WeChatNetQueue.ready()

    override fun createProbe(wxid: String): Any? {
        return try {
            val types = probeCtor.parameterTypes
            if (types.size < 30) return null
            val args = Array<Any?>(types.size) { defaultArg(types[it]) }
            args[0] = 1.0
            args[1] = "1"
            args[2] = wxid
            args[4] = 31
            args[5] = 2
            args[13] = 11
            val scene = probeCtor.newInstance(*args)
            processName()?.let { method ->
                try {
                    method.invoke(scene, "RemittanceProcess")
                } catch (_: Throwable) {
                }
            }
            scene
        } catch (t: Throwable) {
            XLog.w(TAG, "构造检测请求失败：${XLog.errorType(t)}")
            null
        }
    }

    override fun send(scene: Any): Boolean = WeChatNetQueue.send(scene)

    override fun deleteFriend(wxid: String, clearRecord: Boolean): Boolean {
        return try {
            val service = deleteService?.takeIf { deleteMethod.declaringClass.isInstance(it) }
                    ?: resolveService(deleteMethod.declaringClass)?.also { deleteService = it }
                    ?: run {
                        XLog.trace(TAG, "删除服务实例获取失败")
                        return false
                    }
            val clear = clearRecord || !api.hasMessageWith(wxid)
            deleteMethod.isAccessible = true
            when (deleteMethod.parameterTypes.size) {
                2 -> deleteMethod.invoke(service, wxid, clear)
                3 -> deleteMethod.invoke(service, wxid, clear, false)
                else -> return false
            }
            XLog.trace(TAG, "已提交删除好友，清空聊天记录=$clear")
            true
        } catch (t: Throwable) {
            XLog.trace(TAG, "删除好友失败：${XLog.errorType(t)}")
            false
        }
    }

    override fun friends(account: String): List<FriendCheckLogic.Friend> = api.friendCheckFriends(account)

    override fun appendLabel(wxid: String, labelName: String): Boolean {
        val name = FriendCheckLogic.cleanLabelName(labelName)
        if (name.isEmpty()) return false
        val manager = manager() ?: run {
            XLog.trace(TAG, "标签管理器未就绪")
            return false
        }
        var labels = labels(manager)
        if (name !in labels) {
            val added = runCatching {
                labelAddMethod.isAccessible = true
                labelAddMethod.invoke(manager, ArrayList(listOf(name)))
            }.onFailure { XLog.trace(TAG, "新增标签调用失败：${XLog.errorType(it)}") }.isSuccess
            if (!added) return false
            var waited = 0L
            while (waited < LABEL_WAIT_MS && name !in labels) {
                Thread.sleep(LABEL_POLL_MS)
                waited += LABEL_POLL_MS
                labels = labels(manager)
            }
            if (name !in labels) {
                XLog.trace(TAG, "新增标签未同步，等待 ${waited}ms，当前标签数=${labels.size}")
                return false
            }
        }
        val names = api.contactLabelNames(wxid).toMutableList()
        if (name !in names) names.add(name)
        val applied = runCatching {
            labelApplyMethod.isAccessible = true
            labelApplyMethod.invoke(manager, wxid, ArrayList(names))
        }.onFailure { XLog.trace(TAG, "设置标签调用失败：${XLog.errorType(it)}") }.isSuccess
        if (!applied) {
            XLog.trace(TAG, "设置标签调用异常")
            return false
        }
        XLog.trace(TAG, "已提交设置标签，标签数=${names.size}")
        return true
    }

    override fun openProfile(activity: Activity, wxid: String) {
        if (wxid.isBlank() || activity.isFinishing || activity.isDestroyed) return
        runCatching {
            val intent = Intent().setClass(activity, profileClass)
            intent.putExtra("Contact_User", wxid)
            activity.startActivity(intent)
        }.onFailure { XLog.w(TAG, "打开资料页失败：${XLog.errorType(it)}") }
    }

    private fun labels(manager: Any): List<String> {
        return try {
            labelListMethod.isAccessible = true
            (labelListMethod.invoke(manager) as? List<*>)?.filterIsInstance<String>()?.map { it.trim() }
                    ?.filter { it.isNotEmpty() } ?: emptyList()
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun manager(): Any? {
        labelManager?.let { return it }
        if (labelManagerResolved) return null
        synchronized(this) {
            labelManager?.let { return it }
            if (labelManagerResolved) return null
            labelManagerResolved = true
            val instance = resolveService(labelListMethod.declaringClass)
                    ?.also { XLog.trace(TAG, "标签管理器已就绪") }
            if (instance == null) XLog.trace(TAG, "标签管理器创建失败")
            labelManager = instance
            return instance
        }
    }

    private fun resolveService(owner: Class<*>): Any? {
        val types = LinkedHashSet<Class<*>>()
        val pending = ArrayDeque<Class<*>>()
        pending.add(owner)
        while (pending.isNotEmpty()) {
            val type = pending.removeFirst()
            if (type == Any::class.java || !types.add(type)) continue
            pending.addAll(type.interfaces)
            type.superclass?.let(pending::add)
        }
        for (type in types) {
            val value = runCatching { WeChatSymbols.pluginService(context.loader, type) }.getOrNull()
            if (value != null && owner.isInstance(value)) return value
        }
        for (field in owner.declaredFields) {
            if (!java.lang.reflect.Modifier.isStatic(field.modifiers)) continue
            if (!owner.isAssignableFrom(field.type)) continue
            val value = runCatching {
                field.isAccessible = true
                field.get(null)
            }.getOrNull()
            if (value != null && owner.isInstance(value)) return value
        }
        return runCatching {
            val ctor = owner.getDeclaredConstructor().apply { isAccessible = true }
            ctor.newInstance()
        }.getOrNull()
    }

    private fun processName(): Method? {
        if (processNameResolved) return processNameMethod
        synchronized(this) {
            if (!processNameResolved) {
                processNameMethod = Reflect.methodUp(probeCtor.declaringClass, "setProcessName", String::class.java)
                processNameResolved = true
            }
            return processNameMethod
        }
    }

    private fun defaultArg(type: Class<*>): Any? = when (type) {
        java.lang.Boolean.TYPE -> false
        java.lang.Byte.TYPE -> 0.toByte()
        java.lang.Short.TYPE -> 0.toShort()
        java.lang.Integer.TYPE -> 0
        java.lang.Long.TYPE -> 0L
        java.lang.Float.TYPE -> 0f
        java.lang.Double.TYPE -> 0.0
        String::class.java -> ""
        else -> null
    }

    private companion object {
        const val LABEL_WAIT_MS = 15_000L
        const val LABEL_POLL_MS = 500L
    }
}

/** 检测任务调度、结果记录与自动处理。 */
internal class FriendCheckRuntime(
        private val config: ConfigSource,
        private val host: FriendCheckHost,
        private val account: () -> String,
        private val store: (String) -> SharedPreferences?,
        private val clock: () -> Long = System::currentTimeMillis,
        private val random: Random = Random.Default,
        private val onSnapshot: (Snapshot) -> Unit = {}
) {

    data class Snapshot(
            val enabled: Boolean = false,
            val running: Boolean = false,
            val preparing: Boolean = false,
            val status: String = "等待检测",
            val total: Int = 0,
            val checked: Int = 0,
            val deletedCount: Int = 0,
            val suspectCount: Int = 0,
            val failedCount: Int = 0,
            val pendingCount: Int = 0,
            val labeling: Boolean = false,
            val deleting: Boolean = false,
            val results: List<FriendCheckLogic.Result> = emptyList()
    )

    private enum class Purpose { CHECK, RECHECK }

    private data class QueueItem(val wxid: String, val name: String, val attempt: Int)

    private class ActiveProbe(
            val item: QueueItem,
            val scene: Any,
            val purpose: Purpose,
            var timeout: java.util.concurrent.ScheduledFuture<*>? = null,
            var nextSendAt: Long = 0L
    )

    private class BatchDelete(
            val pending: ArrayDeque<QueueItem>,
            val clearRecord: Boolean,
            val total: Int,
            var processed: Int = 0,
            var deleted: Int = 0
    )

    private val lock = Any()
    private val mutableSnapshot = MutableStateFlow(Snapshot())
    val snapshot = mutableSnapshot.asStateFlow()
    private val worker = ScheduledThreadPoolExecutor(1) { runnable ->
        Thread(runnable, "X-FriendCheck").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    private val labelWorker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "X-FriendCheckLabel").apply { isDaemon = true }
    }

    private val queue = ArrayDeque<QueueItem>()
    private val results = ArrayList<FriendCheckLogic.Result>()
    private var total = 0
    private var running = false
    private var statusText = "等待检测"
    private var activeProbe: ActiveProbe? = null
    private var batchDelete: BatchDelete? = null
    private var labeling = false
    private var preparing = false
    private var loadedFor = ""
    private var persistVersion = 0L
    private var persistedVersion = 0L
    private var persistScheduled = false
    private var persistDeadlineNanos = 0L
    private var persistFuture: ScheduledFuture<*>? = null
    private var lastPersistWriteNanos = Long.MIN_VALUE
    @Volatile
    private var closed = false

    init {
        synchronized(lock) {
            ensureLoadedLocked(account().trim())
            publishLocked()
        }
    }

    private fun enabled(): Boolean =
            FeatureSwitch.on(config, XConfig.KEY_FRIEND_CHECK, XConfig.DEFAULT_FRIEND_CHECK)

    private fun labelName(): String =
            FriendCheckLogic.cleanLabelName(XConfig.DEFAULT_FRIEND_CHECK_TAG_NAME)

    /** 功能开关变化时停止进行中的任务。 */
    fun configChanged(enabled: Boolean) {
        if (enabled) return
        synchronized(lock) {
            if (preparing) {
                preparing = false
                statusText = "等待检测"
                publishLocked()
            }
            if (running || activeProbe != null || batchDelete != null) {
                running = false
                batchDelete = null
                val probe = activeProbe
                activeProbe = null
                probe?.timeout?.cancel(false)
                if (probe != null && probe.purpose == Purpose.CHECK) queue.addFirst(probe.item)
                statusText = "检测已暂停，可继续"
                requestPersistLocked(0L)
            }
            publishLocked()
        }
    }

    /** 开始新检测或继续已暂停的任务。 */
    fun start(): String {
        if (!enabled()) return "请先开启好友删除检测"
        if (closed) return "检测已关闭"
        if (!host.ready()) {
            synchronized(lock) { publishLocked() }
            return "网络通道尚未就绪，请稍后再试"
        }
        val owner = account().trim()
        if (owner.isEmpty()) return "未获取到当前账号"
        val resume = synchronized(lock) {
            if (running) return "检测正在运行"
            if (preparing) return "正在读取好友列表"
            if (labeling) return "正在添加标签"
            if (batchDelete != null) return "正在删除好友，请稍候"
            ensureLoadedLocked(owner)
            if (queue.isNotEmpty()) {
                running = true
                statusText = "检测运行中"
                requestPersistLocked(0L)
                publishLocked()
                scheduleDispatchLocked(0L)
                true
            } else {
                false
            }
        }
        if (resume) return "检测已开始"
        synchronized(lock) {
            if (closed) return "检测已关闭"
            if (running) return "检测正在运行"
            if (preparing) return "正在读取好友列表"
            if (labeling) return "正在添加标签"
            if (batchDelete != null) return "正在删除好友，请稍候"
            ensureLoadedLocked(owner)
            preparing = true
            statusText = "正在读取好友列表"
            publishLocked()
        }
        val submitted = runCatching { worker.execute { loadFriendsAndStart(owner) } }.isSuccess
        if (!submitted) {
            synchronized(lock) {
                if (preparing) {
                    preparing = false
                    statusText = "检测已关闭"
                    publishLocked()
                }
            }
            return "检测已关闭"
        }
        return "正在读取好友列表"
    }

    private fun loadFriendsAndStart(owner: String) {
        if (!enabled() || closed) {
            stopPreparing("检测已停止")
            return
        }
        val friends = try {
            host.friends(owner)
        } catch (t: Throwable) {
            stopPreparing("读取好友列表失败：${t.message.orEmpty()}")
            return
        }
        val usable = friends.filter { FriendCheckLogic.usableFriendId(it.wxid, owner) }
                .distinctBy { it.wxid }
        synchronized(lock) {
            if (!preparing) return
            preparing = false
            if (closed) return
            if (!enabled()) {
                statusText = "检测已停止"
                publishLocked()
                return
            }
            if (account().trim() != owner) {
                statusText = "当前账号已变化，请重试"
                publishLocked()
                return
            }
            if (usable.isEmpty()) {
                statusText = "没有可检测的好友"
                publishLocked()
                return
            }
            results.clear()
            queue.clear()
            usable.forEach { queue.addLast(QueueItem(it.wxid, it.name, 0)) }
            total = queue.size
            running = true
            statusText = "检测运行中"
            requestPersistLocked(0L)
            publishLocked()
            scheduleDispatchLocked(0L)
        }
    }

    private fun stopPreparing(status: String) {
        synchronized(lock) {
            if (!preparing) return
            preparing = false
            if (closed) return
            statusText = status
            publishLocked()
        }
    }

    /** 暂停检测或删除并保留当前进度。 */
    fun pause(): String {
        var stoppedDelete = false
        synchronized(lock) {
            if (preparing) {
                preparing = false
                statusText = "等待检测"
                publishLocked()
                return "已取消读取好友列表"
            }
            if (!running && activeProbe == null && batchDelete == null) return "当前没有运行中的任务"
            running = false
            if (batchDelete != null) {
                batchDelete = null
                stoppedDelete = true
            }
            val probe = activeProbe
            activeProbe = null
            probe?.timeout?.cancel(false)
            if (probe != null && probe.purpose == Purpose.CHECK) queue.addFirst(probe.item)
            statusText = if (stoppedDelete) "删除已停止" else "检测已暂停，可继续"
            requestPersistLocked(0L)
            publishLocked()
        }
        return if (stoppedDelete) "删除已停止" else "进度已保存"
    }

    /** 清空检测队列与结果。 */
    fun reset(): String {
        synchronized(lock) {
            if (closed) return "检测已关闭"
            if (labeling) return "正在添加标签"
            if (batchDelete != null) return "正在删除好友，请稍候"
            preparing = false
            running = false
            batchDelete = null
            val probe = activeProbe
            activeProbe = null
            probe?.timeout?.cancel(false)
            queue.clear()
            results.clear()
            total = 0
            statusText = "等待检测"
            clearStoredLocked()
            persistVersion++
            persistedVersion = persistVersion
            cancelPersistLocked()
            publishLocked()
        }
        return "检测进度已重置"
    }

    /** 手动删除已确认删除的好友，逐位重测确认后删除。 */
    fun deleteAbnormal(clearRecord: Boolean): String {
        if (!enabled()) return "请先开启好友删除检测"
        if (closed) return "检测已关闭"
        val count = synchronized(lock) {
            if (closed) return "检测已关闭"
            if (preparing) return "正在读取好友列表"
            if (labeling) return "正在添加标签"
            if (batchDelete != null) return "正在删除好友"
            if (running || activeProbe != null) return "请先暂停检测或等待检测完成"
            val list = FriendCheckLogic.deletedTargets(results)
            if (list.isEmpty()) return "没有可删除的已删除好友"
            batchDelete = BatchDelete(
                    ArrayDeque(list.map { QueueItem(it.wxid, it.name, 0) }),
                    clearRecord,
                    list.size
            )
            statusText = "准备重测并删除 ${list.size} 位已删除好友"
            publishLocked()
            list.size
        }
        if (runCatching { worker.execute { processNextBatchDelete() } }.isFailure) {
            synchronized(lock) { batchDelete = null }
            return "检测已关闭"
        }
        return "开始删除 $count 位已删除好友"
    }

    /** 手动为已删除和疑删除好友追加默认标签。 */
    fun addLabels(): String {
        if (!enabled()) return "请先开启好友删除检测"
        if (closed) return "检测已关闭"
        val label = labelName()
        if (label.isEmpty()) return "标签名无效"
        val targets = synchronized(lock) {
            if (closed) return "检测已关闭"
            if (preparing) return "正在读取好友列表"
            if (labeling) return "正在添加标签"
            if (running || activeProbe != null || batchDelete != null) return "请先暂停检测或等待任务完成"
            val list = FriendCheckLogic.labelTargets(results).map { it.wxid }
            if (list.isEmpty()) return "没有可添加标签的好友"
            labeling = true
            statusText = "正在添加标签（0/${list.size}）"
            requestPersistLocked(0L)
            publishLocked()
            list
        }
        val started = runCatching {
            labelWorker.execute {
                var success = 0
                var failure = 0
                var stopped = false
                for (index in targets.indices) {
                    if (closed || !enabled()) {
                        stopped = true
                        break
                    }
                    val wxid = targets[index]
                    val done = runCatching { host.appendLabel(wxid, label) }.getOrDefault(false)
                    if (closed || !enabled()) {
                        stopped = true
                        break
                    }
                    if (done) success++ else failure++
                    synchronized(lock) {
                        val position = results.indexOfFirst { it.wxid == wxid }
                        if (position >= 0) {
                            val old = results[position]
                            val suffix = if (done) "已加标签" else "加标签失败"
                            if (!old.detail.contains(suffix)) {
                                results[position] = old.copy(detail = "${old.detail} · $suffix")
                            }
                        }
                        statusText = "正在添加标签（${index + 1}/${targets.size}）"
                        requestPersistLocked(PERSIST_DELAY_MS)
                        publishLocked()
                    }
                }
                synchronized(lock) {
                    labeling = false
                    if (!closed) {
                        statusText = if (stopped) "标签「$label」已停止：成功 $success，失败 $failure"
                        else "标签「$label」完成：成功 $success，失败 $failure"
                        requestPersistLocked(0L)
                        publishLocked()
                    }
                }
            }
        }.isSuccess
        if (!started) {
            synchronized(lock) {
                labeling = false
                if (!closed) publishLocked()
            }
            return "检测已关闭"
        }
        return "开始为 ${targets.size} 位好友添加标签「$label」"
    }

    /** 打开好友资料页。 */
    fun openProfile(activity: Activity, wxid: String) = host.openProfile(activity, wxid)

    /** 宿主回调入口，只接受本模块构造的探查请求。 */
    fun onProbeCallback(scene: Any?, errCode: Int, errMsg: String, response: JSONObject?) {
        if (!enabled() || closed) return
        val probe = synchronized(lock) {
            val current = activeProbe
            if (current == null || current.scene !== scene) {
                null
            } else {
                current.timeout?.cancel(false)
                activeProbe = null
                current
            }
        } ?: return
        val reqKey = runCatching { response?.optString("req_key") }.getOrNull()
        if (closed || worker.isShutdown) return
        try {
            worker.execute {
                if (probe.purpose == Purpose.CHECK) {
                    handleCheckResponse(probe, errCode, errMsg, reqKey)
                } else {
                    handleBatchRecheckResponse(probe, errCode, errMsg, reqKey)
                }
            }
        } catch (_: Throwable) {
        }
    }

    /** 释放工作线程。 */
    fun close() {
        val state = synchronized(lock) {
            closed = true
            preparing = false
            running = false
            labeling = false
            batchDelete = null
            val probe = activeProbe
            activeProbe = null
            probe?.timeout?.cancel(false)
            persistVersion++
            persistedVersion = persistVersion
            cancelPersistLocked()
            capturePersistLocked()
        }
        state?.let(::writePersist)
        worker.shutdownNow()
        labelWorker.shutdownNow()
    }

    private fun handleCheckResponse(probe: ActiveProbe, errCode: Int, errMsg: String, reqKey: String?) {
        if (!enabled() || closed) return
        val (verdict, detail) = FriendCheckLogic.classify(errCode, errMsg, reqKey)
        val name = probe.item.name.ifBlank { probe.item.wxid }
        recordProbeResult(FriendCheckLogic.Result(probe.item.wxid, name, verdict, detail), probe.nextSendAt)
    }

    private fun processNextBatchDelete() {
        if (!enabled() || closed) {
            stopBatchDelete("检测已关闭，删除已停止")
            return
        }
        val item = synchronized(lock) {
            val batch = batchDelete ?: return
            if (batch.pending.isEmpty()) {
                batchDelete = null
                statusText = "删除完成：成功 ${batch.deleted}，未删除 ${batch.total - batch.deleted}"
                requestPersistLocked(0L)
                publishLocked()
                return
            }
            val next = batch.pending.removeFirst()
            statusText = "正在重测 ${next.name}（${batch.processed + 1}/${batch.total}）"
            publishLocked()
            next
        }
        startBatchRecheck(item)
    }

    private fun stopBatchDelete(status: String) {
        synchronized(lock) {
            if (batchDelete == null) return
            batchDelete = null
            val probe = activeProbe
            activeProbe = null
            probe?.timeout?.cancel(false)
            statusText = status
            requestPersistLocked(0L)
            publishLocked()
        }
    }

    private fun startBatchRecheck(item: QueueItem) {
        if (!enabled() || closed) {
            finishBatchItem(item.wxid, null, "删除已停止", deleted = false)
            return
        }
        if (!host.ready()) {
            finishBatchItem(item.wxid, null, "重测通道未就绪，未删除", deleted = false)
            return
        }
        val scene = runCatching { host.createProbe(item.wxid) }.getOrNull()
        if (scene == null) {
            finishBatchItem(item.wxid, null, "重测请求构造失败，未删除", deleted = false)
            return
        }
        val probe = ActiveProbe(item, scene, Purpose.RECHECK)
        synchronized(lock) {
            if (batchDelete == null || !enabled() || closed) return
            activeProbe = probe
        }
        val sent = runCatching { host.send(scene) }.getOrDefault(false)
        if (!sent) {
            synchronized(lock) { if (activeProbe === probe) activeProbe = null }
            finishBatchItem(item.wxid, null, "重测请求发送失败，未删除", deleted = false)
            return
        }
        if (scheduleTimeout(probe) == null) {
            synchronized(lock) { if (activeProbe === probe) activeProbe = null }
            finishBatchItem(item.wxid, null, "重测超时，未删除", deleted = false)
        }
    }

    private fun handleBatchRecheckResponse(probe: ActiveProbe, errCode: Int, errMsg: String, reqKey: String?) {
        if (!enabled() || closed) {
            stopBatchDelete("删除已停止")
            return
        }
        val clear = synchronized(lock) { batchDelete?.clearRecord } ?: return
        val (verdict, detail) = FriendCheckLogic.classify(errCode, errMsg, reqKey)
        if (verdict != FriendCheckLogic.Verdict.DELETED) {
            val text = when (verdict) {
                FriendCheckLogic.Verdict.NORMAL -> "重测正常，未删除"
                FriendCheckLogic.Verdict.SUSPECT -> "重测为疑删除，未删除"
                else -> "重测失败，未删除：$detail"
            }
            finishBatchItem(probe.item.wxid, verdict, text, deleted = false)
            return
        }
        val deleted = runCatching { host.deleteFriend(probe.item.wxid, clear) }.getOrDefault(false)
        val text = if (deleted) "已确认删除，已移除好友" else "已确认删除，移除失败"
        finishBatchItem(probe.item.wxid, FriendCheckLogic.Verdict.DELETED, text, deleted = deleted)
    }

    private fun finishBatchItem(
            wxid: String,
            verdict: FriendCheckLogic.Verdict?,
            detail: String,
            deleted: Boolean
    ) {
        var more = false
        synchronized(lock) {
            val index = results.indexOfFirst { it.wxid == wxid }
            if (index >= 0) {
                val old = results[index]
                results[index] = old.copy(
                        verdict = verdict ?: old.verdict,
                        detail = detail,
                        deleted = old.deleted || deleted
                )
            }
            val batch = batchDelete
            if (batch != null) {
                batch.processed++
                if (deleted) batch.deleted++
                if (batch.pending.isEmpty()) {
                    batchDelete = null
                    statusText = "删除完成：成功 ${batch.deleted}，未删除 ${batch.total - batch.deleted}"
                } else {
                    statusText = detail
                    more = true
                }
            } else {
                statusText = detail
            }
            requestPersistLocked(if (more) PERSIST_DELAY_MS else 0L)
            publishLocked()
        }
        if (more && !closed && !worker.isShutdown) {
            try {
                worker.execute { processNextBatchDelete() }
            } catch (_: Throwable) {
            }
        }
    }

    private fun scheduleDispatchLocked(delayMillis: Long) {
        if (closed || worker.isShutdown) return
        try {
            worker.schedule({ dispatchNext() }, delayMillis.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
        }
    }

    private fun scheduleNext(nextAt: Long) {
        synchronized(lock) {
            if (!running || closed) return
            scheduleDispatchLocked(nextAt - clock())
        }
    }

    private fun dispatchNext() {
        if (!enabled() || closed) return
        val item = synchronized(lock) {
            if (!running || activeProbe != null) return
            if (queue.isEmpty()) {
                completeIfFinishedLocked()
                return
            }
            queue.removeFirst()
        }
        val name = item.name.ifBlank { item.wxid }
        val scene = runCatching { host.createProbe(item.wxid) }.getOrNull()
        if (scene == null) {
            recordProbeResult(FriendCheckLogic.Result(item.wxid, name,
                    FriendCheckLogic.Verdict.FAILED, "构造检测请求失败"), clock())
            return
        }
        val probe = ActiveProbe(item, scene, Purpose.CHECK)
        synchronized(lock) {
            if (!running || closed) {
                queue.addFirst(item)
                requestPersistLocked(0L)
                publishLocked()
                return
            }
            activeProbe = probe
            statusText = "正在检测 $name"
            requestPersistLocked(PERSIST_DELAY_MS)
            publishLocked()
        }
        val sent = runCatching { host.send(scene) }.getOrDefault(false)
        if (!sent) {
            synchronized(lock) { if (activeProbe === probe) activeProbe = null }
            handleRetryOrFailure(probe, "检测请求发送失败")
            return
        }
        probe.nextSendAt = clock() + FriendCheckLogic.nextInterval(random)
        val future = scheduleTimeout(probe)
        if (future == null) {
            synchronized(lock) { if (activeProbe === probe) activeProbe = null }
            handleRetryOrFailure(probe, "检测请求超时")
        }
    }

    private fun scheduleTimeout(probe: ActiveProbe): java.util.concurrent.ScheduledFuture<*>? {
        if (closed || worker.isShutdown) return null
        val future = runCatching {
            worker.schedule({ onProbeTimeout(probe) }, TIMEOUT_MS, TimeUnit.MILLISECONDS)
        }.getOrNull() ?: return null
        synchronized(lock) {
            if (activeProbe === probe) probe.timeout = future else future.cancel(false)
        }
        return future
    }

    private fun onProbeTimeout(probe: ActiveProbe) {
        synchronized(lock) {
            if (activeProbe !== probe) return
            activeProbe = null
        }
        if (probe.purpose == Purpose.CHECK) {
            handleRetryOrFailure(probe, "检测超时")
        } else {
            finishBatchItem(probe.item.wxid, null, "重测超时，未删除", deleted = false)
        }
    }

    private fun handleRetryOrFailure(probe: ActiveProbe, reason: String) {
        val retry = probe.item.attempt < MAX_RETRIES
        if (retry) {
            val scheduled = synchronized(lock) {
                if (!running || closed) {
                    queue.addFirst(probe.item)
                    requestPersistLocked(0L)
                    publishLocked()
                    false
                } else {
                    queue.addFirst(probe.item.copy(attempt = probe.item.attempt + 1))
                    statusText = "$reason，准备重试"
                    requestPersistLocked(PERSIST_DELAY_MS)
                    publishLocked()
                    true
                }
            }
            if (scheduled) {
                val nextAt = if (probe.nextSendAt > 0L) probe.nextSendAt else clock() + RETRY_DELAY_MS
                scheduleNext(nextAt)
            }
            return
        }
        val name = probe.item.name.ifBlank { probe.item.wxid }
        recordProbeResult(FriendCheckLogic.Result(probe.item.wxid, name, FriendCheckLogic.Verdict.FAILED, reason),
                probe.nextSendAt)
    }

    private fun recordProbeResult(raw: FriendCheckLogic.Result, nextAt: Long) {
        if (closed) return
        synchronized(lock) {
            results.removeAll { it.wxid == raw.wxid }
            results.add(raw)
            statusText = when (raw.verdict) {
                FriendCheckLogic.Verdict.NORMAL -> "${raw.name}：正常"
                FriendCheckLogic.Verdict.DELETED -> "${raw.name}：已删除"
                FriendCheckLogic.Verdict.SUSPECT -> "${raw.name}：疑删除"
                FriendCheckLogic.Verdict.FAILED -> "${raw.name}：检测失败"
            }
            requestPersistLocked(PERSIST_DELAY_MS)
            publishLocked()
        }
        scheduleNext(if (nextAt > 0L) nextAt else clock())
    }

    private fun completeIfFinishedLocked() {
        if (!running || queue.isNotEmpty() || activeProbe != null) return
        running = false
        statusText = "检测完成"
        requestPersistLocked(0L)
        publishLocked()
    }

    private fun publishLocked() {
        val list = results.toList()
        val summary = FriendCheckLogic.summary(list)
        val snapshot = Snapshot(
                enabled = enabled(),
                running = running,
                preparing = preparing,
                status = statusText,
                total = total,
                checked = list.size,
                deletedCount = summary.deleted,
                suspectCount = summary.suspect,
                failedCount = summary.failed,
                pendingCount = queue.size + (if (activeProbe != null) 1 else 0),
                labeling = labeling,
                deleting = batchDelete != null,
                results = list
        )
        mutableSnapshot.value = snapshot
        onSnapshot(snapshot)
    }

    private fun ensureLoadedLocked(owner: String) {
        if (loadedFor == owner) return
        loadedFor = owner
        persistVersion++
        persistedVersion = persistVersion
        cancelPersistLocked()
        lastPersistWriteNanos = Long.MIN_VALUE
        queue.clear()
        results.clear()
        total = 0
        running = false
        batchDelete = null
        activeProbe = null
        statusText = "等待检测"
        if (owner.isEmpty()) return
        val raw = runCatching { store(owner)?.getString(STATE_KEY, null) }.getOrNull() ?: return
        try {
            val root = JSONObject(raw)
            total = root.optInt("total", 0)
            val savedResults = root.optJSONArray("results")
            if (savedResults != null) {
                for (index in 0 until savedResults.length()) {
                    val item = savedResults.optJSONObject(index) ?: continue
                    val id = item.optString("id").trim()
                    if (id.isEmpty()) continue
                    val verdict = runCatching {
                        FriendCheckLogic.Verdict.valueOf(item.optString("verdict"))
                    }.getOrDefault(FriendCheckLogic.Verdict.FAILED)
                    results.add(FriendCheckLogic.Result(
                            wxid = id,
                            name = item.optString("name").ifBlank { id },
                            verdict = verdict,
                            detail = item.optString("detail"),
                            deleted = item.optBoolean("deleted", false)
                    ))
                }
            }
            val savedQueue = root.optJSONArray("queue")
            if (savedQueue != null) {
                for (index in 0 until savedQueue.length()) {
                    val item = savedQueue.optJSONObject(index) ?: continue
                    val id = item.optString("id").trim()
                    if (id.isEmpty()) continue
                    queue.addLast(QueueItem(id, item.optString("name").ifBlank { id }, item.optInt("attempt", 0)))
                }
            }
            if (total < results.size + queue.size) total = results.size + queue.size
            if (queue.isNotEmpty()) statusText = "检测已暂停，可继续"
        } catch (_: Throwable) {
            queue.clear()
            results.clear()
            total = 0
        }
    }

    private class PersistState(
            val owner: String,
            val version: Long,
            val total: Int,
            val active: QueueItem?,
            val queue: List<QueueItem>,
            val results: List<FriendCheckLogic.Result>
    )

    private fun capturePersistLocked(): PersistState? {
        val owner = loadedFor
        if (owner.isEmpty()) return null
        return PersistState(
                owner = owner,
                version = persistVersion,
                total = total,
                active = activeProbe?.takeIf { it.purpose == Purpose.CHECK }?.item,
                queue = queue.toList(),
                results = results.toList()
        )
    }

    private fun cancelPersistLocked() {
        persistFuture?.cancel(false)
        persistFuture = null
        persistScheduled = false
        persistDeadlineNanos = 0L
    }

    /** 标记状态变化，合并并限频写入后台线程。 */
    private fun requestPersistLocked(delayMillis: Long) {
        if (closed || worker.isShutdown) return
        persistVersion++
        val now = System.nanoTime()
        val floor = if (delayMillis > 0L) lastPersistWriteNanos + PERSIST_MIN_INTERVAL_NANOS else Long.MIN_VALUE
        val deadline = maxOf(now + TimeUnit.MILLISECONDS.toNanos(delayMillis), floor)
        if (persistScheduled && persistDeadlineNanos <= deadline) return
        cancelPersistLocked()
        val waitNanos = (deadline - now).coerceAtLeast(0L)
        val future = runCatching {
            worker.schedule({ flushPendingPersist() }, waitNanos, TimeUnit.NANOSECONDS)
        }.getOrNull()
        if (future != null) {
            persistScheduled = true
            persistDeadlineNanos = deadline
            persistFuture = future
        }
    }

    private fun flushPendingPersist() {
        val state = synchronized(lock) {
            persistFuture = null
            persistScheduled = false
            persistDeadlineNanos = 0L
            if (closed || persistedVersion >= persistVersion) return
            persistedVersion = persistVersion
            lastPersistWriteNanos = System.nanoTime()
            capturePersistLocked()
        } ?: return
        writePersist(state)
    }

    private fun writePersist(state: PersistState) {
        val encoded = runCatching {
            val root = JSONObject()
            root.put("total", state.total)
            val pending = JSONArray()
            fun addItem(item: QueueItem) {
                val row = JSONObject()
                row.put("id", item.wxid)
                row.put("name", item.name)
                row.put("attempt", item.attempt)
                pending.put(row)
            }
            state.active?.let(::addItem)
            state.queue.forEach(::addItem)
            root.put("queue", pending)
            val saved = JSONArray()
            state.results.forEach { result ->
                val row = JSONObject()
                row.put("id", result.wxid)
                row.put("name", result.name)
                row.put("verdict", result.verdict.name)
                row.put("detail", result.detail)
                row.put("deleted", result.deleted)
                saved.put(row)
            }
            root.put("results", saved)
            root.toString()
        }.getOrNull() ?: return
        synchronized(lock) {
            if (state.version != persistedVersion) return
            val prefs = runCatching { store(state.owner) }.getOrNull() ?: return
            try {
                prefs.edit().putString(STATE_KEY, encoded).apply()
            } catch (_: Throwable) {
            }
        }
    }

    private fun clearStoredLocked() {
        val owner = loadedFor
        if (owner.isEmpty()) return
        try {
            store(owner)?.edit()?.remove(STATE_KEY)?.apply()
        } catch (_: Throwable) {
        }
    }

    private companion object {
        const val TIMEOUT_MS = 15_000L
        const val MAX_RETRIES = 2
        const val RETRY_DELAY_MS = 500L
        const val PERSIST_DELAY_MS = 1_000L
        const val PERSIST_MIN_INTERVAL_NANOS = 5_000_000_000L
        const val STATE_KEY = "friend_check_state_v1"
    }
}
