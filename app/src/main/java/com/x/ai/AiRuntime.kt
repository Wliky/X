package com.x.ai

import android.os.Handler
import android.os.Looper
import com.x.diagnostics.XDiagnostics
import com.x.feature.FeatureContext
import com.x.feature.wechat.ChatBinding
import com.x.feature.wechat.FeatureSwitch
import com.x.feature.wechat.HostWriteApi
import com.x.feature.wechat.RepeatLogic
import com.x.feature.wechat.VoiceHostSend
import com.x.feature.wechat.WeChatFeatures
import com.x.host.SelfAccount
import com.x.ui.reportColors
import com.x.api.*
import com.x.feature.wechat.ApiAudioCodec
import com.x.feature.wechat.VoiceSendOperation
import kotlinx.serialization.json.*
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

private const val REPLY_TERMINAL_VISIBLE_MS = 3_000L
private const val REPLY_FAILED_VISIBLE_MS = 15_000L
private const val MAX_REPLY_MEDIA = 4

internal object AiRuntime {
    @Volatile var current: AiService? = null
        private set

    @Synchronized fun bind(context: FeatureContext): AiService {
        current?.let { return it }
        return AiService(context).also { current = it }
    }

    fun cancelAll() { current?.cancel() }

    @Synchronized fun reset() { current?.close(); current = null }
}

private data class AiGenerationOutcome(
        val session: AiGenerationEngine.Session,
        val text: String,
        val stats: AiSummaryStats?
)

/** 宿主中的 AI 任务、消息读取和自动回复。 */
internal class AiService(private val context: FeatureContext) {
    private val app = requireNotNull(context.appContext).applicationContext
    private val store = AiStore(app)
    private val generator = AiGenerationEngine(store)
    private val summaryCache = AiSummaryCache()
    private val messages = HostWriteApi(context)

