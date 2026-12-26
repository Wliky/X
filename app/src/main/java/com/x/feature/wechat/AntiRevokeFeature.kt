package com.x.feature.wechat

import android.os.Handler
import android.os.Looper
import com.x.config.ConfigSource
import com.x.config.XConfig
import com.x.core.MethodDescriptor
import com.x.core.Reflect
import com.x.core.XLog
import com.x.diagnostics.FeatureCapability
import com.x.diagnostics.XDiagnostics
import com.x.feature.Feature
import com.x.feature.FeatureContext
import com.x.feature.FeatureRegistry
import com.x.feature.FeatureSpec
import com.x.feature.NoticeRenderer
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.regex.Pattern

private const val TAG = "X/AntiRevoke"
private const val DEDUPE_CAPACITY = 200
private const val CACHE_CAPACITY = 2000
private const val DIGEST_ISSUE = "消息摘要能力不可用："

/** 防撤回：拦截撤回事件，并按配置插入一条只在本机可见的系统提示。 */
class AntiRevokeFeature : Feature {

    /** 功能元数据。 */
    override val spec: FeatureSpec = FeatureRegistry.find("anti_revoke")!!

    private val handled = object : LinkedHashMap<Long, Boolean>() {
        override fun removeEldestEntry(eldest: Map.Entry<Long, Boolean>): Boolean =
                size > DEDUPE_CAPACITY
    }

    /** 消息缓存：撤回回调触发时原消息可能已标删除，列表绑定时先存一份。 */
    private val cache = object : LinkedHashMap<String, ChatBinding.MessageInfo>() {
        override fun removeEldestEntry(eldest: Map.Entry<String, ChatBinding.MessageInfo>): Boolean =
                size > CACHE_CAPACITY
    }

    @Volatile
    private var chatAdapter: Any? = null

    private val pendingNative = java.util.concurrent.atomic.AtomicReference<PendingNotice?>()

