package com.x.feature.qq

import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import com.x.adapt.qq.QqTargets
import com.x.compat.qq.QqAccess
import com.x.compat.qq.QqAccountState
import com.x.compat.qq.QqGrayTip
import com.x.compat.qq.QqProto
import com.x.config.ConfigSource
import com.x.config.XConfig
import com.x.core.Reflect
import com.x.core.XLog
import com.x.diagnostics.FeatureCapability
import com.x.diagnostics.XDiagnostics
import com.x.feature.Feature
import com.x.feature.FeatureContext
import com.x.feature.NoticeRenderer
import io.github.libxposed.api.XposedInterface
import org.json.JSONObject
import java.lang.reflect.Method
import java.util.Collections
import java.util.LinkedHashMap
import java.util.LinkedHashSet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * QQ 防撤回：保留被撤回消息的原文，并按配置补一条提示。
 *
 * 两条通道各管一段：`onMsfPush` 抹掉推送里的撤回指令（在线撤回），
 * `onMsgInfoListUpdate` 把已经被宿主改成灰条的消息还原（离线同步补下来的撤回）。
 */
class QqAntiRecallFeature : Feature {

    override val spec = QqFeatures.ANTI_RECALL

    private lateinit var config: ConfigSource
    private lateinit var loader: ClassLoader
    private var transformInstalled = false

    /** 撤回原文的跨进程存档：宿主重新加载列表时原文缓存已经空了。 */
    private var archive: SharedPreferences? = null

    /** 我们补的提示消息号：成项前还原必须跳过它们，否则会把提示也变成一条重复原文。 */
    private var tips: SharedPreferences? = null
    private val tipIds: MutableSet<Long> = java.util.Collections.synchronizedSet(mutableSetOf())

    private val accountState = QqAccountState {
        CACHE.clear()
        BY_SEQ.clear()
        announced.clear()
    }

    override fun install(context: FeatureContext) {
        config = context.config
        this.loader = context.loader
        archive = try {
            context.dataPreferences(ARCHIVE_NS)
        } catch (throwable: Throwable) {
            XLog.w(TAG, "原文存档不可用，冷启动后只能靠内存还原：${XLog.errorType(throwable)}")
            null
        }
        tips = try {
            context.dataPreferences(TIPS_NS)
        } catch (throwable: Throwable) {
            XLog.w(TAG, "提示消息号存档不可用，重启后提示会被还原成重复原文：" +
                    XLog.errorType(throwable))
            null
        }
        tipIds.clear()
        tipIds.addAll(tips?.getString(TIP_IDS_KEY, "").orEmpty().split(',')
                .mapNotNull { it.trim().toLongOrNull() })
        val loader = context.loader
        var hooked = 0
        if (installListHook(context, loader)) hooked++
        if (installAddHook(context, loader)) hooked++
        if (installBindHook(context, loader)) hooked++
        if (installTransformHook(context, loader)) hooked++
        if (installServiceHook(context, loader)) hooked++
        if (hooked == 0) {
            XLog.w(TAG, "QQ 防撤回未挂上列表或服务回调")
            FeatureCapability.runtimeFailure(ID, "列表或服务回调未挂上", required = true)
        } else {
            FeatureCapability.clearRuntime(ID, "列表或服务回调")
            XLog.d(TAG, "QQ 防撤回已注册 $hooked 个列表、成项或服务入口")
        }
        ensurePushHook(context, loader)
    }

    // ---------------- 推送层 ----------------

    /** 监听 `initService` 完成后接管推送层。 */
    private fun installServiceHook(context: FeatureContext, loader: ClassLoader): Boolean {
        val initService = context.target(QqTargets.INIT_SERVICE) ?: QqAccess.initServiceMethod(loader)
        if (initService == null) {
            XLog.w(TAG, "initService 未命中，使用主动探测接管推送层")
            return false
        }
        return context.hooks.hook(
                initService,
                XposedInterface.Hooker { chain ->
                    val result = chain.proceed()
                    ensurePushHook(context, loader)
                    result
                },
                "$ID.service"
        ) != null
    }

    private fun ensurePushHook(context: FeatureContext, loader: ClassLoader): Boolean {
        if (!context.hooks.isActive) return false
        if (tryInstall(context, loader)) return true
        context.markDeferredInstallation(PUSH_UNAVAILABLE)
        retry(context, loader, 1)
        return false
    }

    @Synchronized
    private fun tryInstall(context: FeatureContext, loader: ClassLoader): Boolean = try {
        onServiceReady(context, loader)
    } catch (throwable: Throwable) {
        XLog.w(TAG, "推送层安装失败：${XLog.errorType(throwable)}")
        false
    }

    private fun retry(context: FeatureContext, loader: ClassLoader, attempt: Int) {
        if (!context.hooks.isActive) return
        if (attempt > MAX_RETRY) {
            XLog.w(TAG, "推送层重试 $MAX_RETRY 次仍未就绪，只能靠列表还原")
            XDiagnostics.recordFeatureIssue(context.diagnostics, ID, PUSH_UNAVAILABLE, required = false)
            return
        }
        if (!retrying.compareAndSet(false, true)) return
        MAIN.postDelayed({
            retrying.set(false)
            if (!tryInstall(context, loader)) retry(context, loader, attempt + 1)
        }, RETRY_DELAY_MS)
    }

    /** 取运行时与内核会话，挂上推送钩子。 */
    private fun onServiceReady(context: FeatureContext, loader: ClassLoader): Boolean {
        if (!context.hooks.isActive) return false
        val app = QqAccess.appRuntime(loader) ?: run {
            XLog.w(TAG, "app runtime 未就绪，稍后重试")
            return false
        }
        val uid = QqAccess.currentUid(loader, app)
        accountState.update(app, uid)
        if (uid.isEmpty()) {
            XLog.w(TAG, "尚未登录，稍后重试")
            return false
        }
        val session = QqAccess.wrapperSession(loader, app) ?: run {
            XLog.w(TAG, "wrapper session 未就绪，稍后重试")
            return false
        }
        val sessionClass = session.javaClass
        if (installed === sessionClass) {
            context.completeDeferredInstallation()
            XDiagnostics.clearInstallIssue(context.diagnostics, ID, PUSH_UNAVAILABLE)
            return true
        }

        val push = context.target(QqTargets.PUSH) ?: QqAccess.pushMethod(loader)
        if (push == null) {
            XLog.w(TAG, "onMsfPush 未命中，推送层装不上")
            return false
        }
        if (!installPushHook(context, loader, push)) return false
        // legacy 通知通道只做兜底，装不上不影响推送层。
        if (!installLegacyNotifyHook(context, loader)) {
            XLog.w(TAG, "legacy 撤回通知通道未装上，仅靠推送层与列表还原")
        }
        if (!installTransformHook(context, loader)) {
            XLog.w(TAG, "成项前还原未命中，冷启动灰条无法在造项之前还原")
        }
        installed = sessionClass
        context.hooks.onRollback { if (installed === sessionClass) installed = null }
        context.completeDeferredInstallation()
        XLog.i(TAG, "推送层已装：onMsfPush")
        return true
    }

