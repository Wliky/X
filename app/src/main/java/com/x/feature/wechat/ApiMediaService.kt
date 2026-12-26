package com.x.feature.wechat

import android.os.Handler
import android.os.Looper
import com.x.ai.AiCancellation
import com.x.ai.AiWorkQueue
import com.x.api.*
import com.x.core.XLog
import com.x.feature.FeatureContext
import com.x.host.SelfAccount
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors

internal object ApiMediaRuntime {
    @Volatile var current: ApiMediaService? = null
        private set
    @Synchronized fun bind(context: FeatureContext): ApiMediaService = current ?: ApiMediaService(context).also { current = it }
    @Synchronized fun reset(service: ApiMediaService) { if (current === service) { service.close(); current = null } }
}

/** 一次接口请求得到的原始结果、目录与配置快照。 */
internal data class ApiMediaResult(val media: ApiMedia, val directory: File, val config: String)

/** 通用接口结果的获取、音频转换与宿主提交。 */
internal class ApiMediaService(private val context: FeatureContext) {
    private val app = requireNotNull(context.appContext).applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val work = AiWorkQueue({ check(main.post(it)) })
    private val triggers = AiWorkQueue({ check(main.post(it)) },
            Executors.newSingleThreadExecutor { Thread(it, "X-Api-trigger").apply { isDaemon = true } })
    private val store = ApiStore(app)
    private val host = VoiceHostSend(context)

    private val stopAccount = SelfAccount.observe(app) { cancel() }
    fun account(): String = SelfAccount.wxid(app)
    fun enabled(): Boolean = context.hooks.isActive && FeatureSwitch.on(context.config, WeChatFeatures.API_MESSAGE.configKey, false)
    private fun verify(owner: String) {
        check(owner.isNotBlank() && owner == account()) { "登录账号已变化，请重新打开" }
        check(enabled()) { "该功能已关闭" }
    }
    fun profiles(callback: (Result<Pair<List<ApiProfile>, String>>) -> Unit): AiCancellation = work.submit(block = {
        store.profiles() to store.defaultId()
    }, callback = callback)

    fun download(owner: String, profile: ApiProfile, inputs: Map<String, String>,
                 progress: (ApiStage) -> Unit, callback: (Result<ApiMediaResult>) -> Unit): AiCancellation {
        val call = ApiCall()
        return work.submit(call, block = {
            verify(owner)
            val snapshot = store.snapshot()
            check(store.profiles().any { it.id == profile.id && it.enabled }) { "接口已停用，请重新选择" }
            val directory = File(app.cacheDir, "$CACHE_DIRECTORY/${UUID.randomUUID()}")
            try {
                val media = call.result(profile, inputs, directory) { stage ->
                    call.check(); verify(owner)
                    main.post { if (enabled() && account() == owner) progress(stage) }
                }
                call.check(); verify(owner)
                check(snapshot == store.snapshot()) { "接口配置已变化，请重新生成" }
                ApiMediaResult(media, directory, snapshot)
            } catch (failure: Throwable) { directory.deleteRecursively(); throw failure }
        }, callback = callback)
    }

    fun convert(owner: String, source: ApiMediaResult, progress: (ApiStage) -> Unit, callback: (Result<ApiAudioCodec.Result>) -> Unit): AiCancellation {
        val call = ApiCall()
        return work.submit(call, block = {
            verify(owner)
            check(source.config == store.snapshot()) { "接口配置已变化，请重新生成" }
            require(source.media.kind == ApiKind.AUDIO) { "接口返回的内容不是音频" }
            val result = ApiAudioCodec.convert(source.media.file, source.directory, context.loader, {
                call.check(); verify(owner)
            }, { text, fraction -> main.post { if (enabled() && account() == owner) progress(ApiStage(text, fraction)) } })
            call.check(); verify(owner)
            check(source.config == store.snapshot()) { "接口配置已变化，请重新生成" }
            result
        }, callback = callback)
    }

    /** 把接口结果提交到原会话：按类型统一复核账号、开关与配置快照，返回结果类型。 */
    fun sendResult(owner: String, talker: String, source: ApiMediaResult, audio: ApiAudioCodec.Result? = null,
                   callback: (Result<ApiKind>) -> Unit): AiCancellation {
        val call = ApiCall()
        return work.submit(call, block = {
            verify(owner); call.check()
            check(talker.isNotBlank()) { "原会话不可用，无法发送" }
            deliver(owner, talker, source.media, source.directory, call, source.config, audio)
            source.media.kind
        }, callback = callback)
    }

    /** 新消息触发的接口调用：按配置顺序依次执行命中的接口，结果按类型发回原会话或保存。 */
    fun triggered(owner: String, talker: String, text: String, group: Boolean, atMe: Boolean) {
        runCatching {
            triggers.submit(onMain = false, block = {
                if (owner.isBlank() || owner != account() || !enabled()) return@submit
                for (profile in store.profiles()) {
                    if (owner != account() || !enabled()) break
                    val matched = ApiTrigger.match(profile, text, group, atMe, talker = talker) ?: continue
                    runCatching { executeTrigger(owner, profile, talker, matched.params) }
                            .onFailure { XLog.w(TAG, "接口「${profile.name}」自动调用失败：${it.message ?: XLog.errorType(it)}") }
                }
            }, callback = {})
        }.onFailure { XLog.w(TAG, "接口触发任务未提交：${it.message ?: XLog.errorType(it)}") }
    }

    /** 是否存在启用了自动触发的接口；按配置快照缓存，没变化时不重复解析。 */
    @Volatile private var triggerCache: Pair<String, Boolean>? = null