    /** 安装撤回拦截、消息缓存、自撤回改写与会话摘要钩子。 */
    override fun install(context: FeatureContext) {
        val method = context.target("revoke_entry")
        if (method == null) {
            XLog.w(TAG, "撤回入口未解析，防撤回不可用")
            FeatureCapability.runtimeFailure(spec.id, "撤回入口未解析", required = true)
            return
        }
        if (!RevokeEntrySignature.matches(method)) {
            XLog.w(TAG, "撤回入口签名不符，跳过防撤回：${MethodDescriptor.describe(method)}")
            FeatureCapability.runtimeFailure(spec.id, "撤回入口签名不符", required = true)
            return
        }
        val inserter = context.target("system_notice_insert")
                ?.takeIf { SystemNoticeSignature.matches(it) }
                ?.let { SystemNoticeInserter(it) }
        if (inserter == null) {
            XLog.w(TAG, "撤回提示入口未解析，提示回退本地构造写入")
        }
        val writeApi = HostWriteApi(context)
        val displayName = context.target("display_name")
        val sysCmd = context.target("revoke_syscmd")
        val digestTarget = context.target("message_digest")
        val digest = digestTarget?.takeIf {
            MessageDigestSignature.matches(it, context.target("message_identity")?.returnType)
        }
        val config = context.config
        val diagnostics = context.diagnostics
        val id = spec.id
        val binding = ChatMenuHost.binding

        context.hooks.hook(
                method,
                XposedInterface.Hooker { chain ->
                    if (!FeatureSwitch.on(
                                    config,
                                    XConfig.KEY_ANTI_REVOKE,
                                    XConfig.DEFAULT_ANTI_REVOKE
                            )) {
                        chain.proceed()
                    } else {
                        val args = chain.getArgs()
                        val talker = args.getOrNull(0) as? String ?: ""
                        val svrId = (args.getOrNull(1) as? Number)?.toLong() ?: 0L
                        if (talker.isEmpty() || svrId == 0L) {
                            chain.proceed()
                        } else {
                            val event = RevokeEvent.read(args)
                            val resolved = resolveRecalled(writeApi, binding, talker, svrId, event)
                            val self = event.self || resolved?.isSend == 1
                            val eventId = if (event.originSvrId > 0L) event.originSvrId else svrId
                            try {
                                if (mark(eventId)) {
                                    XDiagnostics.hit(diagnostics, id)
                                    XLog.i(
                                            TAG,
                                            "拦截撤回: 会话 $talker svrId=$svrId " +
                                                    "originSvrId=${event.originSvrId} " +
                                                    "from=${event.from} self=$self " +
                                                    "提示长度=${event.nativeNotice.length}"
                                    )
                                    if (self || config.getBoolean(
                                                    XConfig.KEY_ANTI_REVOKE_NOTICE,
                                                    XConfig.DEFAULT_ANTI_REVOKE_NOTICE)) {
                                        insertNotice(
                                                writeApi, inserter, sysCmd != null,
                                                config, talker, svrId, event, resolved, self
                                        )
                                    }
                                }
                            } catch (t: Throwable) {
                                XLog.e(TAG, "插入撤回提示异常", t)
                            }
                            null
                        }
                    }
                },
                "x.anti_revoke.block"
        )

        // 自己撤回时原生会在消费入口里改写原行；等整个 syscmd 跑完再替换提示文案，
        // 「仅显示自定义」才不会出现原生 + 自定义两条。
        if (sysCmd != null) {
            context.hooks.optionalHook(
                    sysCmd,
                    XposedInterface.Hooker { chain ->
                        val talker = chain.getArgs().getOrNull(0) as? String
                        val result = try {
                            chain.proceed()
                        } catch (t: Throwable) {
                            pendingNative.set(null)
                            throw t
                        }
                        try {
                            applyPendingNativeNotice(writeApi, inserter, talker)
                        } catch (t: Throwable) {
                            XLog.e(TAG, "替换原生撤回提示失败", t)
                        }
                        result
                    },
                    "x.anti_revoke.native_notice"
            )
        } else {
            XLog.w(TAG, "撤回 syscmd 入口未解析，关闭原生提示时可能仍会出现原生提示")
        }

        val bind = context.target("chat_bind")
        if (bind != null) {
            context.hooks.optionalHook(
                    bind,
                    XposedInterface.Hooker { chain ->
                        try {
                            if (config.getBoolean(
                                            XConfig.KEY_ANTI_REVOKE,
                                            XConfig.DEFAULT_ANTI_REVOKE)) {
                                rememberMessage(binding, chain)
                            }
                        } catch (_: Throwable) {
                        }
                        chain.proceed()
                    },
                    "x.anti_revoke.cache"
            )
        }

        // 群聊摘要按「wxid:正文」切首个冒号取发送者，系统提示正文里的时间冒号会被切坏；
        // 系统提示直接把原文当摘要、发送者置空，聊天列表与聊天页显示一致。
        var digestInstalled = false
        if (digest != null) {
            val digestHook = context.hooks.optionalHook(
                    digest,
                    XposedInterface.Hooker { chain ->
                        val args = chain.getArgs()
                        val info = try {
                            binding.read(args.getOrNull(0))
                        } catch (_: Throwable) {
                            null
                        }
                        // 只有我们自己插入的群系统提示要接管摘要，其余消息原样返回。
                        if (!FeatureSwitch.on(
                                        config,
                                        XConfig.KEY_ANTI_REVOKE,
                                        XConfig.DEFAULT_ANTI_REVOKE) ||
                                !isGroupSystemNotice(info)) {
                            chain.proceed()
                        } else {
                            val notice = info!!.content.orEmpty()
                            val result = chain.proceed()
                            setPointerValue(args.getOrNull(1), notice)
                            setPointerValue(args.getOrNull(2), "")
                            XLog.i(
                                    TAG,
                                    "摘要直取原文: type=${info.type} " +
                                            "内容长度=${notice.length}"
                            )
                            if (notice.isEmpty()) result else notice
                        }
                    },
                    "x.anti_revoke.digest"
            )
            digestInstalled = digestHook != null
            if (digestInstalled) XDiagnostics.clearFeatureIssue(diagnostics, id, DIGEST_ISSUE)
        } else {
            val reason = DIGEST_ISSUE + if (digestTarget == null) "目标未解析" else "参数签名不符"
            XDiagnostics.recordFeatureIssue(diagnostics, id, reason, required = false)
            XLog.w(TAG, "$reason，群聊提示在会话列表可能显示为「微信用户」")
        }

        FeatureCapability.clearRuntime(spec.id, "撤回入口")
        XLog.i(
                TAG,
                "防撤回已安装: ${MethodDescriptor.describe(method)} 提示=${inserter != null} " +
                        "查原文=${if (writeApi.available()) "就绪" else "降级"} " +
                        "取名=${displayName != null} syscmd=${sysCmd != null} 摘要=$digestInstalled"
        )
    }