    /** 推送钩子：识别撤回坐标、抹掉指令、补提示，需要吞包时不调用原方法。 */
    private fun installPushHook(
            context: FeatureContext,
            loader: ClassLoader,
            method: Method
    ): Boolean = context.hooks.hook(
            method,
            XposedInterface.Hooker { chain ->
                if (!enabled()) {
                    chain.proceed()
                } else {
                    val args = chain.getArgs()
                    val command = args.getOrNull(0) as? String
                    val payload = args.getOrNull(1) as? ByteArray
                    if (command == null || payload == null || !isRecallCommand(command)) {
                        chain.proceed()
                    } else {
                        val account = currentAccount(loader) ?: return@Hooker chain.proceed()
                        handlePush(context, loader, account.app, account.uid, command, payload, chain)
                    }
                }
            },
            "$ID.push"
    ) != null

    /**
     * legacy 撤回通知通道。
     *
     * NT 内核仍保留 `MessageFacadeImpl#handleRevokedNotifyAndNotify`：撤回一旦从这条路进来，
     * 宿主照样会把原文改写成灰条。入参本身就是撤回通知列表，整表清空即可，不必再解析。
     */
    private fun installLegacyNotifyHook(context: FeatureContext, loader: ClassLoader): Boolean {
        val method = QqAccess.revokeNotifyMethod(loader) ?: return false
        return context.hooks.hook(
                method,
                XposedInterface.Hooker { chain ->
                    val list = chain.getArgs().getOrNull(0) as? MutableList<*>
                    if (!enabled() || list.isNullOrEmpty()) {
                        chain.proceed()
                    } else {
                        XLog.i(TAG, "拦下 legacy 撤回通知 ${list.size} 条")
                        list.clear()
                        null
                    }
                },
                "$ID.legacy_notify"
        ) != null
    }

    private fun handlePush(
            context: FeatureContext,
            loader: ClassLoader,
            app: Any?,
            uid: String,
            command: String,
            payload: ByteArray,
            chain: XposedInterface.Chain
    ): Any? {
        val result = try {
            if (command == CMD_INFO_SYNC_PUSH) {
                QqProto.infoSyncPush(payload, uid) { _, _ -> false }
            } else {
                QqProto.msgPush(payload, uid)
            }
        } catch (throwable: Throwable) {
            XLog.w(TAG, "推送解析失败（$command）：${XLog.errorType(throwable)}")
            return chain.proceed()
        }

        if (result.recalls == null && result.recallCandidate) {
            XLog.w(TAG, "撤回指令未解析出内容：command=$command 长度=${payload.size}")
            XLog.sample(TAG) { "撤回包：${QqProto.dumpShape(payload, 6)}" }
        }

        val recalls = result.recalls
        if (recalls.isNullOrEmpty()) return chain.proceed()
        // 自己撤回交给宿主，宿主自己的灰条样式最贴合。
        if (recalls.all { isSelfRecall(uid, it) }) {
            for (recall in recalls) announce(loader, app, uid, recall)
            return chain.proceed()
        }

        XDiagnostics.hit(context.diagnostics, ID)
        XLog.i(TAG, "拦下撤回 ${recalls.size} 条（$command）")
        for (recall in recalls) announce(loader, app, uid, recall)
        // 消息推送只承载撤回指令：只要有撤回就整条吞掉。重编码后交回宿主并不可靠，
        // 宿主仍能从包里认出撤回，实测就是这么把库里记录改成灰条的。
        if (command == CMD_MSG_PUSH) return null
        // 同步包里还混着成员与未读变更，只能把已抹掉撤回的那一份交回宿主。
        if (result.bytes === payload) return null
        val args = chain.getArgs().toMutableList()
        args[1] = result.bytes
        return chain.proceed(args.toTypedArray())
    }

    /** 撤回发起者是不是自己：优先用被撤回消息的发送方向，缺失时再比账号 uid。 */
    private fun isSelfRecall(uid: String, recall: QqProto.Recall): Boolean {
        cachedMessage(recall)?.selfSent?.let { return it }
        if (QqAccess.isSelf(uid, recall.operatorUid)) return true
        return QqAccess.isSelf(uid, recall.senderUid)
    }

    // ---------------- 列表层 ----------------

    /** 列表回调：调用前还原灰条，调用后缓存原文。 */
    private fun installListHook(context: FeatureContext, loader: ClassLoader): Boolean {
        val method = context.target(QqTargets.LIST_UPDATE) ?: QqAccess.listUpdateMethod(loader)
        if (method == null) {
            XLog.w(TAG, "onMsgInfoListUpdate 未命中，只能靠推送层拦截")
            return false
        }
        return context.hooks.hook(
                method,
                XposedInterface.Hooker { chain ->
                    val list = chain.getArgs().getOrNull(0) as? List<*>
                    if (list == null || !enabled()) {
                        chain.proceed()
                    } else {
                        for (record in list) {
                            if (record == null) continue
                            try {
                                repair(loader, record, "update")
                            } catch (throwable: Throwable) {
                                XLog.w(TAG, "还原灰条失败：${throwable.javaClass.simpleName}")
                            }
                        }
                        // 宿主消费完可能把入参列表清掉，缓存在 proceed 之前做。
                        try {
                            cacheAll(loader, list)
                        } catch (throwable: Throwable) {
                            XLog.w(TAG, "缓存原文失败：${throwable.javaClass.simpleName}")
                        }
                        chain.proceed()
                    }
                },
                "$ID.list"
        ) != null
    }

