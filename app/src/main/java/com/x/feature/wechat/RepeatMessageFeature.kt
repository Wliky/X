package com.x.feature.wechat

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.View
import com.x.config.ConfigSource
import com.x.config.XConfig
import com.x.core.Reflect
import com.x.core.XLog
import com.x.diagnostics.FeatureCapability
import com.x.feature.Feature
import com.x.feature.FeatureContext
import com.x.feature.FeatureRegistry
import com.x.feature.FeatureSpec
import io.github.libxposed.api.XposedInterface

private const val TAG = "X/RepeatMessage"
private const val MSG_RETRANSMIT_UI = "com.tencent.mm.ui.transmit.MsgRetransmitUI"
private const val EXTRA_SILENT = "x_silent_repeat"
private const val TRANSPARENT_HOOK_ID = "x.repeat_message.transparent"
private const val DISMISS_DELAY_MS = 8_000L
private val VIDEO_LENGTH = Regex("<length>\\s*(\\d+)\\s*</length>")

/** 长按复读：长按消息在会话里再发一次。 */
class RepeatMessageFeature : Feature {

    /** 功能元数据。 */
    override val spec: FeatureSpec = FeatureRegistry.find("repeat_message")!!

    /** 登记复读菜单动作与转发页透明化钩子。 */
    override fun install(context: FeatureContext) {
        VoiceSendChain.bind(context)
        val config = context.config
        ChatMenuHost.register(
                context,
                ChatMenuAction(
                        id = MENU_ITEM_ID,
                        title = "复读",
                        key = XConfig.KEY_REPEAT_MESSAGE,
                        diagId = spec.id,
                        iconKind = MenuIconKind.REPEAT,
                        moveToFront = true,
                        accepts = { info -> RepeatLogic.accepts(info) },
                        run = { view, _, info -> RepeatLogic.perform(view, info, config) }
                )
        )
        ChatMenuHost.install(context)
        RepeatTransparentHook.install(context)
        MessageSwipe(context).install()
        FeatureCapability.clearRuntime(spec.id, "复读")
    }

    companion object {
        /** 菜单项 id，微信自己的菜单不会占用这个值；修改聊天记录用它判断排序。 */
        const val MENU_ITEM_ID = 0x584D5250
    }
}

/** 复读类型判定与投放。 */
object RepeatLogic {

    /** 是否为可复读的消息。 */
    fun accepts(info: ChatBinding.MessageInfo?): Boolean {
        if (info == null) return false
        val base = info.type and 0xFFFF
        if (base >= 10000) return false
        if (base == 1 && contentOf(info).isBlank()) return false
        return retransmitType(info) >= 0
    }

    /**
     * 微信转发页的重发分支编号，跟消息 type 不是一套编码。
     *
     * 名片（42）刻意不映射：它不走 `MsgRetransmitUI`，content 也不是 appmsg，
     * 硬塞 2 会被当成空 appmsg 发出去（红色感叹号）。微信自己的「发送给朋友」
     * 走的是 `SendCardUI`，参数未实证，先不给菜单。
     */
    fun retransmitType(info: ChatBinding.MessageInfo?): Int {
        if (info == null) return -1
        return when (info.type and 0xFFFF) {
            1 -> 4
            3 -> 0
            34 -> 7
            43 -> 1
            62 -> 11
            47 -> 5
            48 -> 9
            49 -> appMsgRetransmitType(info.content)
            else -> -1
        }
    }

    /**
     * 卡片类统一按 2 转发，合并转发走 10。
     * 默认放开：微信能给转发菜单的卡片都允许复读，只排除它自己也不给转发的转账、红包。
     */
    fun appMsgRetransmitType(content: String?): Int {
        val subtype = MessageXml.appMsgSubtype(content)
        if (subtype < 0) return -1
        return when (subtype) {
            19, 24 -> 10
            2000, 2001, 2011 -> -1
            else -> 2
        }
    }

    /** 视频时长（秒），取不到返回 0。 */
    fun videoLength(content: String?): Int {
        if (content.isNullOrEmpty()) return 0
        return VIDEO_LENGTH.find(content)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
    }