    /** 是否已处理过该撤回事件。 */
    private fun mark(id: Long): Boolean = synchronized(handled) {
        if (id <= 0L || handled.containsKey(id)) {
            false
        } else {
            handled[id] = true
            true
        }
    }

    private fun rememberMessage(binding: ChatBinding, chain: XposedInterface.Chain) {
        val args = chain.getArgs()
        val position = Reflect.intOf(args.getOrNull(1)) ?: return
        val adapter = chain.getThisObject() ?: return
        chatAdapter = adapter
        val message = binding.messageAt(adapter, position) ?: return
        val info = binding.read(message) ?: return
        // 撤回后宿主会把原行改写成提示行，不能让它覆盖撤回前的快照。
        if (info.msgSvrId == 0L || isRecallNotice(info)) return
        synchronized(cache) { cache[cacheKey(info.talker ?: "", info.msgSvrId)] = info }
    }

    private fun cachedMessage(talker: String, svrId: Long): ChatBinding.MessageInfo? =
            synchronized(cache) { cache[cacheKey(talker, svrId)] }

    /**
     * 撤回入口带的编号不一定是原消息 id：自己的撤回与媒体撤回常带新生成的 sysmsg id。
     * 先解析载荷里的 msgid，再按 msgid/newmsgid/svrId 依次找，并排除已改写成的提示行。
     */
    private fun resolveRecalled(
            writeApi: HostWriteApi,
            binding: ChatBinding,
            talker: String,
            svrId: Long,
            event: RevokeEvent
    ): ChatBinding.MessageInfo? {
        for (id in longArrayOf(event.originSvrId, svrId, event.newMsgId)) {
            if (id <= 0L) continue
            val raw = writeApi.byIdentity(talker, id)
            var info = binding.read(raw)
            if (info == null) info = cachedMessage(talker, id)
            val mutatedSelf = event.self && id == event.originSvrId &&
                    isSelfRecallRow(info) && hasUsableContent(info)
            if (isValidMessage(info) && (!isRecallNotice(info) || mutatedSelf)) {
                XLog.i(TAG, "撤回原消息：id=$id 来源=${if (raw == null) "缓存" else "数据库"} 类型=${info!!.type} isSend=${info.isSend}")
                return info
            }
            val seqInfo = binding.read(writeApi.bySeq(talker, id))
            if (isValidMessage(seqInfo) && !isRecallNotice(seqInfo)) {
                XLog.i(TAG, "撤回原消息：seq=$id 类型=${seqInfo!!.type}")
                return seqInfo
            }
        }
        if (event.self) {
            // 长按菜单打开时抓到的那条就是被撤回的消息，比按会话猜「最近一条自己发的」准。
            ChatMenuHost.lastTappedInfo()?.let {
                if (it.isSend == 1 && it.talker == talker && !isRecallNotice(it)) return it
            }
            latestSelfBefore(writeApi, binding, talker)?.let { return trustedOrTypeOnly(it) }
            latestCachedSelf(talker)?.let { return it }
        }
        return null
    }

    /**
     * 回溯命中的不一定是被撤回那条：撤回后原行已被原生改写成提示行，会继续往前抓到上一条自己消息。
     * 原生改写行里留的是真原文，可以照用；其余只保留类型，避免把别的消息正文当成原文贴进提示。
     */
    private fun trustedOrTypeOnly(info: ChatBinding.MessageInfo): ChatBinding.MessageInfo =
            if (isSelfRecallRow(info)) info else info.copy(content = null)