    /**
     * 新消息插入回调：插入前还原灰条并缓存原文。
     *
     * 冷启动进会话时首屏消息是从库里一次性插进来的，走的就是这里；
     * 只挂更新回调的话，重启后永远等不到还原。
     */
    private fun installAddHook(context: FeatureContext, loader: ClassLoader): Boolean {
        val method = context.target(QqTargets.LIST_ADD) ?: QqAccess.listAddMethod(loader)
        if (method == null) {
            XLog.w(TAG, "onMsgInfoListAdd 未命中，重启后只能靠列表更新回调还原")
            return false
        }
        return context.hooks.hook(
                method,
                XposedInterface.Hooker { chain ->
                    val list = chain.getArgs().getOrNull(0) as? List<*>
                    if (list != null && enabled()) {
                        for (record in list) {
                            if (record == null) continue
                            try {
                                repair(loader, record, "add")
                            } catch (throwable: Throwable) {
                                XLog.w(TAG, "还原插入灰条失败：${throwable.javaClass.simpleName}")
                            }
                        }
                        try {
                            cacheAll(loader, list)
                        } catch (throwable: Throwable) {
                            XLog.w(TAG, "缓存新消息失败：${throwable.javaClass.simpleName}")
                        }
                    }
                    chain.proceed()
                },
                "$ID.list_add"
        ) != null
    }

    /**
     * 列表项渲染时缓存原文。
     *
     * 撤回发生时宿主可能已经把消息标成灰条，按 id 与按序号查库都可能取不到，
     * 而渲染时元素已经解析完好，是取原文最稳的一条路。
     */
    private fun installBindHook(context: FeatureContext, loader: ClassLoader): Boolean {
        val method = context.target(QqTargets.CHAT_ITEM_BIND) ?: return false
        return context.hooks.hook(
                method,
                XposedInterface.Hooker { chain ->
                    val result = chain.proceed()
                    if (enabled()) {
                        try {
                            val holder = chain.thisObject
                            if (holder != null) {
                                // 行绑定拿到的是 AIO 消息项，字段都在它包着的消息记录上。
                                val item = Reflect.methodOrNull(
                                        holder.javaClass, QqTargets.BUBBLE_MESSAGE
                                )?.invoke(holder)
                                val record = QqAccess.msgRecord(loader, item)
                                if (record != null) {
                                    remember(loader, record)
                                }
                            }
                        } catch (throwable: Throwable) {
                            XLog.w(TAG, "缓存渲染消息失败：${throwable.javaClass.simpleName}")
                        }
                    }
                    result
                },
                "$ID.bind"
        ) != null
    }

    /** 在宿主生成列表项前还原消息记录。 */
    @Synchronized
    private fun installTransformHook(context: FeatureContext, loader: ClassLoader): Boolean {
        if (transformInstalled) return true
        val methods = QqAccess.transformMethods(loader)
        if (methods.isEmpty()) return false
        var installed = 0
        for ((index, method) in methods.withIndex()) {
            val hook = context.hooks.hook(
                    method,
                    XposedInterface.Hooker { chain ->
                        if (enabled()) {
                            try {
                                when (val target = chain.getArgs().getOrNull(0)) {
                                    is List<*> -> {
                                        repairBeforeTransform(loader, target)
                                    }
                                    null -> Unit
                                    else -> repair(loader, target, "成项")
                                }
                            } catch (throwable: Throwable) {
                                XLog.w(TAG, "成项前还原失败：${throwable.javaClass.simpleName}")
                            }
                        }
                        chain.proceed()
                    },
                    "$ID.transform_$index"
            )
            if (hook != null) installed++
        }
        if (installed > 0) {
            transformInstalled = true
            context.hooks.onRollback { transformInstalled = false }
            XLog.i(TAG, "成项前还原已装：${methods.joinToString(",") { it.name }}")
        }
        return installed > 0
    }

    /** 每批消息按会话和序号还原一条原文。 */
    private fun repairBeforeTransform(loader: ClassLoader, list: List<*>) {
        val done = HashSet<Triple<String, Int, Long>>()
        for (record in list) {
            if (record == null || isTip(QqAccess.msgId(loader, record))) continue
            val key = sequenceKey(loader, record)
            if (key != null && key in done) continue
            if (repair(loader, record, "成项") && key != null) done.add(key)
        }
        dropExtraTips(loader, list)
    }

    private fun sequenceKey(loader: ClassLoader, record: Any): Triple<String, Int, Long>? {
        val peer = QqAccess.peerUid(loader, record)
        val seq = QqAccess.msgSeq(loader, record)
        if (peer.isEmpty() || seq == 0L) return null
        return Triple(peer, QqAccess.chatType(loader, record), seq)
    }

    /** 原文与模块提示均保留时，移除同会话同序号的额外灰条。 */
    private fun dropExtraTips(loader: ClassLoader, list: List<*>) {
        val mine = HashSet<Triple<String, Int, Long>>()
        val originals = HashSet<Triple<String, Int, Long>>()
        for (record in list) {
            if (record == null) continue
            val key = sequenceKey(loader, record) ?: continue
            if (isTip(QqAccess.msgId(loader, record))) mine.add(key)
            else if (!QqAccess.isAnyGrayTip(loader, record) &&
                    !QqAccess.elements(loader, record).isNullOrEmpty()) originals.add(key)
        }
        mine.retainAll(originals)
        if (mine.isEmpty()) return
        val doomed = ArrayList<Any?>()
        for (record in list) {
            if (record == null) continue
            if (isTip(QqAccess.msgId(loader, record))) continue
            if (sequenceKey(loader, record) !in mine) continue
            if (!QqAccess.isAnyGrayTip(loader, record)) continue
            doomed.add(record)
        }
        if (doomed.isEmpty()) return
        try {
            @Suppress("UNCHECKED_CAST")
            (list as MutableList<Any?>).removeAll(doomed)
            XLog.i(TAG, "去掉重复提示 ${doomed.size} 条")
        } catch (throwable: Throwable) {
            XLog.w(TAG, "去掉重复提示失败：${throwable.javaClass.simpleName}")
        }
    }

    private fun cacheAll(loader: ClassLoader, list: List<*>?) {
        if (list.isNullOrEmpty()) return
        for (record in list) {
            if (record == null) continue
            remember(loader, record)
        }
    }