    /** 去掉群聊前缀，保留消息本体（引用消息是 XML）。 */
    fun contentOf(info: ChatBinding.MessageInfo?): String =
            ChatBinding.stripSenderPrefix(info?.content)

    /** 发起复读。 */
    fun perform(view: View?, info: ChatBinding.MessageInfo?, config: ConfigSource?): Boolean {
        if (info == null || !accepts(info)) return false
        val activity = UiSupport.activityOf(view) ?: return false
        val base = info.type and 0xFFFF
        if (base == 34) {
            VoiceSendChain.repeatVoice(activity, info, config)
            return true
        }
        if (base == 49 && MessageXml.appMsgSubtype(info.content) == 57) {
            QuoteReplay.repeat(activity, info.talker, contentOf(info))
            return true
        }
        val type = retransmitType(info)
        val intent = sendIntent(activity, info.talker.orEmpty(), type)
        intent.putExtra("Retr_Msg_Id", info.msgId)
        intent.putExtra("Retr_Msg_content", contentOf(info))
        if (!info.imgPath.isNullOrEmpty()) intent.putExtra("Retr_File_Name", info.imgPath)
        intent.putExtra("Retr_MsgFromScene", if (base == 49) 1 else 2)
        val length = videoLength(info.content)
        if (length > 0) intent.putExtra("Retr_length", length)
        val decor = activity.window?.decorView
        if (decor == null) {
            start(activity, intent)
        } else {
            // 等长按菜单收起、列表取消按下态后再跳，避免消息一直保持选中观感。
            decor.postDelayed({ start(activity, intent) }, 120L)
        }
        XLog.i(TAG, "复读已发起：消息号 ${info.msgId}，类型 ${info.type}，重发类型 $type")
        return true
    }

    private fun start(activity: Activity, intent: Intent) {
        try {
            activity.startActivity(intent)
            FeatureCapability.clearRuntime(WeChatFeatures.REPEAT_MESSAGE.id, "复读启动")
        } catch (throwable: Throwable) {
            XLog.w(TAG, "复读启动失败：$throwable")
            FeatureCapability.runtimeFailure(WeChatFeatures.REPEAT_MESSAGE.id, "复读启动失败")
            UiSupport.toast(activity, "复读启动失败")
        }
    }

    /** 将本地图片交给微信的原会话快速发送通道。 */
    internal fun sendImage(activity: Activity, talker: String, file: java.io.File): Boolean {
        if (activity.isFinishing || activity.isDestroyed || talker.isBlank() || !file.isFile || file.length() <= 0) return false
        val intent = sendIntent(activity, talker, 0).apply {
            putExtra("Retr_File_Name", file.absolutePath)
            putExtra("Retr_Compress_Type", 0)
            putExtra("Retr_Scene", 0)
            putExtra("Retr_MsgFromScene", 2)
        }
        return try { activity.startActivity(intent); true } catch (_: Exception) { false }
    }

    /** 多张图片一次交给微信原生转发页合并展示；单张仍走单图发送。 */
    internal fun sendImages(activity: Activity, talker: String, files: List<java.io.File>): Boolean {
        if (files.isEmpty()) return false
        if (files.size == 1) return sendImage(activity, talker, files.first())
        if (activity.isFinishing || activity.isDestroyed || talker.isBlank()) return false
        if (files.any { !it.isFile || it.length() <= 0 }) return false
        val intent = sendIntent(activity, talker, 0).apply {
            putExtra("Retr_File_Name", files.first().absolutePath)
            putExtra("Retr_File_Path_List", ArrayList(files.map { it.absolutePath }))
            putExtra("Retr_Compress_Type", 0)
            putExtra("Retr_Scene", 0)
            putExtra("Retr_MsgFromScene", 2)
        }
        return try { activity.startActivity(intent); true } catch (_: Exception) { false }
    }