    fun hasTrigger(): Boolean {
        val snapshot = store.snapshot()
        triggerCache?.let { if (it.first == snapshot) return it.second }
        val found = runCatching {
            store.profiles().any { it.enabled && it.trigger != ApiTriggerMode.OFF }
        }.getOrDefault(false)
        triggerCache = snapshot to found
        return found
    }

    private fun executeTrigger(owner: String, profile: ApiProfile, talker: String, params: Map<String, String>) {
        verify(owner)
        val call = ApiCall()
        val inputs = ApiTrigger.inputs(profile, params)
        val snapshot = store.snapshot()
        val directory = File(app.cacheDir, "$CACHE_DIRECTORY/${UUID.randomUUID()}")
        var keep = false
        try {
            val media = call.result(profile, inputs, directory) { stage -> call.check(); verify(owner) }
            call.check(); verify(owner)
            keep = deliver(owner, talker, media, directory, call, snapshot)
        } finally { if (!keep) directory.deleteRecursively() }
    }

    /** 按结果类型提交到原会话，返回是否保留下载目录；类型前缀统一在此复核账号与开关。 */
    private fun deliver(owner: String, talker: String, media: ApiMedia, directory: File, call: ApiCall,
                        snapshot: String, audio: ApiAudioCodec.Result? = null): Boolean {
        verify(owner); call.check()
        require(talker.isNotBlank()) { "原会话不可用，无法发送" }
        check(snapshot == store.snapshot()) { "接口配置已变化，请重新生成" }
        return when (media.kind) {
            ApiKind.TEXT -> { sendTriggeredText(owner, talker, media.text.orEmpty()); false }
            ApiKind.IMAGE -> { sendTriggeredImages(owner, talker, media.allFiles()); true }
            ApiKind.VIDEO -> { sendTriggeredMedia(owner, talker, media.file); true }
            ApiKind.CARD -> {
                val card = media.card ?: error("没有可发送的卡片")
                check(MusicCard.send(app, talker, card)) { "卡片未提交" }
                false
            }
            ApiKind.AUDIO -> { sendTriggeredVoice(owner, talker, media, directory, call, audio); false }
            ApiKind.FILE -> true
        }
    }

    private fun sendTriggeredImages(owner: String, talker: String, files: List<File>) {
        val sent = VoiceHostSend.onHost {
            check(owner == account() && enabled()) { "账号或功能开关已变化" }
            val activity = com.x.host.XActivity.current() ?: com.x.host.XActivity.anyAlive()
            activity != null && RepeatLogic.sendImages(activity, talker, files)
        }
        check(sent) { "图片未提交，请在微信中检查原会话" }
    }

    private fun sendTriggeredText(owner: String, talker: String, text: String) {
        check(text.isNotBlank() && text.length <= 20_000) { "文字为空或过长" }
        check(WeChatTextChannel.ready()) { "文本发送通道未就绪" }
        val queued = VoiceHostSend.onHost {
            check(owner == account() && enabled()) { "账号或功能开关已变化" }
            WeChatTextChannel.send(talker, text)
        }
        check(queued) { "文字未提交到发送队列" }
    }

    private fun sendTriggeredMedia(owner: String, talker: String, file: File) {
        check(file.isFile && file.length() > 0) { "媒体文件已失效" }
        val sent = VoiceHostSend.onHost {
            check(owner == account() && enabled()) { "账号或功能开关已变化" }
            val activity = com.x.host.XActivity.current() ?: com.x.host.XActivity.anyAlive()
            activity != null && RepeatLogic.sendVideo(activity, talker, file)
        }
        check(sent) { "媒体未提交，请在微信中检查原会话" }
    }

    private fun sendTriggeredVoice(owner: String, talker: String, media: ApiMedia, directory: File, call: ApiCall,
                                   converted: ApiAudioCodec.Result? = null) {
        val result = converted ?: ApiAudioCodec.convert(media.file, directory, context.loader, { call.check(); verify(owner) }, { _, _ -> })
        verify(owner)
        require(talker.isNotBlank() && result.duration in 1..60_000 && result.silk.isFile) { "语音或原会话已不可用" }
        SilkAudio.frames(result.silk.readBytes())
        val operation = VoiceHostSend.onHost {
            check(owner == account() && enabled()) { "账号或功能开关已变化" }
            check(host.account() == owner) { "宿主账号已变化" }
            host.prepare(owner, talker, result.silk.absolutePath, "silk_", result.duration, true) { owner == account() && enabled() }
        }
        val outcome = VoiceSendOperation.run(operation)
        check(outcome.queued) { outcome.error?.message ?: "语音提交未确认，请在原会话检查，避免重复发送" }
    }

    fun release(source: ApiMediaResult?) {
        if (source == null) return
        val root = File(app.cacheDir, CACHE_DIRECTORY).canonicalFile
        try {
            work.submit(block = {
                val directory = source.directory.canonicalFile
                if (directory.parentFile == root && directory.name.matches(Regex("[a-f0-9-]{36}"))) directory.deleteRecursively()
            }, callback = {})
        } catch (_: IllegalStateException) {
        }
    }
    fun cancel() { work.cancelAll(); triggers.cancelAll() }
    fun close() { stopAccount(); work.close(); triggers.close() }

    companion object {
        private const val TAG = "X/Api"
        const val CACHE_DIRECTORY = "x-api-media"
        const val CACHE_MAX_BYTES = 64L * 1024 * 1024
        const val CACHE_MAX_AGE_MS = 24L * 60 * 60 * 1000
    }
}