    /** 按当前灰条状态从缓存或存档还原原文。 */
    private fun repair(loader: ClassLoader, record: Any, from: String): Boolean {
        val id = QqAccess.msgId(loader, record)
        val seq = QqAccess.msgSeq(loader, record)
        val peer = QqAccess.peerUid(loader, record)
        if (id == 0L && seq == 0L) return false
        // 提示是我们自己补的，还原它只会多出第二条原文。
        if (isTip(id)) return false
        // 撤回灰条的字段形态不止一种，只认撤回元素会漏掉一部分，这里放宽到任意灰条。
        // 非灰条记录一律不动：宿主没改写类型的记录内容和撤回前一样，
        // 按存档写回去等于把这条正常消息换成同序号的旧原文。
        val revoke = QqAccess.isRevokeGray(loader, record)
        if (!revoke && !QqAccess.isAnyGrayTip(loader, record)) return false
        val live = (if (id != 0L) CACHE[id] else null) ?: BY_SEQ[peer to seq]
        val cached = live ?: reloaded(loader, id, peer, seq)
        if (cached == null) {
            XLog.w(TAG, "灰条无原文：消息号=$id 序号=$seq 来源=$from 会话长度=${peer.length} 撤回元素=$revoke 类型=${QqAccess.msgType(loader, record)}")
            return false
        }
        if (cached.elements.isEmpty()) return false
        // 媒体消息的原文一定是元素快照；只剩正文说明留存时宿主已经把它换成了「[图片]」这类占位，
        // 按它还原只会把图片 / 视频变成一条假文本。
        if (!cached.plainText && !QqAccess.isTextType(cached.type, cached.subType) &&
                QqAccess.isPlainText(cached.elements)) {
            XLog.w(TAG, "存档只有占位文本，跳过还原：消息号 $id，序号 $seq，类型 ${cached.type}/${cached.subType}")
            return false
        }
        val cachedPeer = cached.peer
        val recordPeer = peer
        if (cachedPeer.isNotEmpty() && recordPeer.isNotEmpty() && cachedPeer != recordPeer) {
            XLog.w(TAG, "还原时会话不一致：消息号 $id，存档 $cachedPeer，记录 $recordPeer")
            return false
        }
        if (cached.chatType != QqAccess.chatType(loader, record)) {
            XLog.w(TAG, "还原时聊天类型不一致：消息号 $id，存档 ${cached.chatType}，" +
                    "记录 ${QqAccess.chatType(loader, record)}")
            return false
        }
        val originalElements = QqAccess.elements(loader, record) ?: return false
        val originalType = QqAccess.msgType(loader, record)
        val originalSubType = QqAccess.subMsgType(loader, record)
        val elements = when {
            live == null -> cached.elements
            cached.plainText -> QqAccess.newTextElement(loader, cached.text)?.let { listOf(it) }
            cached.shot != null -> QqAccess.rebuildElements(loader, JSONObject(cached.shot))
            else -> cached.elements
        }
        if (elements.isNullOrEmpty()) return false
        val plain = QqAccess.isPlainText(elements)
        val type = if (plain) QqAccess.TEXT_MSG_TYPE else cached.type
        val subType = if (plain) QqAccess.TEXT_MSG_SUB_TYPE else cached.subType
        val write: () -> Boolean = {
            if (!QqAccess.setElements(loader, record, elements)) false
            else if (QqAccess.setMsgType(loader, record, type, subType)) true
            else {
                QqAccess.setElements(loader, record, originalElements)
                QqAccess.setMsgType(loader, record, originalType, originalSubType)
                false
            }
        }
        if (!write()) {
            XLog.w(TAG, "还原元素失败：消息号=$id 序号=$seq 存档类型=${cached.type}/${cached.subType} 记录类型=$originalType/$originalSubType 元素数=${elements.size}")
            return false
        }
        XLog.i(TAG, "撤回已还原${if (live == null) "（存档）" else ""}：消息号=$id 序号=$seq 来源=$from 还原前=$originalType/$originalSubType " +
                "还原后=${QqAccess.msgType(loader, record)}/${QqAccess.subMsgType(loader, record)} 元素=[${QqAccess.elementKinds(loader, record)}]")
        return true
    }

    /** 缓存未撤回前的原文；正文为空（灰条、空壳记录）不入缓存。 */
    private fun remember(loader: ClassLoader, record: Any) {
        val id = QqAccess.msgId(loader, record)
        val seq = QqAccess.msgSeq(loader, record)
        if (id == 0L && seq == 0L) {
            trace("缓存跳过：id 与序号都是 0，type=${QqAccess.msgType(loader, record)}")
            return
        }
        if (id != 0L && CACHE.containsKey(id)) {
            // 同一消息后续才带上序号时补一条序号索引，撤回包有时只给序号。
            val peer = QqAccess.peerUid(loader, record)
            val existing = CACHE.getValue(id)
            if (peer.isNotEmpty() && seq != 0L && !BY_SEQ.containsKey(peer to seq)) {
                BY_SEQ[peer to seq] = existing
            }
            return
        }
        val elements = QqAccess.elements(loader, record)
        if (elements.isNullOrEmpty()) {
            trace("缓存跳过：元素为空，msgId=$id，type=${QqAccess.msgType(loader, record)}")
            return
        }
        val text = QqAccess.textOfElements(elements)
        // 灰条自身没有正文，收进来会把提示文案覆盖成空；非文本消息照收，还原时仍需要它的元素。
        if (text.isEmpty() && QqAccess.isAnyGrayTip(loader, record)) {
            trace("缓存跳过：正文为空的灰条，msgId=$id")
            return
        }
        // 媒体类型配文本元素只说明宿主已经抹过这条撤回，收到的是「[图片]」这类占位，不是原文。
        if (!QqAccess.isTextType(QqAccess.msgType(loader, record), QqAccess.subMsgType(loader, record)) &&
                QqAccess.isPlainText(elements)) {
            trace("缓存跳过：媒体记录只剩占位文本，msgId=$id")
            return
        }
        val cached = Cached(
                elements,
                QqAccess.msgType(loader, record),
                QqAccess.subMsgType(loader, record),
                text,
                QqAccess.sender(loader, record),
                QqAccess.msgTime(loader, record),
                QqAccess.senderName(loader, record),
                selfFlag(loader, record),
                QqAccess.peerUid(loader, record),
                QqAccess.chatType(loader, record),
                shot = if (QqAccess.isPlainText(elements)) null else snapshot(elements)
        )
        if (id != 0L) CACHE[id] = cached
        if (CACHE_SAMPLES.getAndIncrement() < 12) {
            XLog.i(
                    TAG,
                    "缓存原文：msgId=$id，序号 $seq，会话=${cached.peer}，类型=${cached.chatType}，" +
                            "发送者=${cached.sender}，昵称长度=${cached.name.length}，正文长度=${cached.text.length}"
            )
        }
        // 撤回包的坐标是 msgSeq，按会话 + 序号再留一份，msgId 对不上时还能取到原文。
        val peer = QqAccess.peerUid(loader, record)
        if (peer.isNotEmpty() && seq != 0L) {
            if (BY_SEQ.size > MAX_CACHE) BY_SEQ.clear()
            BY_SEQ[peer to seq] = cached
        }
    }