    private val main = Handler(Looper.getMainLooper())
    private val work = AiWorkQueue({ check(main.post(it)) { "宿主主线程不可用" } })
    private val replyWork = AiWorkQueue({ check(main.post(it)) { "宿主主线程不可用" } },
            Executors.newFixedThreadPool(4) { Thread(it, "X-AI-reply").apply { isDaemon = true } })
    private val timer = Executors.newSingleThreadScheduledExecutor { Thread(it, "X-AI-delay").apply { isDaemon = true } }
    private val knownAccount = AtomicReference(SelfAccount.wxid(app))
    @Volatile private var replyReady = false
    @Volatile private var replyReadyAt = 0L
    private val replyStates = object : LinkedHashMap<Pair<String, String>, AiReplyStatus>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<String, String>, AiReplyStatus>?): Boolean = size > 128
    }
    private val recentFailures = ArrayDeque<Pair<String, String>>()

    fun recentReplyFailures(owner: String): List<String> = synchronized(recentFailures) {
        recentFailures.filter { it.first == owner }.map { it.second }
    }

    private val replyObservers = CopyOnWriteArrayList<() -> Unit>()
    private val memory = AiReplyMemory()
    private val searchSupport = AiSearchSupport()
    private val origins = AiReplyOrigins()
    private val replySession = AiReplySession()
    private val replyMedia = AiReplyMedia()
    private val apiStore = ApiStore(app)
    private val customMemory = AiCustomSummaryStore(app)
    private val voiceHost = VoiceHostSend(context)
    private val imagePaths = com.x.feature.wechat.WeChatImagePaths(context)
    private val imageCache = AiImageCache()

    init {
        work.submit(block = {
            val cache = java.io.File(app.cacheDir, "")
            com.x.core.CachePrune.run(java.io.File(cache, "x-ai-replies"), 64L * 1024 * 1024, 24L * 60 * 60 * 1000)
            com.x.core.CachePrune.run(java.io.File(cache, "x-summary-images"), 64L * 1024 * 1024, 24L * 60 * 60 * 1000)
            com.x.core.CachePrune.run(java.io.File(cache, "x-summary-send"), 64L * 1024 * 1024, 24L * 60 * 60 * 1000)
        }, callback = {})
    }

    fun replyAccountStatus(ready: Boolean) {
        if (!replySession.update(account(), ready, enabled(AiTask.REPLY))) return
        memory.clear()
        if (!ready) { replies.cancelAll(); origins.clear() }
    }

    /** 账号就绪状态两秒内复用，查不到时沿用上一次结果，避免瞬时失败把回复判定为不可用。 */
    fun refreshReplySession(): Boolean {
        val now = System.currentTimeMillis()
        if (now - replyReadyAt < 2_000L) return replyReady
        val previous = replyReady
        val ready = try { context.target("ai_account_ready")?.invoke(null) == true } catch (error: Throwable) {
            com.x.core.XLog.w("X/AutoReply", "账号就绪查询失败：${com.x.core.XLog.errorType(error)}")
            previous
        }
        replyReady = ready
        replyReadyAt = now
        replyAccountStatus(ready)
        return ready
    }

    fun clearReplyContext(owner: String, talker: String?, callback: (Result<Unit>) -> Unit): AiCancellation {
        if (talker == null) replies.cancelAll() else replies.cancel(owner, talker)
        return work.submit(block = {
            check(owner == account()) { "当前登录账号已变化" }
            store.clearContext(owner, talker)
            if (talker == null) replies.cancelAll() else replies.cancel(owner, talker)
            memory.clear(owner, talker)
            replySession.restart(talker)
        }, callback = callback)
    }

    fun observeReplies(owner: String, callback: (Map<String, AiReplyStatus>) -> Unit): AiCancellation {
        val active = AtomicBoolean(true)
        val deliver: () -> Unit = {
            val snapshot = synchronized(replyStates) { replyStates.filterKeys { it.first == owner }.mapKeys { it.key.second } }
            main.post { if (active.get() && knownAccount.get() == owner) callback(snapshot) }
        }
        replyObservers.add(deliver)
        deliver()
        return AiCancellation { active.set(false); replyObservers.remove(deliver) }
    }

    /** 已提交与已取消短暂显示，失败保留稍久后清除。 */
    private fun expireReplyState(key: Pair<String, String>, status: AiReplyStatus) {
        val delay = if (status.state == AiReplyState.FAILED) REPLY_FAILED_VISIBLE_MS else REPLY_TERMINAL_VISIBLE_MS
        try {
            timer.schedule({
                val removed = synchronized(replyStates) {
                    if (replyStates[key] == status) replyStates.remove(key) != null else false
                }
                if (removed) replyObservers.forEach { it() }
            }, delay, TimeUnit.MILLISECONDS)
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            synchronized(replyStates) { if (replyStates[key] == status) replyStates.remove(key) }
        }
    }

    private fun clearReplyStates() {
        val changed = synchronized(replyStates) { replyStates.isNotEmpty().also { replyStates.clear() } }
        if (changed) replyObservers.forEach { it() }
    }

    fun replySelected(owner: String, talker: String): Boolean = owner == account() && talker in store.contacts(owner)

    fun setReplySelected(owner: String, talker: String, selected: Boolean, callback: (Result<Boolean>) -> Unit): AiCancellation =
            work.submit(block = {
                check(owner.isNotBlank() && owner == account()) { "当前登录账号已变化" }
                check(!selected || messages.aiConversationAllowed(owner, talker)) { "该对象已不是可选好友或群聊" }
                val contacts = store.contacts(owner)
                store.setContacts(owner, if (selected) contacts + talker else contacts - talker)
                replies.cancel(owner, talker)
                memory.clear(owner, talker)
                replySession.restart(talker)
                selected
            }, callback = callback)

    fun account(): String {
        val owner = SelfAccount.wxid(app)
        if (knownAccount.getAndSet(owner) != owner) {
            synchronized(recentFailures) { recentFailures.clear() }
            cancel(); origins.clear(); summaryCache.clear(); clearReplyStates()
            replyMedia.clear(); imageCache.clear()
        }
        return owner
    }

    fun enabled(task: AiTask): Boolean = FeatureSwitch.on(context.config, when (task) {
        AiTask.SUMMARY -> WeChatFeatures.AI_SUMMARY.configKey
        // 单条总结入口已移除，READ 只作为自动回复与连接测试的一次性任务，跟随自动回复开关。
        AiTask.READ, AiTask.REPLY -> WeChatFeatures.AI_REPLY.configKey
    }, false)

    fun conversation(talker: String, callback: (Result<AiConversationState>) -> Unit): AiCancellation {
        val owner = account()
        return work.submit(block = {
            val name = messages.aiName(owner, talker)
            val allowed = messages.aiConversationAllowed(owner, talker)
            AiConversationState(name, allowed, talker in store.contacts(owner))
        }) { response -> callback(response.mapCatching { check(owner == account()) { "当前登录账号已变化" }; it }) }
    }

    /** 本地统计：读取所选时段聊天记录生成统计，不调用模型。 */
    fun summaryStats(talker: String, range: AiTimeRange, progress: (String) -> Unit = {},
                     callback: (Result<AiSummaryStats>) -> Unit): AiCancellation {
        val owner = account()
        return work.submit(block = {
            if (owner.isBlank() || owner != account()) error("请先登录微信")
            if (!enabled(AiTask.SUMMARY)) error("请先开启聊天总结")
            if (!messages.aiConversationAllowed(owner, talker)) error("请选择好友私聊或群聊")
            range.validate()
            fun verify() {
                check(owner == account() && enabled(AiTask.SUMMARY)) { "账号或功能开关已变化，本次任务已取消" }
            }
            fun report(value: String) = main.post { if (runCatching { verify() }.isSuccess) progress(value) }
            val collector = AiSummaryCollector(owner, talker, { id, group -> messages.aiName(owner, id, group) })
            report("正在扫描微信聊天记录")
            var count = 0
            messages.aiSummarySequence(owner, talker, range, cancelled = ::verify).forEach {
                count++
                if (count % 256 == 0) report("已读取 %,d 条消息".format(count))
                collector.add(it)
            }
            val stats = collector.snapshot()
            require(stats.messages > 0) { "所选时间内没有可读取的聊天消息" }
            stats
        }, callback = callback)
    }

    private fun allowed(owner: String, talker: String): Boolean =
            owner.isNotBlank() && owner == account() && refreshReplySession() && replySession.active(owner) && talker != owner && AiText.conversation(talker) &&
                    enabled(AiTask.REPLY) && talker in store.contacts(owner)

    private val replies = AutoReplyCoordinator(
            account = ::account,
            allowed = ::allowed,
            schedule = { delay, action ->
                val future = timer.schedule(action, delay, TimeUnit.MILLISECONDS)
                AiCancellation { future.cancel(false) }
            },
            generate = { owner, talker, batch, callback ->
                generate(AiTask.REPLY, talker, null, onMain = false, reply = batch) { result ->
                    callback(if (owner == account()) result else Result.failure(IllegalStateException("当前登录账号已变化")))
                }
            },
            send = { owner, talker, batch, text, stillValid ->
                fun requireLive() {
                    if (!allowed(owner, talker) || !stillValid()) throw AiReplyCanceled("账号或功能开关已变化")
                    if (!messages.aiConversationAllowed(owner, talker) ||
                            !messages.aiCanReply(owner, talker, batch, origins.ids(owner, talker))) {
                        throw AiReplyCanceled("会话已有更新，取消旧回复")
                    }
                }
                requireLive()
                val bundle = replyMedia.take(AiReplyMedia.Key(owner, talker, batch.latest.id))
                try {
                    if (bundle?.apiSnapshot != null) check(bundle.apiSnapshot == apiStore.snapshot()) { "接口工具配置已变化，本次结果已取消" }
                } catch (error: Throwable) {
                    bundle?.directory?.deleteRecursively()
                    throw error
                }
                val attached = bundle?.attachments.orEmpty()
                val includeText = batch.wantsCaption
                val bodyText = AiText.mediaBody(text, attached.isNotEmpty() && !includeText)
                check(bodyText.isNotBlank() || attached.isNotEmpty()) { "本条回复的媒体已失效，未提交消息" }
                com.x.core.XLog.trace("X/AutoReply", "准备提交：textChars=${bodyText.length} attachments=${attached.size} textKept=${bodyText.isNotBlank()}")
                val senders = batch.targets.map { it.sender }.distinct().filter { it.isNotBlank() }
                val mentions = if (AiText.groupChat(talker)) senders else emptyList()
                val body = when {
                    bodyText.isBlank() -> ""
                    mentions.isEmpty() -> bodyText
                    else -> mentions.joinToString(" ") { "@${messages.aiName(owner, it, talker)}\u2005" } + " " + bodyText
                }
                val source = if (mentions.isEmpty()) null else "<msgsource><atuserlist>${mentions.joinToString(",") { xmlText(it) }}</atuserlist></msgsource>"
                val progress = ReplySubmission(attached.size + if (body.isBlank()) 0 else 1)
                val submitted = progress.track {
                    attached.filter { it.voice != null }.forEach { attachment ->
                        requireLive()
                        val voice = requireNotNull(attachment.voice)
                        val operation = VoiceHostSend.onHost {
                            voiceHost.prepare(owner, talker, voice.silk.absolutePath, "silk_", voice.duration, true) {
                                runCatching { requireLive(); true }.getOrDefault(false)
                            }
                        }
                        val tracked = object : com.x.feature.wechat.VoiceSendWork by operation {
                            override fun insert(): Boolean = VoiceHostSend.onHost { origins.sending(owner, talker) { operation.insert() } }
                            override fun record(): Boolean = VoiceHostSend.onHost { origins.sending(owner, talker) { operation.record() } }
                        }
                        check(progress.submit { VoiceSendOperation.run(tracked).queued }) { "语音提交未确认，请在原会话检查，避免重复发送" }
                    }
                    VoiceHostSend.onHost {
                        requireLive()
                        attached.filter { it.media.card != null }.forEach { attachment ->
                            requireLive()
                            val card = requireNotNull(attachment.media.card)
                            val accepted = progress.submit {
                                origins.sending(owner, talker) { com.x.feature.wechat.MusicCard.send(context.appContext, talker, card) }
                            }
                            check(accepted) {
                                "音乐卡片未提交，请在微信中检查原会话"
                            }
                            com.x.core.XLog.trace("X/AutoReply",
                                    "音乐卡片已提交")
                        }
                        attached.filter { it.media.kind == ApiKind.VIDEO || it.media.kind == ApiKind.IMAGE }
                                .forEach { attachment ->
                            requireLive()
                            val media = attachment.media
                            val video = media.kind == ApiKind.VIDEO
                            val label = if (video) "视频" else "图片"
                            val files = if (video) listOf(media.file) else media.allFiles()
                            val foreground = com.x.host.XActivity.current()
                            // 退到后台时前台页面为空，但微信的页面通常还活着，仍能调起转发页。
                            val activity = foreground ?: com.x.host.XActivity.anyAlive()
                            val sent = activity != null && progress.submit {
                                origins.sending(owner, talker) {
                                    if (video) RepeatLogic.sendVideo(activity, talker, media.file)
                                    else RepeatLogic.sendImages(activity, talker, files)
                                }
                            }
                            if (!sent) {
                                com.x.core.XLog.w("X/AI", "$label 未提交：foreground=${foreground != null} " +
                                        "activity=${activity?.javaClass?.simpleName ?: "无"} " +
                                        "finishing=${activity?.isFinishing} destroyed=${activity?.isDestroyed} " +
                                        "count=${files.size} size=${files.sumOf { it.length() }}")
                                throw IllegalStateException("$label 未提交，请在微信中检查原会话")
                            } else if (foreground == null) {
                                com.x.core.XLog.w("X/AI", "$label 走后台上传：activity=${activity.javaClass.simpleName}")
                            }
                            com.x.core.XLog.trace("X/AutoReply",
                                    "$label 转发页已启动：count=${files.size} size=${files.sumOf { it.length() }}")
                        }
                        if (body.isBlank()) return@onHost true
                        requireLive()
                        check(com.x.feature.wechat.WeChatTextChannel.ready()) { "文本发送队列尚未就绪" }
                        val queued = progress.submit {
                            origins.sending(owner, talker) { com.x.feature.wechat.WeChatTextChannel.send(talker, body, source) }
                        }
                        check(queued) { "文本消息未提交到微信发送队列" }
                        com.x.core.XLog.trace("X/AutoReply", "文本消息已提交：chars=${body.length}")
                        true
                    }
                }
                if (submitted && stillValid()) memory.remember(owner, talker, batch, bodyText)
                submitted
            },
            ready = { com.x.feature.wechat.WeChatTextChannel.ready() },
            failed = { owner, _, result, progress ->
                val reason = if (result == AiReplyOutcome.SEND_FAILED)
                    "${progress ?: "提交未确认"}，请核对原会话，避免重复发送"
                        else "生成失败，请检查连接、模型与工具设置"
                val time = java.time.LocalTime.now().format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss"))
                synchronized(recentFailures) {
                    if (recentFailures.size >= 20) recentFailures.removeLast()
                    recentFailures.addFirst(owner to "$time · $reason")
                }
            },
            stateChanged = { owner, talker, state, queued ->
                val key = owner to talker
                val status = AiReplyStatus(state, queued, System.currentTimeMillis())
                synchronized(replyStates) { replyStates[key] = status }
                replyObservers.forEach { it() }
                if (!state.active) expireReplyState(key, status)
            },
            outcome = { result ->
                when (result) {
                    AiReplyOutcome.SENT -> XDiagnostics.hit(context.diagnostics, WeChatFeatures.AI_REPLY.id)
                    AiReplyOutcome.SEND_FAILED -> XDiagnostics.fail(WeChatFeatures.AI_REPLY.id)
                    AiReplyOutcome.GENERATE_FAILED -> XDiagnostics.serviceFailure(WeChatFeatures.AI_REPLY.id)
                    AiReplyOutcome.CANCELED -> Unit
                }
            }
    )
    private val stopObservingAccount = SelfAccount.observe(app) { account() }

    fun received(info: ChatBinding.MessageInfo, mentions: (Any, String) -> Boolean) {
        val talker = info.talker ?: run { skip(info, "会话为空"); return }
        val owner = account()
        if (info.isSend == 1 && origins.outgoing(owner, talker, info.msgId)) { skip(info, "本人发送归属"); return }
        if (talker !in store.contacts(owner)) { skip(info, "会话未选中"); return }
        if (!refreshReplySession()) { skip(info, "账号未就绪"); return }
        if (!replySession.active(owner)) { skip(info, "回复会话未激活"); return }
        if (info.isSend == 1) memory.clear(owner, talker)
        val at = info.createTimeMillis
        if (!replySession.accepts(owner, talker, at)) { skip(info, "超出回复时间范围"); return }
        if (at < store.contextSince(owner, talker)) { skip(info, "早于会话上下文起点"); return }
        val group = AiText.groupChat(talker)
        val text = info.content.orEmpty()
        val message = AiMessage(info.msgId, at, false, text, info.type)
        val sender = if (group) AiMessageContent.sender(message, owner, talker) else ""
        val replyText = AiMessageContent.replyText(message, group)
        val incoming = group && info.isSend == 0
        val options = store.replyPreferences()
        val authored = if (incoming) AiMessageContent.authoredText(message, group) else ""
        val atMe = incoming && (mentions(info.raw, owner) ||
                authored.contains('@') && AiText.mentionsAny(authored, selfNames(owner, talker)))
        replies.receive(owner, talker, info.msgId, at,
                info.isSend == 1, replyText != null, atMe, sender,
                replyText.orEmpty(), info.type, info.imgPath.orEmpty(), text, combine = options.combine)
    }

    private fun skip(info: ChatBinding.MessageInfo, reason: String) {
        com.x.core.XLog.trace("X/AutoReply", "忽略消息：msg=${info.msgId} type=${info.type and 0xFFFF} reason=$reason")
    }

    /** 机器人在当前会话中的候选显示名：群昵称与全局备注昵称。 */
    private fun selfNames(owner: String, talker: String): List<String> {
        val names = LinkedHashSet<String>()
        runCatching { messages.aiName(owner, owner, talker) }.getOrNull()?.let(names::add)
        runCatching { messages.contactName(owner) }.getOrNull()?.let(names::add)
        names.remove(owner)
        return names.filter { it.isNotBlank() }
    }

    fun conversations(contacts: Boolean = false, callback: (Result<List<AiConversation>>) -> Unit,
                      groupsOnly: Boolean = false): AiCancellation {
        val owner = account()
        return work.submit(block = { messages.aiConversations(owner, contacts, groupsOnly) }) { response ->
            callback(response.mapCatching { check(owner == account()) { "当前登录账号已变化" }; it })
        }
    }

    fun generate(
            task: AiTask, talker: String, text: String?, range: AiTimeRange? = null,
            customPrompt: String? = null,
            onMain: Boolean = true, reply: AiReplyBatch? = null,
            progress: (String) -> Unit = {}, stream: (String) -> Unit = {},
            statistics: (AiSummaryStats) -> Unit = {}, callback: (Result<String>) -> Unit
    ): AiCancellation {
        val owner = account()
        val usage = AiUsageStore(app)
        val call = AiCall(recordRequest = usage::recordRequest, recordUsage = { usage.record(it) })
        val streamLock = Any()
        var latestStream: String? = null
        val streamPending = AtomicBoolean(false)
        val publishStream: (String) -> Unit = { snapshot ->
            synchronized(streamLock) { latestStream = snapshot }
            if (streamPending.compareAndSet(false, true)) {
                main.post {
                    streamPending.set(false)
                    val value = synchronized(streamLock) { latestStream } ?: return@post
                    if (runCatching { call.check(); check(owner == account() && enabled(task)) }.isSuccess) stream(value)
                }
            }
        }
        val mediaDirectory = java.io.File(app.cacheDir, "x-ai-replies/${java.util.UUID.randomUUID()}")
        val generatedMedia = ArrayList<ApiMedia>()
        call.hasMedia = { generatedMedia.isNotEmpty() }
        call.mediaOutput = { bytes, mime ->
            check(mediaDirectory.mkdirs() || mediaDirectory.isDirectory)
            val kind = when {
                mime.startsWith("image/") -> ApiKind.IMAGE
                mime.startsWith("video/") -> ApiKind.VIDEO
                else -> ApiKind.AUDIO
            }
            val extension = when (kind) {
                ApiKind.IMAGE -> "png"
                ApiKind.VIDEO -> "mp4"
                else -> "wav"
            }
            require(generatedMedia.size < MAX_REPLY_MEDIA) { "本条回复最多附带 $MAX_REPLY_MEDIA 个媒体" }
            val file = java.io.File(mediaDirectory, "${java.util.UUID.randomUUID()}.$extension").apply { writeBytes(bytes) }
            generatedMedia.add(ApiMedia(file, kind))
        }
        return (if (task == AiTask.REPLY) replyWork else work).submit(call, onMain, {
            var published = false
            try {
            if (owner.isBlank() || owner != account()) {
                com.x.core.XLog.w("X/AI", "生成跳过：账号未登录或已变化")
                error("请先登录微信")
            }
            if (!enabled(task)) {
                com.x.core.XLog.w("X/AI", "生成跳过：功能未开启 task=${task.name}")
                error("请先开启${task.title}")
            }
            val capability = task.capability()
            val generation = generator.prepare(capability)
            if (task != AiTask.READ && !messages.aiConversationAllowed(owner, talker)) {
                com.x.core.XLog.w("X/AI", "生成跳过：会话不在可回复范围")
                error("请选择好友私聊或群聊")
            }
            fun verify() {
                call.check()
                check(owner == account() && enabled(task)) { "账号或功能开关已变化，本次任务已取消" }
            }
            val report: (String) -> Unit = { value -> main.post { if (runCatching { verify() }.isSuccess) progress(value) } }
            call.requestStage = report
            val processor by lazy(LazyThreadSafetyMode.NONE) {
                val resolved = generation.resolved
                val cacheNamespace = listOf(owner, talker, resolved.profile.id, resolved.model.id,
                        resolved.profile.settings.format.name, resolved.profile.settings.address,
                        resolved.profile.settings.userAgent).joinToString("\u0000")
                AiSummaryProcessor(generate = { input, instruction ->
                    verify()
                    generator.generate(generation, call, task,
                            input, instruction = instruction, allowTruncated = true, verify = ::verify)
                }, check = ::verify, progress = report, parallel = 4,
                        generateLimited = { input, instruction, maxOutputTokens ->
                            verify()
                            generator.generate(generation, call, task,
                                    input, instruction = instruction, maxOutputTokens = maxOutputTokens,
                                    allowTruncated = true, verify = ::verify)
                        }, cache = if (task == AiTask.SUMMARY) summaryCache else null, cacheNamespace = cacheNamespace,
                        generateStream = { input, instruction, maxOutputTokens, onDelta ->
                            verify()
                            val previous = call.streamDelta
                            call.streamDelta = onDelta
                            try {
                                generator.generate(generation, call, task,
                                        input, instruction = instruction, maxOutputTokens = maxOutputTokens,
                                        allowTruncated = true, verify = ::verify)
                            } finally { call.streamDelta = previous }
                        }, finalDelta = publishStream)
            }
            var stats: AiSummaryStats? = null
            val invocationApiSnapshot = if (task == AiTask.REPLY && store.apiTools()) apiStore.snapshot() else null
            call.beforeRequest = {
                verify()
                check(generation.snapshot == store.snapshot()) { "模型配置已变化，本次任务已取消" }
                check(invocationApiSnapshot == null || invocationApiSnapshot == apiStore.snapshot()) { "接口工具配置已变化，本次任务已取消" }
            }
            val result = when (task) {
                AiTask.READ -> processor.summarize(sequenceOf(requireNotNull(text) { "请选择或输入消息内容" }), task.instruction)
                AiTask.SUMMARY -> {
                    if (customPrompt != null) {
                        val prompt = customPrompt.trim()
                        require(prompt.isNotEmpty() && prompt.length <= 2000) { "请输入自定义总结要求（最多 2000 字）" }
                        val time = requireNotNull(range) { "请选择统计起止时间" }
                        val now = System.currentTimeMillis()
                        val memory = customMemory.load(owner, talker, now)
                        report("正在扫描微信聊天记录")
                        val collector = AiSummaryCollector(owner, talker, { id, group -> messages.aiName(owner, id, group) })
                        val lines = ArrayList<String>()
                        var customCount = 0
                        for (message in messages.aiSummarySequence(owner, talker, time, cancelled = ::verify)) {
                            customCount++
                            if (customCount % 256 == 0) report("已读取 %,d 条消息".format(customCount))
                            val line = collector.add(message)
                            if (line != null && !memory.coveredAt(message.at)) lines.add(line)
                        }
                        val snapshot = collector.snapshot()
                        require(snapshot.messages > 0) { "所选时间内没有聊天记录" }
                        val digest = collector.promptDigest()
                        val context = memory.contextText()
                        val instruction = buildString {
                            append(AiCustomSummary.ANSWER_INSTRUCTION)
                            append("\n时间段：${time.label()}")
                            append("\n用户要求：$prompt")
                            if (context.isNotBlank()) append("\n\n$context")
                            if (digest.isNotBlank()) append("\n\n$digest")
                            if (lines.isEmpty()) append("\n\n说明：本时段没有新增的可读聊天记录（旧记录已在上方记忆中），请结合统计和记忆回答。")
                        }
                        report("正在生成回答")
                        val answer = if (lines.isEmpty()) {
                            generator.generate(generation, call, task, "本时段没有新增聊天记录，请根据统计和记忆回答。",
                                    instruction = instruction, allowTruncated = true, verify = ::verify)
                        } else {
                            processor.summarize(lines.asSequence(), instruction)
                        }.trim()
                        val updated = memory.add(AiCustomSummaryQa(
                                question = prompt.take(300), start = time.start, end = time.end,
                                answer = answer.take(3000), at = now, stats = digest.take(2500)), now)
                        runCatching { customMemory.save(owner, talker, updated) }
                                .onFailure { com.x.core.XLog.w("X/AI", "自定义总结记忆保存失败：${com.x.core.XLog.errorType(it)}") }
                        stats = snapshot
                        "时间段：${time.label()}\n\n$answer"
                    } else {
                    val time = requireNotNull(range) { "请选择总结起止时间" }
                    var count = 0
                    var readableCount = 0
                    var uploadedChars = 0L
                    var transformNanos = 0L
                    var queryBatches = 0
                    var databaseRows = 0L
                    var queryNanos = 0L
                    var cursorNanos = 0L
                    val summaryStarted = System.nanoTime()
                    val collector = AiSummaryCollector(owner, talker, { id, group -> messages.aiName(owner, id, group) })
                    report("正在扫描微信聊天记录")
                    val lines = messages.aiSummarySequence(owner, talker, time, onPage = { rows, queryTime, cursorTime ->
                        queryBatches++
                        databaseRows += rows
                        queryNanos += queryTime
                        cursorNanos += cursorTime
                    }, cancelled = ::verify).mapNotNull {
                        count++
                        if (count % 256 == 0) report("已读取 %,d 条消息".format(count))
                        val transformStarted = System.nanoTime()
                        val value = collector.add(it)
                        transformNanos += System.nanoTime() - transformStarted
                        if (value != null) { readableCount++; uploadedChars += value.length }
                        value
                    }
                    val iterator = lines.iterator()
                    try {
                        (if (iterator.hasNext()) processor.summarize(iterator.asSequence(),
                                task.instruction + "\n总结时段：${time.label()}\n用户要求：${AiText.summaryPrompt(store.summaryPrompt())}")
                        else {
                            require(collector.snapshot().messages > 0) { "所选时间内没有可读取的聊天消息" }
                            "【内容说明】\n所选时段没有可总结的文字内容，以下展示消息统计。图片、视频、语音、表情等媒体不读取内容。"
                        }).also { stats = collector.snapshot() }
                    } finally {
                        val elapsedMillis = (System.nanoTime() - summaryStarted) / 1_000_000
                        val kinds = collector.kindCounts().entries.filter { it.value > 0 }
                                .joinToString(",") { "${it.key.title}:${it.value}" }
                        com.x.core.XLog.trace("X/AI-Summary", "总结统计：rows=$databaseRows queryBatches=$queryBatches messages=$count readable=$readableCount chars=$uploadedChars kinds=[$kinds] queryMs=${queryNanos / 1_000_000} cursorMs=${cursorNanos / 1_000_000} transformMs=${transformNanos / 1_000_000} totalMs=$elapsedMillis requests=${call.requestCount.get()} cacheHits=${processor.cacheHitCount} contextRetries=${call.contextRejectionCount.get()} timeouts=${call.timeoutCount.get()} ${processor.stageSummary}")
                    }
                    }
                }
                AiTask.REPLY -> {
                    val target = requireNotNull(reply)
                    check(allowed(owner, talker) && messages.aiCanReply(owner, talker, target, origins.ids(owner, talker))) { "回复目标已变化" }
                    val names = HashMap<String, String>()
                    fun name(id: String): String = names.getOrPut(id) { messages.aiName(owner, id, talker.takeIf(AiText::groupChat)) }
                    val replyPrompt = store.prompt()
                    call.limits = store.replyPreferences().limits
                    call.captionRequested = target.wantsCaption
                    val since = store.contextSince(owner, talker)
                    val rows = messages.aiReplyMessages(owner, talker, target.latest, store.replyContext(), since)
                    val query = AiReplyHistory.Query(target)
                    val (context, priority, imageRows) = AiReplyHistory.select(rows, owner, talker, target, query, origins.ids(owner, talker))
                    val previous = memory.recall(owner, talker, target, since, query, context)
                    val plan = AiText.replyContext(context, target, AiText.groupChat(talker),
                            speaker = { message -> if (message.outgoing) "我" else AiMessageContent.sender(message, owner, talker)
                                    .takeIf(String::isNotBlank)?.let(::name) ?: "群成员（身份未知）" }, name = ::name, memory = previous, priority = priority)
                    val imagesSelected = AiReplyImages.select(imageRows, target.latest, originals = rows)
                    val imagesToAttach = imagesSelected.attached
                    val decodedImages = readReplyImages(imagesToAttach, ::verify)
                    var imageBytes = 0L
                    val imageNotes = ArrayList<String>()
                    imagesSelected.omitted.forEach { image -> imageNotes += "消息 ${image.message}：本次未附图片内容，不能推断图像内容。" }
                    var imageIndex = 0
                    val attach: List<ByteArray> = imagesToAttach.mapIndexedNotNull { position, image ->
                        val bytes = decodedImages[position]
                        if (bytes == null) {
                            com.x.core.XLog.trace("X/AI", "图片不可用：required=${image.required}")
                            if (image.required) error("本条图片尚未下载或无法读取，未向模型提交图片占位内容")
                            imageNotes += "消息 ${image.message}：本次未附图片内容，不能推断图像内容。"
                            return@mapIndexedNotNull null
                        }
                        imageIndex++
                        imageNotes += "附件图片 $imageIndex 对应消息 ${image.message}。"
                        imageBytes += bytes.size
                        require(imageBytes <= 24L * 1024 * 1024) { "图片合计超过本地请求容量，请减少上下文条数" }
                        bytes
                    }
                    call.replyTurns = plan.turns(compact = false)
                    val input = plan.render(imageNotes)
                    val registry = AiToolRegistry()
                    AiWebTools.register(registry, call, ::verify)
                    val configured = store.routes()
                    fun verifySummary() {
                        verify()
                        check(enabled(AiTask.SUMMARY)) { "聊天总结已关闭" }
                    }
                    if (enabled(AiTask.SUMMARY)) AiChatSummaryTools.register(registry, call, ::verifySummary,
                            summarize = { range ->
                                verifySummary()
                                report("正在总结聊天记录")
                                val session = generator.prepare(AiCapability.SUMMARY)
                                val summaryCall = AiCall(recordRequest = usage::recordRequest, recordUsage = { usage.record(it) })
                                summaryCall.requestStage = report
                                val detach = call.attach(summaryCall)
                                try {
                                    val collector = AiSummaryCollector(owner, talker, { id, group -> messages.aiName(owner, id, group) })
                                    val lines = messages.aiSummarySequence(owner, talker, range, cancelled = ::verifySummary).mapNotNull { collector.add(it) }
                                    val iterator = lines.iterator()
                                    val text = if (!iterator.hasNext()) {
                                        val total = collector.snapshot().messages
                                        if (total > 0) "所选时段没有可读取的文字消息，共 $total 条消息。" else "所选时段没有聊天记录。"
                                    } else {
                                        val processor = AiSummaryProcessor(generate = { input, instruction ->
                                            verifySummary()
                                            generator.generate(session, summaryCall, AiTask.SUMMARY, input, instruction = instruction,
                                                    allowTruncated = true, verify = ::verifySummary)
                                        }, check = ::verifySummary, progress = report, parallel = 4,
                                                generateLimited = { input, instruction, maxOutputTokens ->
                                                    verifySummary()
                                                    generator.generate(session, summaryCall, AiTask.SUMMARY, input, instruction = instruction,
                                                            maxOutputTokens = maxOutputTokens, allowTruncated = true, verify = ::verifySummary)
                                                })
                                        processor.summarize(iterator.asSequence(),
                                                AiTask.SUMMARY.instruction + "\n总结时段：${range.label()}\n用户要求：${AiText.summaryPrompt(store.summaryPrompt())}")
                                    }
                                    AiSummaryResult(text, collector.snapshot())
                                } finally {
                                    detach()
                                }
                            },
                            emitImage = { range, result ->
                                verifySummary()
                                report("正在绘制总结图片")
                                val document = AiSummaryReport(messages.aiName(owner, talker), range, result.text,
                                        result.stats, AiText.groupChat(talker)).document()
                                val colors = reportColors(app, this@AiService.context.config.getString(com.x.config.XSettings.KEY_THEME, ""))
                                val image = com.x.ui.AiReportImage.generate(app, document, colors, ::verifySummary)
                                val bytes = try { image.file.readBytes() } finally { image.file.delete() }
                                verifySummary()
                                call.emitMedia(bytes, "image/png")
                            })
                    if (AiCapability.IMAGE_GENERATION in configured) registry.add("generate_image", "生成图片并随本条回复发送到原会话", AiToolRegistry.objectSchema(mapOf("prompt" to AiToolRegistry.string("完整的图片描述"))), media = true, once = true) {
                        verify(); report("正在生成图片")
                        val session = generator.prepare(AiCapability.IMAGE_GENERATION)
                        generator.generateImages(session, call, requireNotNull(it["prompt"]).jsonPrimitive.content, verify = ::verify)
                                .forEach { image -> call.emitMedia(image, "image/png") }
                        "图片已生成，将随本条回复提交至原会话。仅当用户另要说明或文案时附上所需文字，否则直接结束回复。"
                    }
                    if (AiCapability.AUDIO_GENERATION in configured) registry.add("generate_speech", "把用户指定朗读的文字原样合成为语音并随本条回复发送到原会话，单条语音最长 60 秒，文字控制在约 200 字以内；只传入用户要求朗读的原文，不要加入背景、指令或解释", AiToolRegistry.objectSchema(mapOf("text" to AiToolRegistry.string("只填用户要求朗读的原文"))), media = true, once = true) {
                        verify(); report("正在生成语音")
                        val session = generator.prepare(AiCapability.AUDIO_GENERATION)
                        val content = requireNotNull(it["text"]).jsonPrimitive.content.trim()
                        require(content.isNotEmpty()) { "语音文本为空" }
                        val bytes = generator.generateSpeech(session, call, content, verify = ::verify)
                        call.emitMedia(bytes, "audio/wav")
                        "语音已生成，将随本条回复提交至原会话。仅当用户另要说明或文案时附上所需文字，否则直接结束回复。"
                    }
                    if (AiCapability.VIDEO_GENERATION in configured) registry.add("generate_video", "根据描述生成视频并随本条回复发送到原会话，生成可能等待数分钟", AiToolRegistry.objectSchema(mapOf("prompt" to AiToolRegistry.string("完整的视频画面描述"))), media = true, once = true) {
                        verify(); report("正在生成视频")
                        val session = generator.prepare(AiCapability.VIDEO_GENERATION)
                        val prompt = requireNotNull(it["prompt"]).jsonPrimitive.content.trim()
                        require(prompt.isNotEmpty()) { "视频描述为空" }
                        val bytes = generator.generateVideo(session, call, prompt, verify = ::verify)
                        call.emitMedia(bytes, "video/mp4")
                        "视频已生成，将随本条回复提交至原会话。仅当用户另要说明或文案时附上所需文字，否则直接结束回复。"
                    }
                    val apiSnapshot = invocationApiSnapshot
                    if (apiSnapshot != null) AiApiTools.register(registry, apiStore.profiles(), mediaDirectory,
                            java.io.File(app.filesDir, "x-ai-files"), call, {
                                verify(); check(apiSnapshot == apiStore.snapshot()) { "接口工具配置已变化" }
                            }, request = target.authored.joinToString(" ")) { media ->
                        require(generatedMedia.size < MAX_REPLY_MEDIA) { "本条回复最多附带 $MAX_REPLY_MEDIA 个媒体" }
                        generatedMedia.add(media)
                    }
                    call.searchSupport = searchSupport
                    call.toolRegistry = registry
                    val online = !registry.isEmpty
                    fun respond(text: String) = generator.generate(generation, call, task, text, replyPrompt,
                            images = attach, tools = online, verify = ::verify)
                    run {
                        if (attach.isNotEmpty()) {
                            report("正在查看图片")
                            com.x.core.XLog.i("X/AI", "附图请求：model=${generation.resolved.model.id} images=${attach.size} omitted=${imagesSelected.omitted.size} bytes=${attach.sumOf { it.size }}")
                        }
                        val generated = try {
                            respond(input)
                        } catch (error: AiContextLimitException) {
                            if (call.toolsExecuted || call.hasMedia()) throw error
                            val compact = plan.render(imageNotes, compact = true)
                            val turns = plan.turns(compact = true)
                            if (compact == input && turns == call.replyTurns) throw error
                            call.replyTurns = turns
                            verify()
                            report("正在缩短聊天背景")
                            respond(compact)
                        }
                        AiText.replyBody(generated, target)
                    }
                }
            }
            check(owner == account() && enabled(task) && generation.snapshot == store.snapshot()) { "账号、开关或接口配置已变化，本次结果已取消" }
            call.check()
            if (task == AiTask.REPLY && generatedMedia.isNotEmpty()) {
                val attachments = generatedMedia.map { media ->
                    val voice = if (media.kind == ApiKind.AUDIO) ApiAudioCodec.convert(media.file,
                            java.io.File(mediaDirectory, "voice-${java.util.UUID.randomUUID()}").apply { mkdirs() }, context.loader, ::verify) { _, _ -> } else null
                    AiReplyMedia.Attachment(media, voice)
                }
                verify(); check(generation.snapshot == store.snapshot())
                val snapshot = invocationApiSnapshot
                check(snapshot == null || snapshot == apiStore.snapshot()) { "接口工具配置已变化" }
                call.attach(replyMedia.publish(AiReplyMedia.Key(owner, talker, requireNotNull(reply).latest.id),
                        AiReplyMedia.Bundle(mediaDirectory, attachments, snapshot)))
                published = true
            }
            AiGenerationOutcome(generation, result, stats)
            } finally { if (!published) mediaDirectory.deleteRecursively() }
        }) { response ->
            callback(response.mapCatching { outcome ->
                call.check()
                check(owner == account() && enabled(task) && outcome.session.snapshot == store.snapshot()) { "账号、开关或接口配置已变化，本次结果已取消" }
                if (task == AiTask.SUMMARY) XDiagnostics.hit(context.diagnostics, WeChatFeatures.AI_SUMMARY.id)
                outcome.stats?.let(statistics)
                outcome.text
            }.onFailure { error -> recordSummaryFailure(task, error) })
        }
    }

    /** 聊天总结的接口侧失败计入失败次数；账号、开关、时段或取消不算失败。 */
    private fun recordSummaryFailure(task: AiTask, error: Throwable) {
        if (task != AiTask.SUMMARY) return
        var cause: Throwable? = error
        while (cause != null) {
            if (cause is CancellationException) return
            val message = cause.message.orEmpty()
            if (message.contains("已变化") || message.contains("已取消") || message.contains("没有可读取") ||
                    message.startsWith("请")) return
            val next = cause.cause
            cause = if (next === cause) null else next
        }
        XDiagnostics.serviceFailure(WeChatFeatures.AI_SUMMARY.id)
    }

    fun sendResult(owner: String, talker: String, text: String, callback: (Result<Boolean>) -> Unit): AiCancellation =
            sendText(owner, talker, text, AiTask.SUMMARY, callback)

    fun sendText(owner: String, talker: String, text: String, task: AiTask?, callback: (Result<Boolean>) -> Unit,
                 allowed: () -> Boolean = { true }): AiCancellation =
            work.submit(block = {
                check(allowed() && owner == account() && owner.isNotBlank() && (task == null || enabled(task))) { "账号或功能开关已变化" }
                check(text.isNotBlank() && text.length <= 20_000) { "文字为空或过长" }
                check(messages.aiConversationAllowed(owner, talker)) { "原会话已不可用" }
                VoiceHostSend.onHost {
                    check(allowed() && owner == account() && (task == null || enabled(task))) { "账号或功能开关已变化" }
                    check(com.x.feature.wechat.WeChatTextChannel.ready()) { "文本发送队列尚未就绪" }
                    com.x.feature.wechat.WeChatTextChannel.send(talker, text)
                }
            }, callback = callback)

    /** 多张聊天图片并行压缩，按原顺序返回结果。 */
    private fun readReplyImages(images: List<AiReplyImages.Source>, verify: () -> Unit): List<ByteArray?> {
        if (images.size < 2) return images.map { image ->
            AiImageFiles.read(image.digest, image.path, imagePaths::resolve, imageCache, verify)
        }
        val pool = Executors.newFixedThreadPool(minOf(4, images.size)) { runnable ->
            Thread(runnable, "X-AI-image").apply { isDaemon = true }
        }
        try {
            val futures = images.map { image -> pool.submit(java.util.concurrent.Callable {
                verify()
                AiImageFiles.read(image.digest, image.path, imagePaths::resolve, imageCache, verify)
            }) }
            return futures.map { future ->
                try { future.get() }
                catch (error: java.util.concurrent.ExecutionException) { throw error.cause ?: error }
                catch (_: InterruptedException) {
                    futures.forEach { it.cancel(true) }
                    Thread.currentThread().interrupt()
                    throw CancellationException()
                }
            }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun xmlText(text: String): String = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    fun sendImageResult(owner: String, talker: String, activity: android.app.Activity, source: java.io.File,
                        callback: (Result<Boolean>) -> Unit): AiCancellation = work.submit(block = {
        check(owner.isNotBlank() && owner == account() && enabled(AiTask.SUMMARY)) { "账号或功能开关已变化" }
        check(messages.aiConversationAllowed(owner, talker)) { "原会话已不可用" }
        check(source.isFile && source.length() > 0) { "总结图片已失效，请切回文字重新生成图片" }
        val directory = java.io.File(app.cacheDir, "x-summary-send").apply { check(mkdirs() || isDirectory) }
        directory.listFiles()?.filter { it.name.endsWith(".png") && it.lastModified() < System.currentTimeMillis() - 86_400_000 }
                ?.forEach { it.delete() }
        val image = java.io.File(directory, "${java.util.UUID.randomUUID()}.png")
        try {
            source.inputStream().use { input -> image.outputStream().use { input.copyTo(it) } }
            val submitted = VoiceHostSend.onHost {
                check(owner == account() && enabled(AiTask.SUMMARY)) { "账号或功能开关已变化" }
                check(messages.aiConversationAllowed(owner, talker)) { "原会话已不可用" }
                RepeatLogic.sendImage(activity, talker, image)
            }
            if (!submitted) image.delete()
            submitted
        } catch (error: Exception) { image.delete(); throw error }
    }, callback = callback)

    fun cancel() {
        replies.cancelAll()
        work.cancelAll()
        replyWork.cancelAll()
        replyMedia.clear()
        imageCache.clear()
        memory.clear()
        replySession.restart()
    }

    fun clearSummaryCache() { summaryCache.clear() }

    fun close() { stopObservingAccount(); replies.cancelAll(); memory.clear(); origins.clear(); replyMedia.clear(); clearSummaryCache(); imageCache.clear(); replyObservers.clear(); work.close(); replyWork.close(); timer.shutdownNow() }
}