    /** 自己撤回的入口 id 常查不到原行，按时间从最近一条往前回溯。 */
    private fun latestSelfBefore(
            writeApi: HostWriteApi,
            binding: ChatBinding,
            talker: String
    ): ChatBinding.MessageInfo? {
        var before = System.currentTimeMillis()
        for (round in 0 until 10) {
            val info = binding.read(writeApi.lastBefore(talker, before)) ?: return null
            if (info.createTimeSeconds <= 0L) return null
            if (isSelfRecallRow(info) && hasUsableContent(info)) return info
            if (info.isSend == 1 && !isRecallNotice(info)) return info
            before = info.createTimeSeconds * 1000L - 1L
        }
        return null
    }

    private fun latestCachedSelf(talker: String): ChatBinding.MessageInfo? {
        var latest: ChatBinding.MessageInfo? = null
        val now = System.currentTimeMillis() / 1000L
        synchronized(cache) {
            for (info in cache.values) {
                if (info.isSend != 1 || isRecallNotice(info) || info.talker != talker) continue
                if (info.createTimeSeconds <= 0L || now - info.createTimeSeconds > 600L) continue
                if (latest == null || info.createTimeSeconds > latest.createTimeSeconds) {
                    latest = info
                }
            }
        }
        return latest
    }

    /** 插入撤回提示：三态决定自撤回样式，主路径走微信系统提示入口，失败回退本地构造。 */
    private fun insertNotice(
            writeApi: HostWriteApi,
            inserter: SystemNoticeInserter?,
            sysCmdAvailable: Boolean,
            config: ConfigSource,
            talker: String,
            svrId: Long,
            event: RevokeEvent,
            resolved: ChatBinding.MessageInfo?,
            self: Boolean
    ) {
        val noticeEnabled = config.getBoolean(
                XConfig.KEY_ANTI_REVOKE_NOTICE, XConfig.DEFAULT_ANTI_REVOKE_NOTICE)
        val selfCustom = config.getBoolean(
                XConfig.KEY_ANTI_REVOKE_SELF_CUSTOM_NOTICE,
                XConfig.DEFAULT_ANTI_REVOKE_SELF_CUSTOM_NOTICE)
        val showNative = config.getBoolean(
                XConfig.KEY_ANTI_REVOKE_SHOW_NATIVE_NOTICE,
                XConfig.DEFAULT_ANTI_REVOKE_SHOW_NATIVE_NOTICE)
        val recalled = resolved ?: event.fallbackMessage(talker, self)
        if (self) {
            val subtype = if (recalled.type and 0xFFFF == 49) {
                " appmsg子类型=${MessageXml.appMsgSubtype(recalled.content)}"
            } else {
                ""
            }
            val content = recalled.content.orEmpty()
            XLog.i(TAG, "自撤回原文：类型=${recalled.type} isSend=${recalled.isSend}$subtype 来源=${if (resolved == null) "兜底" else "解析"} 正文长度=${content.length}")
            XLog.sample(TAG) { "自撤回正文：${NoticeRenderer.brief(content)}" }
        }
        val recallTime = System.currentTimeMillis() / 1000L
        val sendTime = if (recalled.createTimeSeconds > 0) recalled.createTimeSeconds else recallTime
        val timeFormat = config.getString(
                XConfig.KEY_ANTI_REVOKE_TIME_FORMAT, XConfig.DEFAULT_ANTI_REVOKE_TIME_FORMAT)
        val template = config.getString(
                XConfig.KEY_ANTI_REVOKE_NOTICE_TEXT, XConfig.DEFAULT_ANTI_REVOKE_NOTICE_TEXT)
        val notice = renderNotice(
                template, writeApi::contactName, recalled, talker,
                self = self, from = event.from,
                nativeNotice = event.nativeNotice,
                sendTime = sendTime, recallTime = recallTime, timeFormat = timeFormat
        )
        if (notice.isEmpty()) return
        if (self && !selfCustom) {
            if (sysCmdAvailable) {
                pendingNative.set(null)
                XLog.i(TAG, "仅显示原生，跳过自定义提示：服务端号 $svrId")
                return
            }
            XLog.w(TAG, "syscmd 入口未解析，仅原生模式回退为自定义提示：服务端号 $svrId")
        }
        if (self && selfCustom && !showNative && sysCmdAvailable) {
            pendingNative.set(PendingNotice(talker, notice))
            XLog.i(TAG, "仅显示自定义，暂存提示等待替换：服务端号 $svrId")
            return
        }
        if (inserter != null && inserter.insert(talker, notice)) {
            refreshChatAdapter()
            XLog.i(TAG, "已插入撤回提示（微信入口）: 会话 $talker 服务端号 $svrId " +
                    "内容长度=${notice.length}")
            XLog.sample(TAG) { "撤回提示：$notice" }
            return
        }
        val fallback = renderNotice(
                template, writeApi::contactName, recalled, talker,
                self = self, from = event.from,
                nativeNotice = event.nativeNotice,
                sendTime = sendTime, recallTime = recallTime, timeFormat = timeFormat
        )
        val rowId = writeApi.insertSystemMessage(talker, fallback, sendTime)
        if (rowId <= 0L) {
            XLog.w(TAG, "撤回提示插入失败：会话 $talker 服务端号 $svrId 行号 $rowId")
            return
        }
        refreshChatAdapter()
        XLog.i(TAG, "已插入撤回提示（本地构造）: 会话 $talker 行号 $rowId " +
                "会话类型=${if (talker.endsWith("@chatroom")) "群聊" else "单聊"}")
    }