    // ---------------- 原文存档 ----------------

    /**
     * 撤回发生时把原文存进模块自己的配置。
     *
     * 文本存正文，其余存元素快照，进程重建后按快照拼回元素。
     */
    private fun stash(loader: ClassLoader, cached: Cached, id: Long, seq: Long, uid: String) {
        // 媒体消息的原文一定是元素；只剩占位文本说明这条已经被宿主抹过，存下来也还原不出内容。
        if (!cached.plainText && cached.shot == null &&
                !QqAccess.isTextType(cached.type, cached.subType) && QqAccess.isPlainText(cached.elements)) {
            XLog.w(TAG, "跳过占位存档：消息号 $id，序号 $seq，类型 ${cached.type}/${cached.subType}")
            return
        }
        val plain = cached.plainText
        val shot = if (plain) {
            null
        } else {
            cached.shot ?: snapshot(cached.elements)
        }
        if (!plain && shot == null) {
            XLog.w(TAG, "媒体原文存档失败：消息号=$id 序号=$seq 元素数=${cached.elements.size}")
            return
        }
        stash(id, cached.peer, cached.chatType, cached.type, cached.subType,
                if (plain) cached.text else "", shot,
                cached.sender, cached.name, cached.time, seq, uid)
    }

    /** 有界的完整元素快照。 */
    private fun snapshot(elements: List<Any?>): String? = try {
        QqAccess.snapshotElements(elements)?.takeUnless { QqAccess.snapshotPartial(it) }
                ?.toString()?.takeIf { it.length <= MAX_SNAPSHOT }
    } catch (error: Exception) {
        XLog.w(TAG, "元素快照失败：${XLog.errorType(error)}")
        null
    }

    private fun stash(
            id: Long,
            peer: String,
            chatType: Int,
            type: Int,
            subType: Int,
            text: String,
            shot: String?,
            sender: String,
            name: String,
            time: Long,
            seq: Long,
            uid: String
    ) {
        val store = archive ?: return
        if (uid.isEmpty()) return
        if (id == 0L && seq == 0L) return
        if (text.isEmpty() && shot.isNullOrEmpty()) return
        // 撤回包的消息号与库里的消息号不是同一个值，只能用会话 + 序号做键。
        val key = if (seq != 0L && peer.isNotEmpty()) {
            seqArchiveKey(uid, peer, seq)
        } else {
            archiveKey(uid, id)
        }
        val previous = store.getString(key, null)
        if (previous != null) {
            val usable = runCatching {
                val old = JSONObject(previous)
                val oldShot = old.optString("e")
                if (oldShot.isNotEmpty()) !QqAccess.snapshotPartial(JSONObject(oldShot))
                else QqAccess.isTextType(old.optInt("y"), old.optInt("z")) && old.optString("x").isNotEmpty()
            }.getOrDefault(false)
            if (usable) return
        }
        if (store.all.size >= MAX_ARCHIVE) prune(store)
        try {
            val json = JSONObject()
            json.put("p", peer)
            json.put("c", chatType)
            json.put("y", type)
            json.put("z", subType)
            json.put("x", text)
            if (!shot.isNullOrEmpty()) json.put("e", shot)
            json.put("s", sender)
            json.put("n", name)
            json.put("t", time)
            json.put("q", seq)
            if (!store.edit().putString(key, json.toString()).commit()) {
                XLog.w(TAG, "原文存档写入失败：消息号 $id，序号 $seq")
                return
            }
            XLog.i(TAG, "存档原文：消息号=$id 正文长度=${text.length} 元素快照=${!shot.isNullOrEmpty()} 序号=$seq")
        } catch (error: Exception) {
            XLog.w(TAG, "原文存档写入异常：${XLog.errorType(error)}")
        }
    }

    /** 从存档重建原文：有正文按文本重建，非文本按元素快照重建。 */
    private fun reloaded(loader: ClassLoader, id: Long, peer: String, seq: Long): Cached? {
        val store = archive ?: return null
        val uid = QqAccess.currentUid(loader, QqAccess.appRuntime(loader))
        if (uid.isEmpty()) return null
        var raw = if (uid.isNotEmpty() && seq != 0L && peer.isNotEmpty()) {
            store.getString(seqArchiveKey(uid, peer, seq), null)
        } else {
            null
        }
        if (raw == null && uid.isNotEmpty() && id != 0L) {
            raw = store.getString(archiveKey(uid, id), null)
        }
        // 当前账号内按唯一序号存档补查。
        if (raw == null) {
            raw = try {
                store.all.entries.filter { entry ->
                    if (!entry.key.startsWith("$uid:")) return@filter false
                    val value = entry.value as? String ?: return@filter false
                    val bySeq = seq != 0L && entry.key.endsWith(":s$seq")
                    if (!bySeq && (id == 0L || !entry.key.endsWith(":$id"))) {
                        return@filter false
                    }
                    if (!bySeq) return@filter true
                    val stored = JSONObject(value).optString("p")
                    peer.isEmpty() || (stored.isNotEmpty() && stored == peer)
                }.singleOrNull()?.value as? String
            } catch (_: Throwable) {
                null
            }
        }
        if (raw == null) return null
        return try {
            val json = JSONObject(raw)
            val text = json.optString("x")
            val shot = json.optString("e")
            if (shot.isEmpty() && !QqAccess.isTextType(json.optInt("y", 1), json.optInt("z"))) return null
            val rebuilt = if (shot.isEmpty()) null else QqAccess.rebuildElements(loader, JSONObject(shot))
            val elements: List<Any?>? = when {
                rebuilt != null -> rebuilt
                shot.isNotEmpty() -> null
                else -> text.takeIf { it.isNotEmpty() }
                        ?.let { QqAccess.newTextElement(loader, it) }
                        ?.let { listOf(it) }
            }
            if (elements.isNullOrEmpty()) {
                if (shot.isNotEmpty()) trace("快照重建失败：消息号 $id，快照长度 ${shot.length}")
                return null
            }
            // 文本元素只能配文本类型：按图片、语音的类型交给宿主，它会去取对应元素并拿到空引用。
            val plain = rebuilt == null
            Cached(
                    elements,
                    if (plain) QqAccess.TEXT_MSG_TYPE else json.optInt("y", 1),
                    if (plain) QqAccess.TEXT_MSG_SUB_TYPE else json.optInt("z"),
                    text,
                    json.optString("s"),
                    json.optLong("t"),
                    json.optString("n"),
                    null,
                    json.optString("p"),
                    json.optInt("c", 1),
                    shot = shot.takeIf { it.isNotEmpty() }
            )
        } catch (_: Throwable) {
            null
        }
    }

