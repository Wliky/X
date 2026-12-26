package com.x.feature.wechat

import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.View
import com.x.config.ConfigSource
import com.x.config.XConfig
import com.x.config.XSettings
import com.x.core.XLog
import com.x.diagnostics.FeatureCapability
import com.x.feature.Feature
import com.x.feature.FeatureContext
import com.x.feature.FeatureRegistry
import com.x.feature.FeatureSpec

private const val TAG = "X/VoiceForward"
private const val MENU_FORWARD = 0x7201
private const val MENU_SAVE = 0x7202
private const val TITLE_FORWARD = "转发"
private const val TITLE_SAVE = "保存"
private const val MSG_RETRANSMIT_UI = "com.tencent.mm.ui.transmit.MsgRetransmitUI"

/** 语音转发保存：聊天长按菜单转发语音、保存为 MP3。 */
class VoiceForwardFeature : Feature {

    /** 功能元数据。 */
    override val spec: FeatureSpec = FeatureRegistry.find("voice_forward")!!

    /** 登记语音菜单动作。 */
    override fun install(context: FeatureContext) {
        val config = context.config
        val loader = context.loader
        ChatMenuHost.register(
                context,
                ChatMenuAction(
                        id = MENU_FORWARD,
                        title = TITLE_FORWARD,
                        key = XConfig.KEY_VOICE_FORWARD,
                        diagId = spec.id,
                        iconNames = MenuIcons.names(MenuIcons.ICON_SHARE),
                        iconKind = MenuIconKind.SHARE,
                        moveBefore = "收藏",
                        accepts = { info -> VoiceForwardLogic.isVoice(info) && forwardOn(config) },
                        run = { view, _, info -> forward(view, info) }
                )
        )
        ChatMenuHost.register(
                context,
                ChatMenuAction(
                        id = MENU_SAVE,
                        title = TITLE_SAVE,
                        key = XConfig.KEY_VOICE_FORWARD,
                        diagId = spec.id,
                        iconNames = MenuIcons.names(MenuIcons.ICON_DOWNLOAD),
                        iconKind = MenuIconKind.DOWNLOAD,
                        moveAfter = "复读",
                        fallbackToFront = true,
                        accepts = { info -> VoiceForwardLogic.isVoice(info) && saveOn(config) },
                        run = { view, _, info -> save(view, info, loader) }
                )
        )
        ChatMenuHost.install(context)
        VoiceSendChain.installNativeForwardHook(context, spec.id)
        // 收藏语音同一开关下的另一处入口，跟着本功能一起装配。
        FavoriteVoiceFeature().install(context)
        FeatureCapability.clearRuntime(spec.id, "语音")
        XLog.d(TAG, "语音转发保存已接管聊天与收藏菜单")
    }

    private fun forward(view: View?, info: ChatBinding.MessageInfo?): Boolean {
        val context = view?.context ?: return false
        if (info == null || info.imgPath.isNullOrEmpty() || info.msgId <= 0L) {
            UiSupport.toast(context, "语音转发参数不完整")
            return false
        }
        return try {
            val intent = Intent()
            intent.setClassName(context.packageName, MSG_RETRANSMIT_UI)
            intent.addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
            if (UiSupport.activityOf(view) == null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            intent.putExtra("Retr_MsgQuickShare", false)
            intent.putExtra("Retr_Msg_Type", 7)
            intent.putExtra("Retr_Msg_Id", info.msgId)
            intent.putExtra("Retr_MsgTalker", info.talker.orEmpty())
            intent.putExtra("Retr_Msg_content", info.content.orEmpty())
            intent.putExtra("Retr_File_Name", info.imgPath)
            intent.putExtra("Edit_Mode_Sigle_Msg", true)
            intent.putExtra("Retr_MsgFromScene", 2)
            intent.putExtra("Retr_go_to_chattingUI", false)
            intent.putExtra("Retr_start_where_you_are", true)
            intent.putExtra("Retr_show_success_tips", false)
            context.startActivity(intent)
            FeatureCapability.clearRuntime(spec.id, "语音转发")
            true
        } catch (t: Throwable) {
            XLog.w(TAG, "语音转发失败：${t.message}")
            FeatureCapability.runtimeFailure(spec.id, "语音转发失败")
            false
        }
    }

    private fun save(view: View?, info: ChatBinding.MessageInfo?, loader: ClassLoader?): Boolean {
        val context = view?.context ?: return false
        val imagePath = info?.imgPath
        if (imagePath.isNullOrEmpty()) {
            UiSupport.toast(context, "找不到语音源文件")
            return false
        }
        val app = context.applicationContext ?: context
        val main = Handler(Looper.getMainLooper())
        Thread({
            try {
                val output = VoicePathSupport.saveAsMp3OrThrow(app, loader, imagePath)
                FeatureCapability.clearRuntime(spec.id, "语音保存")
                XLog.i(TAG, "语音已保存：${output.name}")
                main.post { UiSupport.toast(context, "已保存：" + output.absolutePath) }
            } catch (t: Throwable) {
                XLog.e(TAG, "保存语音失败", t)
                FeatureCapability.runtimeFailure(spec.id, "语音保存失败")
                main.post {
                    UiSupport.toast(context, "语音保存失败：" + UiSupport.rootMessage(t))
                }
            }
        }, "X-VoiceSave").start()
        return true
    }

    private fun forwardOn(config: ConfigSource): Boolean =
            config.getBoolean(XSettings.KEY_CHAT_VOICE_FORWARD, true)

    private fun saveOn(config: ConfigSource): Boolean =
            config.getBoolean(XSettings.KEY_CHAT_VOICE_SAVE, true)
}

/** 语音消息判定。 */
object VoiceForwardLogic {

    /** 是否为语音消息。 */
    fun isVoice(info: ChatBinding.MessageInfo?): Boolean =
            info != null && isVoiceType(info.type)

    /** 是否为语音消息类型。 */
    fun isVoiceType(type: Int): Boolean = (type and 0xFFFF) == 34
}