    /** 把暂存的自定义文案写到原生刚改写出的提示行上。 */
    private fun applyPendingNativeNotice(
            writeApi: HostWriteApi,
            inserter: SystemNoticeInserter?,
            talker: String?
    ) {
        val pending = pendingNative.get() ?: return
        if (!pendingNative.compareAndSet(pending, null)) return
        if (talker != null && talker != pending.talker) return
        val binding = ChatMenuHost.binding
        val raw = writeApi.lastBefore(pending.talker, System.currentTimeMillis())
        val info = binding.read(raw)
        val nativeRecallRow = info != null &&
                (isRecallNotice(info) || (info.content?.contains("撤回了一条消息") == true))
        if (!nativeRecallRow) {
            XLog.w(TAG, "未找到原生提示行，回退插入自定义提示")
            if (inserter != null && inserter.insert(pending.talker, pending.notice)) {
                refreshChatAdapter()
            }
            return
        }
        if (writeApi.updateMessageAsSystemNotice(raw, pending.notice)) {
            refreshChatAdapter()
            XLog.i(TAG, "已把原生提示改写为系统提示：长度=${pending.notice.length}")
            return
        }
        if (writeApi.updateMessageContent(raw, pending.notice)) {
            refreshChatAdapter()
            XLog.i(TAG, "已用自定义文案替换原生提示：长度=${pending.notice.length}")
            return
        }
        XLog.w(TAG, "替换原生提示失败，回退插入自定义提示")
        if (inserter != null && inserter.insert(pending.talker, pending.notice)) {
            refreshChatAdapter()
        }
    }