    /** 存档满了先扔掉时间最早的一批，避免配置无限增长。 */
    private fun prune(store: SharedPreferences) {
        val snapshot = try {
            store.all.mapNotNull { (key, value) ->
                val time = try {
                    JSONObject(value as String).optLong("t")
                } catch (_: Throwable) {
                    0L
                }
                key to time
            }
        } catch (_: Throwable) {
            return
        }
        if (snapshot.isEmpty()) return
        try {
            val editor = store.edit()
            snapshot.sortedBy { it.second }.take(snapshot.size / 3 + 1)
                    .forEach { editor.remove(it.first) }
            editor.apply()
        } catch (_: Throwable) {
            // 清理失败只影响上限，不影响本次写入。
        }
    }

    /** 记下自己补的提示消息号，重启后仍能认出它们是提示而不是被撤回的消息。 */
    private fun noteTip(id: Long) {
        if (id == 0L) return
        if (!tipIds.add(id)) return
        val store = tips ?: return
        // 只留最近一批，避免配置无限增长。
        val keep = tipIds.toList().takeLast(MAX_TIPS)
        store.edit().putString(TIP_IDS_KEY, keep.joinToString(",")).apply()
    }

    private fun isTip(id: Long): Boolean = id != 0L && tipIds.contains(id)

    private fun archiveKey(uid: String, id: Long): String = "$uid:$id"

    /** 群消息在库里没有消息号，只能按会话与序号建档。 */
    private fun seqArchiveKey(uid: String, peer: String, seq: Long): String =
            "$uid:p${peer.hashCode()}:s$seq"

    /** 这条消息是自己发的还是收到的；uin 能对上就以 uin 为准，取不到再看发送方向。 */
    private fun selfFlag(loader: ClassLoader, record: Any): Boolean? {
        val senderUin = QqAccess.senderUin(loader, record)
        val mine = QqAccess.currentUin(loader, QqAccess.appRuntime(loader))
        if (mine.isNotEmpty() && senderUin.isNotEmpty()) return senderUin == mine
        return when (QqAccess.sendType(loader, record)) {
            1 -> true
            2 -> false
            else -> null
        }
    }

    /** 缓存未命中原因的采样日志，避免每条消息都打。 */
    private fun trace(message: String) {
        if (CK_SAMPLES.getAndIncrement() >= SAMPLE_LIMIT) return
        XLog.i(TAG, message)
    }

    // ---------------- 提示 ----------------

    /** 按配置插入撤回提示；自己撤回只留宿主原生灰条，别人撤回看提示开关。 */
    private fun announce(loader: ClassLoader, app: Any?, uid: String, recall: QqProto.Recall) {
        val account = currentAccount(loader) ?: return
        if (account.app !== app || account.uid != uid) return
        val self = isSelfRecall(uid, recall)
        val cached = cachedMessage(recall)
        XLog.i(TAG, "撤回命中：消息号 ${recall.msgId}，序号 ${recall.msgSeq}，" +
                "缓存=${cached != null}，缓存条数=${CACHE.size}")
        // 提示可能被关掉，原文也得趁元素还在内存里存一份。
        if (cached != null) {
            stash(loader, cached, recall.msgId,
                    recall.msgSeq.takeIf { it != 0L } ?: recall.senderMsgSeq, uid)
        }
        if (self && cached != null) return
        // 会话坐标以缓存为准：群撤回包里可能是成员 uid，照它插会造出多余会话。
        val peer = cached?.peer?.takeIf { it.isNotEmpty() } ?: recall.peerId
        if (peer.isEmpty()) {
            XLog.w(TAG, "撤回提示跳过：没有会话坐标，序号 ${recall.msgSeq}")
            return
        }
        val chatType = cached?.chatType?.takeIf { it == 1 || it == 2 }
                ?: if (recall.group) 2 else 1
        // 推送拦截与列表还原都会走到这里，去重键统一用序号：
        // 群撤回包不带消息 id，只有序号在两条路径上始终一致。
        val lookupSeq = recall.msgSeq.takeIf { it != 0L } ?: recall.senderMsgSeq
        val key = peer to (lookupSeq.takeIf { it != 0L } ?: recall.msgId)
        if (key.second == 0L) return
        if (announced.size > MAX_ANNOUNCED) announced.clear()
        if (!announced.add(key)) return
        if (peer != recall.peerId) {
            XLog.i(TAG, "撤回会话以缓存为准：包内：${recall.peerId}，实际：$peer，类型：$chatType")
        }
        NOTICE_WORK.execute {
            if (currentAccount(loader) !== account) return@execute
            val record = QqAccess.findMessage(
                    loader, app, peer, chatType, recall.msgId, lookupSeq
            )
            // 库里这条已经被换成本地撤回提示，说明宿主自己走完了撤回流程、提示由它给出：
            // 这里只把原文补回消息库，不再插第二条，否则同一次撤回会看到两行提示。
            if (record != null && QqAccess.isRevokedRecord(loader, record)) {
                XLog.i(TAG, "库里已是撤回提示，跳过补提示：消息号 ${recall.msgId}")
                return@execute
            }
            if (record == null) {
                XLog.w(TAG, "撤回原文未查到：消息号 ${recall.msgId}，序号 $lookupSeq，" +
                        "会话 $peer，类型 $chatType")
            } else {
                trace("撤回原文：消息号 ${recall.msgId}，" +
                        "类型=${QqAccess.msgType(loader, record)}/${QqAccess.subMsgType(loader, record)}，" +
                        "元素=${QqAccess.elements(loader, record)?.size ?: 0}")
            }
            val text = cached?.text?.takeIf { it.isNotEmpty() }
                    ?: QqAccess.textOfElements(QqAccess.elements(loader, record) ?: emptyList())
            val time = cached?.time?.takeIf { it > 0L } ?: QqAccess.msgTime(loader, record)
            val sender = QqAccess.sender(loader, record)
                    .ifEmpty { cached?.sender.orEmpty() }
                    .ifEmpty { recall.senderUid }
                    .ifEmpty { recall.operatorUid }
            val name = QqAccess.senderName(loader, record)
                    .ifEmpty { cached?.name.orEmpty() }
                    .ifEmpty { QqAccess.senderUin(loader, record) }
                    .ifEmpty { nameOfSender(sender) }
                    .ifEmpty { if (chatType == 2) "" else nameOfPeer(peer) }
            if (name.isEmpty()) {
                XLog.w(TAG, "撤回提示缺昵称：会话 $peer，发送者 $sender，" +
                        "operator=${recall.operatorUid}，命中缓存=${cached != null}")
            }
            // 缓存没覆盖到时用库里的原文补一份存档，供进程重建后还原。
            if (cached == null) {
                val elements = QqAccess.elements(loader, record)
                val textOnly = QqAccess.isPlainText(elements)
                val plain = textOnly && QqAccess.isTextType(
                        QqAccess.msgType(loader, record), QqAccess.subMsgType(loader, record))
                val shot = if (textOnly || elements == null) null else snapshot(elements)
                if ((plain && text.isNotEmpty()) || shot != null) {
                    stash(recall.msgId, peer, chatType, QqAccess.msgType(loader, record),
                            QqAccess.subMsgType(loader, record), if (plain) text else "", shot, sender, name, time,
                            lookupSeq, uid)
                }
            }
            if (self || !noticeEnabled()) {
                announced.remove(key)
                return@execute
            }
            if (currentAccount(loader) === account) {
                emit(loader, app, recall, peer, chatType, text, time, key, name, account)
            }
        }
    }