    /** 将本地视频交给微信的原会话通道，压缩、抽帧与上传都由宿主完成。 */
    internal fun sendVideo(activity: Activity, talker: String, file: java.io.File): Boolean {
        if (activity.isFinishing || activity.isDestroyed || talker.isBlank() || !file.isFile || file.length() <= 0) return false
        val intent = sendIntent(activity, talker, 1).apply {
            putExtra("Retr_File_Name", file.absolutePath)
            putExtra("Retr_Compress_Type", 0)
            putExtra("Retr_Scene", 1)
            putExtra("Retr_MsgFromScene", 2)
            putExtra("Retr_length", seconds(file))
        }
        return try { activity.startActivity(intent); true } catch (_: Exception) { false }
    }

    /** 读视频时长，单位秒；读不到给 0，由宿主自行解析。 */
    private fun seconds(file: java.io.File): Int = try {
        val retriever = android.media.MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            val duration = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull() ?: 0L
            (duration / 1000L).toInt()
        } finally {
            try { retriever.release() } catch (_: Exception) { }
        }
    } catch (_: Throwable) {
        0
    }

    private fun sendIntent(activity: Activity, talker: String, type: Int): Intent = Intent().apply {
        setClassName(activity.packageName, MSG_RETRANSMIT_UI)
        addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
        putExtra("Retr_MsgQuickShare", true)
        putExtra("Select_Conv_User", talker)
        putExtra("Retr_MsgTalker", talker)
        putExtra("custom_send_text", "")
        putExtra("Retr_Msg_Type", type)
        putExtra("Edit_Mode_Sigle_Msg", true)
        putExtra("Retr_show_success_tips", false)
        putExtra("Retr_go_to_chattingUI", false)
        putExtra("Retr_start_where_you_are", true)
        putExtra("scene_from", 17)
        putExtra(EXTRA_SILENT, true)
    }

}

/** 静默复读：把转发页窗口做成全透明，发送完成后由页面自己关闭。 */
object RepeatTransparentHook {

    /** 安装转发页透明化钩子。 */
    fun install(context: FeatureContext) {
        context.hooks.shared("wechat.retransmit.transparent") { hooks -> installShared(context.withHooks(hooks)) }
    }

    private fun installShared(context: FeatureContext) {
        try {
            val ui = Reflect.classOf(MSG_RETRANSMIT_UI, context.loader)
            val onCreate = ui?.getDeclaredMethod("onCreate", Bundle::class.java)
            context.hooks.hook(
                    onCreate,
                    XposedInterface.Hooker { chain ->
                        val activity = chain.getThisObject() as? Activity
                        if (activity == null) {
                            chain.proceed()
                        } else {
                            val silent = activity.intent.getBooleanExtra(EXTRA_SILENT, false)
                            if (silent) transparent(activity)
                            val result = chain.proceed()
                            if (silent) {
                                noTransition(activity)
                                dismissLater(activity)
                            }
                            result
                        }
                    },
                    TRANSPARENT_HOOK_ID
            )
            XLog.d(TAG, "静默转发页已接管")
            FeatureCapability.clearRuntime(WeChatFeatures.REPEAT_MESSAGE.id, "静默转发页")
        } catch (throwable: Throwable) {
            XLog.w(TAG, "静默转发页未安装：$throwable")
            FeatureCapability.runtimeFailure(WeChatFeatures.REPEAT_MESSAGE.id, "静默转发页未安装")
        }
    }

    private fun transparent(activity: Activity) {
        val window = activity.window ?: return
        window.setDimAmount(0f)
        window.setWindowAnimations(0)
        val attributes = window.attributes
        attributes.alpha = 0f
        window.attributes = attributes
    }

    @Suppress("DEPRECATION")
    private fun noTransition(activity: Activity) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            activity.overrideActivityTransition(Activity.OVERRIDE_TRANSITION_OPEN, 0, 0)
            activity.overrideActivityTransition(Activity.OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            activity.overridePendingTransition(0, 0)
        }
    }

    private fun dismissLater(activity: Activity) {
        val decor = activity.window?.decorView ?: return
        decor.postDelayed({
            try {
                if (!activity.isFinishing) {
                    XLog.w(TAG, "静默转发超时，关闭转发页")
                    activity.finish()
                }
            } catch (_: Throwable) {
            }
        }, DISMISS_DELAY_MS)
    }
}