    /** 插入系统提示不会自动重排聊天页，主动通知当前适配器刷新。 */
    private fun refreshChatAdapter() {
        val adapter = chatAdapter ?: return
        val refresh = Runnable {
            val entry = when {
                callVoid(adapter, "g1") -> "g1"
                callVoid(adapter, "notifyDataSetChanged") -> "notifyDataSetChanged"
                else -> null
            }
            if (entry == null) XLog.w(TAG, "刷新聊天列表：无可用入口")
            else XLog.i(TAG, "刷新聊天列表：已调用 $entry")
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            refresh.run()
        } else {
            Handler(Looper.getMainLooper()).post(refresh)
        }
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

    private fun renderNotice(
            template: String,
            name: (String, String?) -> String,
            recalled: ChatBinding.MessageInfo,
            talker: String,
            self: Boolean,
            from: String,
            nativeNotice: String,
            sendTime: Long,
            recallTime: Long,
            timeFormat: String
    ): String {
        val content = displayContent(recalled, talker)
        val shown = nameOf(name, recalled, talker, self, from, nativeNotice)
        return NoticeRenderer.render(template, shown, content, sendTime, recallTime, timeFormat)
    }

    /** 撤回者使用微信显示名与共用联系人回退。 */
    private fun nameOf(
            name: (String, String?) -> String,
            recalled: ChatBinding.MessageInfo,
            talker: String,
            self: Boolean,
            from: String,
            nativeNotice: String
    ): String {
        if (self || recalled.isSend == 1) return "你"
        if (talker.endsWith("@chatroom")) {
            val nativeName = RevokeEvent.noticeName(nativeNotice)
            val username = groupSender(recalled, from, talker)
            if (username.isNotEmpty()) {
                return name(username, talker)
            }
            return nativeName.ifEmpty { "群成员" }
        }
        return name(talker, null)
    }

    /**
     * 群消息正文形如 wxid:\n正文，前缀就是发送者；表情等正文没有前缀时看正文里的 fromusername，
     * 最后才用载荷 from。会话 id 自身不能当成员：拿它去取名会解析成群聊名称。
     */
    private fun groupSender(recalled: ChatBinding.MessageInfo, from: String, talker: String): String {
        val content = recalled.content.orEmpty()
        val separator = content.indexOf(":\n")
        if (separator in 1..63) {
            val prefix = content.substring(0, separator)
            if (isGroupMember(prefix, talker)) return prefix
        }
        val tagged = RevokeEvent.xmlAttribute(content, "fromusername")
        if (isGroupMember(tagged, talker)) return tagged
        return if (isGroupMember(from, talker)) from else ""
    }

    private fun isGroupMember(name: String, talker: String): Boolean =
            name.isNotEmpty() && name != talker && !name.endsWith("@chatroom")

    /**
     * 撤回提示里的原文。
     *
     * 只认被撤回的那条消息本身：类型和正文都在，能拼出「[位置] 某小区」「[音乐] 歌名」这种带名字的文案。
     * 不再拿会话列表摘要补位——摘要是「会话最后一条」的文案，不是被撤回那条的，连续撤回或
     * 别人刚发言时会张冠李戴，宁可少个名字也不贴错内容。
     */
    private fun displayContent(recalled: ChatBinding.MessageInfo, talker: String): String {
        // 自撤回行的正文会被宿主改写，引用消息常只剩一个「1」；长按快照里留着撤回前的原行。
        val source = if (isSelfRecallRow(recalled)) {
            trustedTapped(recalled, talker) ?: recalled
        } else {
            recalled
        }
        return RevokePreview.of(source.type, source.content, source.isSend,
                isSelfRecallRow(source))
    }

    /**
     * 长按快照是否就是这条被撤回的消息。
     *
     * 消息号对得上最可靠；对不上时只认「改写行丢了 XML、快照还完整」这一种，
     * 其余一律不采信，避免把 20 秒内长按过的另一条消息当成原文。
     */
    private fun trustedTapped(
            recalled: ChatBinding.MessageInfo,
            talker: String
    ): ChatBinding.MessageInfo? {
        val tapped = ChatMenuHost.lastTappedInfo() ?: return null
        // 自己撤回的必然是自己发的，别人的消息不能拿来当原文。
        if (tapped.talker != talker || tapped.isSend != 1) return null
        if (isRecallNotice(tapped)) return null
        if (!RevokePreview.usable(tapped.content)) return null
        val sameRow = tapped.msgSvrId != 0L && tapped.msgSvrId == recalled.msgSvrId
        // 群聊正文带「wxid:」前缀，先剥掉再判断是不是 XML。
        val tappedXml = ChatBinding.stripSenderPrefix(tapped.content).trimStart().startsWith("<")
        val rowXml = ChatBinding.stripSenderPrefix(recalled.content).trimStart().startsWith("<")
        if (!sameRow && !(tappedXml && !rowXml)) return null
        XLog.i(TAG, "自撤回行正文不完整，改用长按快照：类型=${tapped.type} " +
                "快照长度=${tapped.content?.length ?: 0}")
        XLog.sample(TAG) { "长按快照：${NoticeRenderer.brief(tapped.content.orEmpty())}" }
        return tapped
    }

    /** 群里我们自己插入的系统提示：摘要应该就是提示原文。 */
    private fun isGroupSystemNotice(info: ChatBinding.MessageInfo?): Boolean =
            info != null && info.type == 10000 &&
                    (info.talker?.endsWith("@chatroom") == true) &&
                    !info.content.isNullOrEmpty()

    private fun isValidMessage(info: ChatBinding.MessageInfo?): Boolean =
            info != null && info.type > 0 && info.createTimeSeconds > 0L &&
                    !info.talker.isNullOrEmpty()

    private fun isRecallNotice(info: ChatBinding.MessageInfo?): Boolean {
        if (info == null) return false
        return info.type == 10000 || info.type == 268445456 || info.type == 268445458 ||
                info.type == 285222674 || info.type == 0x37000031 ||
                info.type == 0x10002710 || info.type == 0x11002712
    }

    /** 原生自己撤回改写后的原消息行，正文里还保留原文。 */
    /** 自撤回行的高位标记随版本变化（0x37000031、0x3E000031…），按「49 + 高位非零」识别。 */
    private fun isSelfRecallRow(info: ChatBinding.MessageInfo?): Boolean {
        if (info == null) return false
        val type = info.type
        return type == 285222674 || type == 0x10002710 || type == 0x11002712 ||
                ((type and 0xFFFF) == 49 && (type ushr 16) != 0)
    }

    /** 排除占位文案，避免把上一条「你撤回了一条消息」当成原文。 */
    private fun hasUsableContent(info: ChatBinding.MessageInfo?): Boolean =
            RevokePreview.usable(info?.content)

    private fun cacheKey(talker: String, svrId: Long): String = "$talker|$svrId"

    /** 摘要结果写回 com.tencent.mm.pointers.PString 的公共字段 value。 */
    private fun setPointerValue(pointer: Any?, value: String) {
        if (pointer == null) return
        try {
            pointer.javaClass.getField("value").set(pointer, value)
        } catch (_: Throwable) {
            try {
                val field = pointer.javaClass.getDeclaredField("value")
                field.isAccessible = true
                field.set(pointer, value)
            } catch (t: Throwable) {
                XLog.w(TAG, "写摘要指针失败：${XLog.errorType(t)}")
            }
        }
    }

    /** 仅显示自定义时暂存的文案。 */
    private data class PendingNotice(val talker: String, val notice: String)
}

/** 撤回入口签名校验。 */
object RevokeEntrySignature {