    /** 同一发送者的其它消息里通常留着昵称，缺名字时借来用。 */
    private fun nameOfSender(sender: String): String {
        if (sender.isEmpty()) return ""
        synchronized(CACHE) {
            for (cached in CACHE.values) {
                if (cached.sender == sender && cached.name.isNotEmpty()) return cached.name
            }
        }
        return ""
    }

    /** 单聊里会话名就是对方昵称，同会话的其它消息也带着这个名字。 */
    private fun nameOfPeer(peerId: String): String {
        if (peerId.isEmpty()) return ""
        synchronized(BY_SEQ) {
            for ((key, cached) in BY_SEQ) {
                if (key.first == peerId && cached.name.isNotEmpty()) return cached.name
            }
        }
        return ""
    }

    /** 原文缓存有两条索引：消息 id 与「会话 + 序号」。 */
    private fun cachedMessage(recall: QqProto.Recall): Cached? {
        val type = if (recall.group) 2 else 1
        if (recall.msgId != 0L) CACHE[recall.msgId]?.takeIf {
            it.peer == recall.peerId && it.chatType == type
        }?.let { return it }
        for (seq in longArrayOf(recall.msgSeq, recall.senderMsgSeq)) {
            if (seq == 0L) continue
            BY_SEQ[recall.peerId to seq]?.takeIf { it.chatType == type }?.let { return it }
            // 群撤回的独立包只带成员 uid 与序号，按「发送者 + 序号」认回真正的会话。
            if (recall.peerId.isEmpty()) continue
            synchronized(BY_SEQ) {
                BY_SEQ.entries.filter { (key, cached) ->
                    key.second == seq && cached.sender == recall.peerId && cached.chatType == type
                }.singleOrNull()?.let { return it.value }
            }
        }
        return null
    }

    /** 渲染提示文案并投给宿主。 */
    private fun emit(
            loader: ClassLoader,
            app: Any?,
            recall: QqProto.Recall,
            peer: String,
            chatType: Int,
            content: String,
            sendTimeValue: Long,
            key: Pair<String, Long>,
            name: String,
            account: QqAccountState.Session
    ) {
        val recallTime = System.currentTimeMillis() / 1000L
        val sendTime = if (sendTimeValue > 0L) sendTimeValue else recallTime
        val displayName = name.ifEmpty { OTHERS }
        if (name.isEmpty()) {
            XLog.w(TAG, "撤回提示缺昵称：会话：$peer 类型：$chatType 包内：${recall.peerId} 群：${recall.group}")
        }
        val text = NoticeRenderer.render(
                config.getString(XConfig.KEY_ANTI_REVOKE_NOTICE_TEXT,
                        XConfig.DEFAULT_ANTI_REVOKE_NOTICE_TEXT),
                displayName,
                content,
                sendTime,
                recallTime,
                config.getString(XConfig.KEY_ANTI_REVOKE_TIME_FORMAT,
                        XConfig.DEFAULT_ANTI_REVOKE_TIME_FORMAT)
        ).trimEnd(':', '：', ' ')
        if (text.isEmpty()) {
            announced.remove(key)
            return
        }
        val sender = recall.senderUid.ifEmpty { recall.operatorUid }
        val json = jsonOf(text, name, sender)
        if (json.isEmpty()) {
            announced.remove(key)
            return
        }
        XLog.i(TAG, "撤回提示：会话=$peer 序号=${recall.msgSeq} 昵称长度=${displayName.length} 正文长度=${content.length} 文案长度=${text.length}")
        XLog.sample(TAG) { "撤回提示：昵称=$displayName，正文=$content，文案=$text" }
        val seq = recall.msgSeq.takeIf { it != 0L } ?: recall.senderMsgSeq
        MAIN.post {
            if (currentAccount(loader) !== account) return@post
            if (!enabled() || !noticeEnabled()) {
                announced.remove(key)
                return@post
            }
            val settled = AtomicBoolean(false)
            val timeout = Runnable {
                if (settled.compareAndSet(false, true)) {
                    XLog.w(TAG, "撤回提示未确认：宿主回调超时，会话 $peer，序号 $seq")
                }
            }
            MAIN.postDelayed(timeout, NOTICE_TIMEOUT_MS)
            val onResult: (Int, Long) -> Unit = { code, msgId ->
                settled.set(true)
                MAIN.removeCallbacks(timeout)
                XLog.i(TAG, "撤回提示回调：返回码 $code，消息号 $msgId，会话 $peer，序号 $seq")
                if (code == 0) noteTip(msgId)
                if (currentAccount(loader) === account && code != 0) announced.remove(key)
            }
            var ok = QqAccess.addJsonGrayTip(loader, app, peer, chatType, json, text, onResult)
            if (!ok) {
                // 内核通道取不到方法时退回界面层通道，至少保证提示能显示。
                ok = QqAccess.addLocalGrayTip(loader, app, peer, chatType, seq, text, onResult)
            }
            if (!ok) {
                // 两条灰条通道都不可用时退回本地消息：它进消息库，重启后提示仍在。
                ok = QqAccess.insertLocalText(loader, app, peer, chatType, text)
            }
            if (!ok) {
                settled.set(true)
                MAIN.removeCallbacks(timeout)
                announced.remove(key)
            }
            XLog.i(TAG, "撤回提示${if (ok) "等待回调" else "提交失败"}：会话 $peer，" +
                    "类型=$chatType，序号 $seq，文案长度=${text.length}")
        }
    }

