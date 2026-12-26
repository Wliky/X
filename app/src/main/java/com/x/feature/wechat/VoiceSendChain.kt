package com.x.feature.wechat

import android.app.Activity
import android.content.Intent
import com.x.config.ConfigSource
import com.x.config.XConfig
import com.x.config.XSettings
import com.x.core.Reflect
import com.x.core.XLog
import com.x.diagnostics.FeatureCapability
import com.x.feature.FeatureContext
import io.github.libxposed.api.XposedInterface
import java.io.FileInputStream
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.Executors

private const val TAG = "X/RepeatMessage"
private const val EXTRA_SILENT = "x_silent_repeat"
private const val HOOK_ID = "x.repeat_message.native_voice_forward"
private const val MSG_RETRANSMIT_UI = "com.tencent.mm.ui.transmit.MsgRetransmitUI"
private val VOICE_LENGTH_ATTR = Regex("voicelength\\s*=\\s*\"(\\d+)\"")
private val VOICE_LENGTH_TAG = Regex("<voicelength>\\s*(\\d+)\\s*</voicelength>")

/** 原生语音转发结果接管与分步语音发送链。 */
object VoiceSendChain {

    @Volatile
    private var host: VoiceHostSend? = null
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "X-VoiceSend") }

    /** 绑定语音发送所需的宿主目标。 */
    fun bind(context: FeatureContext) { host = VoiceHostSend(context) }

    /** 安装原生语音转发结果接管钩子。 */
    fun installNativeForwardHook(context: FeatureContext, featureId: String? = null) {
        try {
            bind(context)
            val ui = Reflect.classOf(MSG_RETRANSMIT_UI, context.loader)
            val onActivityResult = ui?.getDeclaredMethod(
                    "onActivityResult",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Intent::class.java
            )
            context.hooks.hook(
                    onActivityResult,
                    XposedInterface.Hooker { chain ->
                        handleForwardResult(
                                chain.getThisObject(),
                                chain.args,
                                { chain.proceed() },
                                context.config
                        )
                    },
                    HOOK_ID
            )
            if (featureId != null) FeatureCapability.clearRuntime(featureId, "原生语音转发")
        } catch (t: Throwable) {
            XLog.w(TAG, "原生语音转发接管未安装：$t")
            if (featureId != null) FeatureCapability.runtimeFailure(featureId, "原生语音转发接管未安装")
        }
    }

    /** 拆分选人结果会话列表。 */
    fun splitTalkers(value: String?): List<String> {
        if (value == null) return emptyList()
        val talkers = ArrayList<String>()
        for (part in value.split(",")) {
            val talker = part.trim()
            if (talker.isNotEmpty() && !talkers.contains(talker)) {
                talkers.add(talker)
            }
        }
        return talkers
    }

    /** 接管判定与语音转发分发。 */
    private fun handleForwardResult(
            self: Any?,
            args: List<Any?>,
            proceed: () -> Any?,
            config: ConfigSource
    ): Any? {
        return VoiceForwardDispatch.run(proceed, claim@{
            val activity = self as? Activity ?: return@claim null
            if (!enabled(config, Origin.CHAT)) return@claim null
            val launch = activity.getIntent()
            if (launch == null || launch.getIntExtra("Retr_Msg_Type", -1) != 7 ||
                    launch.getBooleanExtra(EXTRA_SILENT, false)) {
                return@claim null
            }
            if (args.size < 3 || (args[1] as? Number)?.toInt() != Activity.RESULT_OK ||
                    args[2] !is Intent) {
                return@claim null
            }
            val result = args[2] as Intent
            val talkers = splitTalkers(convUser(result))
            var fileName = launch.getStringExtra("Retr_File_Name")
            if (fileName == null || fileName.isEmpty()) {
                fileName = launch.getStringExtra("Retr_file_name")
            }
            val content = launch.getStringExtra("Retr_Msg_content")
            if (talkers.isEmpty() || fileName == null || fileName.isEmpty()) {
                return@claim { UiSupport.toast(activity, "语音转发参数不完整") }
            }
            val source = fileName
            val action: () -> Unit = {
                var pending = talkers.size
                var allQueued = true
                for (talker in talkers) {
                    enqueue(activity, talker, source, voiceLength(content), false, config, Origin.CHAT, true) { queued ->
                        allQueued = allQueued && queued
                        pending--
                        if (pending == 0 && allQueued) activity.finish()
                    }
                }
            }
            action
        }, { XLog.w(TAG, "原生语音转发接管失败：${it.javaClass.simpleName}") })
    }

    /** 读取选人结果会话串。 */
    private fun convUser(intent: Intent?): String {
        if (intent == null) return ""
        try {
            val raw = intent.getStringExtra("Select_Conv_User")
            if (raw != null) return raw
        } catch (_: Throwable) {
        }
        try {
            val list = intent.getStringArrayListExtra("Select_Conv_User")
            if (list != null) return list.joinToString(",")
        } catch (_: Throwable) {
        }
        return ""
    }

    /** 提取语音时长毫秒。 */
    private fun voiceLength(content: String?): Int {
        if (content == null || content.isEmpty()) return 0
        for (pattern in arrayOf(VOICE_LENGTH_ATTR, VOICE_LENGTH_TAG)) {
            val match = pattern.find(content) ?: continue
            val value = match.groupValues.getOrNull(1)?.toIntOrNull()
            if (value != null) return value
        }
        val text = if (content.endsWith("\n")) {
            content.substring(0, content.length - 1)
        } else {
            content
        }
        val parts = text.split(":")
        if (parts.size >= 2) {
            return parts[parts.size - 2].trim().toIntOrNull() ?: 0
        }
        return 0
    }

    /** 识别语音逻辑前缀。 */
    private fun voicePrefix(source: String?): String {
        if (source == null || source.isEmpty()) return "amr_"
        for (prefix in arrayOf("amr_", "silk_", "spx_", "opus_")) {
            if (source.startsWith(prefix)) return prefix
        }
        try {
            FileInputStream(source).use { input ->
                val head = ByteArray(16)
                val read = input.read(head)
                if (read > 0) {
                    val magic = String(head, 0, read, StandardCharsets.ISO_8859_1)
                    if (magic.contains("#!SILK")) return "silk_"
                    if (magic.contains("#!AMR")) return "amr_"
                    if (magic.contains("#!OPUS")) return "opus_"
                    if (magic.contains("#!SPX") || magic.contains("#!Speex")) return "spx_"
                }
            }
        } catch (_: Throwable) {
        }
        val lower = source.lowercase(Locale.ROOT)
        if (lower.endsWith(".silk") || lower.endsWith(".slk")) return "silk_"
        if (lower.endsWith(".spx") || lower.endsWith(".speex")) return "spx_"
        if (lower.endsWith(".opus")) return "opus_"
        return "amr_"
    }

    /** 计算写入 voiceinfo 的时长。 */
    private fun voiceSendLength(config: ConfigSource?, sourceLength: Int): Int {
        if (config == null ||
                !FeatureSwitch.on(config, XConfig.KEY_FAKE_VOICE_DURATION, false) ||
                !config.getBoolean(XSettings.KEY_FAKE_VOICE_DURATION_APPLY_FORWARD, false)) {
            return sourceLength
        }
        val fake = config.getString(
                XSettings.KEY_FAKE_VOICE_DURATION_MS,
                XSettings.DEFAULT_FAKE_VOICE_DURATION_MS.toString()
        ).toIntOrNull() ?: return sourceLength
        XLog.i(TAG, "复读/转发使用伪造语音时长：${fake}ms（源 ${sourceLength}ms）")
        return fake
    }

    internal enum class Origin { CHAT, FAVORITE, REPEAT }

    internal fun enabled(config: ConfigSource?, origin: Origin): Boolean {
        if (config == null) return false
        return when (origin) {
            Origin.REPEAT -> FeatureSwitch.on(config, XConfig.KEY_REPEAT_MESSAGE, false)
            Origin.CHAT -> FeatureSwitch.on(config, XConfig.KEY_VOICE_FORWARD, false) &&
                    config.getBoolean(XSettings.KEY_CHAT_VOICE_FORWARD, true)
            Origin.FAVORITE -> FeatureSwitch.on(config, XConfig.KEY_VOICE_FORWARD, false) &&
                    config.getBoolean(XSettings.KEY_FAVORITE_VOICE_FORWARD, true)
        }
    }

    /** 后台复制收藏语音，回调报告宿主队列是否明确接收。 */
    fun sendVoiceFile(
            activity: Activity?,
            talker: String?,
            sourcePath: String?,
            length: Int,
            config: ConfigSource?,
            onQueued: (Boolean) -> Unit = {}
    ) {
        if (activity == null || talker.isNullOrEmpty() || sourcePath.isNullOrEmpty()) {
            onQueued(false)
            return
        }
        enqueue(activity, talker, sourcePath, length, true, config, Origin.FAVORITE, true, onQueued)
    }

    /** 复读语音；返回值表示后台任务已接收。 */
    fun repeatVoice(
            activity: Activity?,
            info: ChatBinding.MessageInfo?,
            config: ConfigSource?
    ): Boolean {
        if (activity == null || info == null) return false
        val talker = info.talker
        if (talker.isNullOrEmpty()) {
            UiSupport.toast(activity, "语音会话不可用")
            return false
        }
        return enqueue(activity, talker, info.imgPath.orEmpty(), voiceLength(info.content),
                false, config, Origin.REPEAT, false) {}
    }

    private fun enqueue(
            activity: Activity, talker: String, source: String, length: Int, fromFile: Boolean,
            config: ConfigSource?, origin: Origin, notifySuccess: Boolean, onQueued: (Boolean) -> Unit
    ): Boolean {
        val api = host
        val account = runCatching { VoiceHostSend.onHost { api?.account().orEmpty() } }.getOrDefault("")
        if (api == null || account.isEmpty() || source.isEmpty() || !enabled(config, origin)) {
            UiSupport.toast(activity, "语音发送未启动")
            onQueued(false)
            return false
        }
        return try {
            worker.execute {
                val outcome = try {
                    val prefix = voicePrefix(source)
                    val work = VoiceHostSend.onHost {
                        var duration = length
                        if (!fromFile && duration <= 0) duration = api.duration(source)
                        if (!fromFile && duration in 1..999) duration *= 1000
                        check(duration > 0) { "语音时长不可用" }
                        val sendLength = voiceSendLength(config, duration)
                        check(sendLength > 0) { "语音发送时长不可用" }
                        api.prepare(account, talker, source, prefix, sendLength, fromFile) { enabled(config, origin) }
                    }
                    VoiceSendOperation.run(work)
                } catch (error: Throwable) {
                    VoiceSendOperation.Result(VoiceSendOperation.Stage.READY, error = error)
                }
                XLog.i(TAG, "语音提交：来源=$origin，阶段=${outcome.stage}，资源=${outcome.recovery}，错误=${outcome.error?.javaClass?.simpleName.orEmpty()}")
                VoiceHostSend.onHost {
                    val sameAccount = runCatching { api.account() == account }.getOrDefault(false)
                    if (sameAccount) {
                        if (outcome.queued && notifySuccess) UiSupport.toast(activity, "已提交发送")
                        else if (!outcome.queued) UiSupport.toast(activity, when (outcome.recovery) {
                            VoiceSendOperation.Recovery.MARKED_FAILED -> "语音提交失败，可在聊天中重试"
                            VoiceSendOperation.Recovery.RETAINED -> "语音提交失败，资源已保留"
                            else -> "语音发送未完成"
                        })
                    }
                    onQueued(outcome.queued && sameAccount)
                }
            }
            true
        } catch (error: Throwable) {
            XLog.w(TAG, "语音任务未接收：${error.javaClass.simpleName}")
            UiSupport.toast(activity, "语音发送未启动")
            onQueued(false)
            false
        }
    }
}