    /** 是否为撤回入口。 */
    fun matches(method: Method): Boolean {
        val params = method.parameterTypes
        return method.returnType == Void.TYPE &&
                params.size == 6 &&
                params[0] == String::class.java &&
                params[1] == java.lang.Long.TYPE &&
                params[3] == String::class.java &&
                params[4] == String::class.java &&
                params[5] == String::class.java
    }
}

/** 撤回事件载荷。 */
data class RevokeEvent(
        val talker: String,
        val svrId: Long,
        val originSvrId: Long,
        val newMsgId: Long,
        val from: String,
        val self: Boolean,
        val xmlContent: String = "",
        val nativeNotice: String = ""
) {
    /** 去重键。 */
    fun eventId(): Long = if (originSvrId > 0L) originSvrId else svrId

    /** 查不到原消息时的兜底载荷。 */
    fun fallbackMessage(talker: String, self: Boolean): ChatBinding.MessageInfo =
            ChatBinding.MessageInfo(
                    createTimeSeconds = System.currentTimeMillis() / 1000L,
                    type = if (xmlContent.isEmpty()) 0 else 1,
                    isSend = if (self) 1 else 0,
                    talker = talker,
                    content = xmlContent,
                    imgPath = "",
                    msgId = 0L,
                    raw = Any()
            )

    companion object {
        /** 读撤回入口参数。 */
        fun read(args: List<*>): RevokeEvent {
            val talker = args.getOrNull(0) as? String ?: ""
            val svrId = (args.getOrNull(1) as? Number)?.toLong() ?: 0L
            val replace = (args.getOrNull(3) as? String)?.trim() ?: ""
            val add = field(args.getOrNull(2), "a")
            val from = stringField(add, "e")
            val xml = stringField(add, "h")
            val originSvrId = xmlLong(xml, "msgid")
            var newMsgId = xmlLong(xml, "newmsgid")
            if (newMsgId <= 0L) newMsgId = longField(add, "r", 0L)
            val xmlReplace = xmlTag(xml, "replacemsg")
            return RevokeEvent(
                    talker,
                    svrId,
                    originSvrId,
                    newMsgId,
                    from,
                    startsWithSelf(replace) || startsWithSelf(xmlReplace),
                    xmlTag(xml, "content"),
                    replace.ifEmpty { xmlReplace }
            )
        }

        /** 取对象字段。 */
        fun field(target: Any?, name: String): Any? {
            if (target == null) return null
            var type: Class<*>? = target.javaClass
            while (type != null) {
                try {
                    val found: Field = type.getDeclaredField(name)
                    found.isAccessible = true
                    return found.get(target)
                } catch (_: NoSuchFieldException) {
                    type = type.superclass
                } catch (_: Throwable) {
                    return null
                }
            }
            return null
        }

        /** 取字符串字段。 */
        fun stringField(target: Any?, name: String): String {
            val value = field(target, name)
            if (value is String) return value
            return field(value, "d") as? String ?: ""
        }

        /** 取长整数字段。 */
        fun longField(target: Any?, name: String, fallback: Long): Long =
                (field(target, name) as? Number)?.toLong() ?: fallback

        /** 取 XML 标签的长整数值。 */
        fun xmlLong(xml: String?, tag: String): Long {
            val value = xmlTag(xml, tag).trim()
            if (value.isEmpty()) return 0L
            return try {
                value.toLong()
            } catch (_: NumberFormatException) {
                0L
            }
        }

        /** 取 XML 标签内容。 */
        fun xmlTag(xml: String?, tag: String): String {
            if (xml.isNullOrEmpty()) return ""
            val pattern = Pattern.compile(
                    "<" + Pattern.quote(tag) + "(?:\\s[^>]*)?>(.*?)</" + Pattern.quote(tag) + ">",
                    Pattern.CASE_INSENSITIVE or Pattern.DOTALL
            )
            val matcher = pattern.matcher(xml)
            if (!matcher.find()) return ""
            var value = matcher.group(1).orEmpty().trim()
            if (value.startsWith("<![CDATA[") && value.endsWith("]]>")) {
                value = value.substring(9, value.length - 3)
            }
            return value.replace("&lt;", "<")
                    .replace("&gt;", ">")
                    .replace("&quot;", "\"")
                    .replace("&apos;", "'")
                    .replace("&amp;", "&")
                    .trim()
        }

        /** 原生提示文案形如「"昵称" 撤回了一条消息」，取出其中的昵称。 */
        fun noticeName(text: String?): String {
            val value = text?.trim().orEmpty()
            if (value.isEmpty()) return ""
            val quoted = Regex("^[\"“「](.{1,64}?)[\"”」]\\s*撤回").find(value)
            val name = quoted?.groupValues?.get(1)?.trim()
                    ?: Regex("^(.{1,64}?)撤回").find(value)?.groupValues?.get(1)?.trim()
                    ?: return ""
            if (name.isEmpty() || name == "你") return ""
            return name
        }

        /** 取 XML 标签里的字符串属性。 */
        fun xmlAttribute(xml: String?, name: String): String {
            if (xml.isNullOrEmpty()) return ""
            val matcher = Pattern.compile(
                    Pattern.quote(name) + "\\s*=\\s*\"([^\"]{1,64})\"",
                    Pattern.CASE_INSENSITIVE
            ).matcher(xml)
            return if (matcher.find()) matcher.group(1).orEmpty().trim() else ""
        }

        /** 是否为自己撤回的提示文案。 */
        fun startsWithSelf(text: String?): Boolean {
            if (text == null) return false
            val value = text.trim()
            return value.startsWith("你撤回") ||
                    value.startsWith("\"你\"撤回") ||
                    value.startsWith("“你”撤回")
        }
    }
}