    /**
     * 把文案拆成灰条内容：开头就是昵称时把它渲染成可点击的用户，其余部分是普通文本。
     * 昵称对不上或 uid 不是会话内有效写法时整条按文本插入，保证提示一定能显示。
     */
    private fun jsonOf(text: String, name: String, uid: String): String {
        val builder = QqGrayTip.Builder()
        if (name.isNotEmpty() && QqGrayTip.clickable(uid) && text.startsWith(name)) {
            builder.user(uid, name).text(text.removePrefix(name))
        } else {
            builder.text(text)
        }
        return builder.build()
    }

    // ---------------- 配置与工具 ----------------

    private fun enabled(): Boolean =
            config.getBoolean(XConfig.KEY_ENABLED, XConfig.DEFAULT_ENABLED) &&
                    config.getBoolean(XConfig.KEY_ANTI_REVOKE, XConfig.DEFAULT_ANTI_REVOKE) &&
                    currentAccount(loader) != null

    private fun currentAccount(loader: ClassLoader): QqAccountState.Session? {
        val app = QqAccess.appRuntime(loader)
        return accountState.update(app, QqAccess.currentUid(loader, app))
    }

    private fun noticeEnabled(): Boolean =
            config.getBoolean(XConfig.KEY_ANTI_REVOKE_NOTICE, XConfig.DEFAULT_ANTI_REVOKE_NOTICE)

    private fun isRecallCommand(command: String): Boolean =
            command == CMD_MSG_PUSH || command == CMD_INFO_SYNC_PUSH

    private class Cached(
            val elements: List<Any?>,
            val type: Int,
            val subType: Int,
            val text: String,
            val sender: String,
            val time: Long,
            val name: String,
            val selfSent: Boolean?,
            /** 这条消息真正的会话坐标：群消息是群号，单聊是对方 uid。 */
            val peer: String,
            /** 会话类型：1 单聊，2 群聊。 */
            val chatType: Int,
            val shot: String? = null,
            val plainText: Boolean = shot == null && QqAccess.isTextType(type, subType) &&
                    QqAccess.isPlainText(elements)
    )

    companion object {
        private const val ID = "qq_anti_recall"
        private const val TAG = "X/QqAntiRecall"

        /** 原文存档的配置文件名，与功能配置分开，避免混进设置项。 */
        private const val ARCHIVE_NS = "x_qq_recall_archive"

        /** 自己补的提示消息号存档。 */
        private const val TIPS_NS = "x_qq_recall_tips"
        private const val TIP_IDS_KEY = "ids"
        private const val MAX_TIPS = 200

        private const val CMD_MSG_PUSH = "trpc.msg.olpush.OlPushService.MsgPush"
        private const val CMD_INFO_SYNC_PUSH = "trpc.msg.register_proxy.RegisterProxy.InfoSyncPush"

        private const val OTHERS = "对方"
        private const val THREAD_NAME = "x-qq-recall"
        private const val RETRY_DELAY_MS = 1000L
        private const val MAX_RETRY = 5
        internal const val PUSH_UNAVAILABLE = "在线撤回通道未安装，只能还原列表中已缓存的消息"
        private const val MAX_ANNOUNCED = 4000
        private const val MAX_CACHE = 2000
        private const val MAX_ARCHIVE = 500
        private const val MAX_SNAPSHOT = 64 * 1024
        private const val NOTICE_TIMEOUT_MS = 8000L
        private const val SAMPLE_LIMIT = 3

        private val MAIN = Handler(Looper.getMainLooper())

        /** 查库与补文案串行执行：撤回集中时不会一次开出一堆线程。 */
        private val NOTICE_WORK = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, THREAD_NAME).apply { isDaemon = true }
        }

        private val CACHE: MutableMap<Long, Cached> = Collections.synchronizedMap(
                object : LinkedHashMap<Long, Cached>() {
                    override fun removeEldestEntry(
                            eldest: MutableMap.MutableEntry<Long, Cached>?
                    ): Boolean = size > MAX_CACHE
                }
        )

        /** 会话 + 序号到原文字段的索引，撤回包的 msgId 对不上消息时用它兜底。 */
        private val BY_SEQ: MutableMap<Pair<String, Long>, Cached> =
                Collections.synchronizedMap(HashMap<Pair<String, Long>, Cached>())

        private val announced: MutableSet<Pair<String, Long>> =
                Collections.synchronizedSet(LinkedHashSet<Pair<String, Long>>())

        /** 原文缓存写入采样，用来确认哪条通道真正在补缓存。 */
        private val CACHE_SAMPLES = AtomicInteger()

        private val CK_SAMPLES = AtomicInteger()

        @Volatile
        private var installed: Class<*>? = null

        private val retrying = AtomicBoolean(false)
    }
}
