package com.x.feature

import com.x.adapt.qq.QqTargets
import com.x.adapt.wechat.WeChatSymbols
import com.x.core.Reflect
import com.x.diagnostics.FeatureCapability
import com.x.diagnostics.FeatureCapability.Check
import com.x.host.SettingsEntryInjector
import java.lang.reflect.Modifier

/** 按功能登记的宿主固定名接口检查。 */
internal object FeatureCapabilities {

    class Checks(val required: List<Check> = emptyList(), val optional: List<Check> = emptyList())

    /** 取某个功能需要检查的宿主接口。 */
    fun checks(hostId: String, id: String, context: FeatureContext): Checks = when (hostId) {
        FeatureRegistry.WECHAT -> wechat(id, context)
        FeatureRegistry.QQ -> qq(id, context)
        else -> Checks()
    }

    private fun wechat(id: String, context: FeatureContext): Checks {
        val loader = context.loader
        val storage = Check("消息读写接口") { messageStorage(loader) }
        val quoteSender = Check("引用发送入口") { classPresent(loader, WeChatSymbols.QUOTE_SENDER) }
        val netQueue = Check("网络队列捕获点") { netQueue(context) }
        val voiceSend = Check("语音发送接口") { voiceSend(loader) }
        return when (id) {
            "anti_revoke" -> Checks(optional = listOf(
                    Check("消息存储定位表") { classPresent(loader, WeChatSymbols.SERVICE_LOCATOR) },
                    Check("消息存储工厂") { classPresent(loader, WeChatSymbols.MESSAGE_SERVICE) },
                    Check("消息实体") { classPresent(loader, WeChatSymbols.MESSAGE_ENTITY) }
            ))
            "message_tail" -> Checks(required = listOf(storage), optional = listOf(quoteSender))
            "article_ads", "official_feed_ads" -> Checks(required = listOf(
                    Check("网络响应分发接口") { netSceneDispatch(context) }
            ))
            "real_name_tail" -> Checks(optional = listOf(
                    Check("当前账号") { classPresent(loader, WeChatSymbols.CURRENT_USER) }
            ))
            "group_member_inviter" -> Checks(optional = listOf(storage))
            "group_activity" -> Checks(optional = listOf(storage, quoteSender, netQueue))
            "repeat_message" -> Checks(optional = listOf(
                    Check("转发页") { classPresent(loader, MSG_RETRANSMIT_UI) },
                    quoteSender, voiceSend, voiceCodec(loader)
            ))
            "voice_forward" -> Checks(optional = listOf(
                    Check("转发页") { classPresent(loader, MSG_RETRANSMIT_UI) },
                    voiceSend, voiceCodec(loader)
            ))
            "edit_message" -> Checks(required = listOf(storage))
            "call_media_limit" -> Checks(optional = listOf(
                    Check("通话状态事件") { classPresent(loader, VOIP_EVENT_CLASS) }
            ))
            "fake_location" -> Checks(optional = listOf(
                    Check("定位 SDK 入口") {
                        classPresent(loader, LOCATION_SDK_LISTENER) &&
                                classPresent(loader, LOCATION_SDK_MANAGER)
                    }
            ))
            "remove_moments_ads" -> Checks(required = listOf(
                    Check("广告信息类") {
                        val type = Reflect.classOf(AD_INFO_CLASS, loader)
                        type != null && runCatching {
                            type.getDeclaredConstructor(String::class.java)
                        }.isSuccess
                    }
            ))
            "mini_program_video_ads" -> Checks(optional = listOf(
                    Check("JS Bridge") { classPresent(loader, APP_BRAND_BRIDGE) },
                    Check("小程序 IPC 结果类") { classPresent(loader, PROCESS_RESULT_CLASS) },
                    Check("直播广告结果类") { classPresent(loader, CHANNELS_RESULT_CLASS) }
            ))
            "fake_sns_like", "fake_sns_comment", "fake_sns_forward" -> Checks(optional = listOf(
                    Check("朋友圈对象") { classPresent(loader, SNS_OBJECT) }
            ))
            "ext_device_login" -> Checks(required = listOf(
                    Check("登录确认页") {
                        val type = Reflect.classOf(EXT_LOGIN_ACTIVITY, loader)
                        type != null && type.methods.any { it.name == "initView" && it.parameterCount == 0 }
                    }
            ))
            "game_emoji" -> Checks(required = listOf(
                    Check("表情信息类") { classPresent(loader, EMOJI_INFO) }
            ))
            "fake_balance" -> Checks(required = listOf(
                    Check("零钱金额控件") {
                        classPresent(loader, PAY_MONEY_VIEW) ||
                                classPresent(loader, TICKER_VIEW) ||
                                classPresent(loader, WALLET_CELL_VIEW)
                    }
            ))
            "auto_red_packet", "auto_receive_transfer" -> Checks(required = listOf(netQueue))
            "settings_entry" -> Checks(optional = settingsEntry(loader))
            "ai_chat_summary", "ai_auto_reply" -> Checks(
                    required = listOf(storage, netQueue),
                    optional = listOf(voiceSend)
            )
            "api_message" -> Checks(optional = listOf(storage, voiceSend))
            "wechat_step" -> Checks(optional = listOf(
                    netQueue,
                    Check("插件服务提供者") { WeChatSymbols.pluginServiceAvailable(loader) }
            ))
            "friend_check" -> Checks(
                    required = listOf(storage, netQueue),
                    optional = listOf(Check("主界面") { classPresent(loader, WECHAT_LAUNCHER) })
            )
            "sec_msg" -> Checks(required = listOf(storage))
            "scheduled_send" -> Checks(
                    required = listOf(netQueue, storage),
                    optional = listOf(voiceSend)
            )
            else -> Checks()
        }
    }

    private fun qq(id: String, context: FeatureContext): Checks {
        val loader = context.loader
        val model = Check("QQ 消息模型") { QQ_MODEL.all { classPresent(loader, it) } }
        val grayTip = Check("QQ 灰条接口") {
            QQ_GRAY_TIP.filter { it != QQ_JSON_GRAY_ELEMENT_LEGACY }.all { classPresent(loader, it) }
                    && (classPresent(loader, QQ_JSON_GRAY_ELEMENT) ||
                            classPresent(loader, QQ_JSON_GRAY_ELEMENT_LEGACY))
        }
        val kernel = Check("QQ 内核接口") {
            QQ_KERNEL.all { classPresent(loader, it) }
        }
        return when (id) {
            "qq_anti_recall" -> Checks(
                    required = listOf(model, kernel),
                    optional = listOf(grayTip)
            )
            "qq_message_time" -> Checks(required = listOf(model))
            "qq_repeat" -> Checks(required = listOf(
                    model,
                    kernel,
                    Check("长按菜单项类") { classPresent(loader, QqTargets.MENU_ITEM_CLASS) }
            ))
            "qq_splash_ad" -> Checks(required = listOf(
                    Check("闪屏广告管理器") {
                        val type = Reflect.classOf(QQ_SPLASH_MANAGER, loader)
                        type != null && type.declaredMethods.any { method ->
                            !Modifier.isStatic(method.modifiers) &&
                                    method.parameterCount == 0 &&
                                    android.view.View::class.java.isAssignableFrom(method.returnType)
                        }
                    }
            ))
            "qq_settings_entry" -> Checks(optional = settingsEntry(loader, qq = true))
            else -> Checks()
        }
    }

    private fun messageStorage(loader: ClassLoader): Boolean =
            classPresent(loader, WeChatSymbols.SERVICE_LOCATOR) &&
                    classPresent(loader, WeChatSymbols.MESSAGE_SERVICE) &&
                    classPresent(loader, WeChatSymbols.MESSAGE_ENTITY)

    private fun voiceSend(loader: ClassLoader): Boolean =
            VOICE_SYMBOLS.all { classPresent(loader, it) } && WeChatSymbols.pluginServiceAvailable(loader)

    private fun voiceCodec(loader: ClassLoader): Check = Check("语音转码接口") {
        classPresent(loader, VOICE_SILK_CLASS) || classPresent(loader, VOICE_MP3_CLASS)
    }

    private fun netSceneDispatch(context: FeatureContext): Boolean {
        val dispatch = context.target("net_scene_dispatch") ?: return false
        val params = dispatch.parameterTypes
        return params.size == 3 && params[2].isInterface &&
                params[2].methods.any { it.name == "onGYNetEnd" && it.parameterCount == 6 }
    }

    private fun netQueue(context: FeatureContext): Boolean {
        val queue = context.targetClass("net_scene_queue") ?: return false
        return com.x.feature.wechat.WeChatNetQueue.capturePoints(queue).isNotEmpty()
    }

    private fun settingsEntry(loader: ClassLoader, qq: Boolean = false): List<Check> {
        val classes = if (qq) {
            SettingsEntryInjector.QQ_SETTINGS_UI + SettingsEntryInjector.QQ_SETTINGS_FRAGMENTS
        } else {
            SettingsEntryInjector.WECHAT_SETTINGS_UI
        }
        return listOf(
                Check(if (qq) "QQ 设置页" else "设置页") { classes.any { classPresent(loader, it) } },
                Check(if (qq) "QQ 主界面" else "主界面") {
                    classPresent(loader, if (qq) QQ_SETTING_ME else WECHAT_LAUNCHER)
                }
        )
    }

    private fun classPresent(loader: ClassLoader, name: String): Boolean =
            FeatureCapability.classPresent(loader, name)

    private const val WECHAT_LAUNCHER = "com.tencent.mm.ui.LauncherUI"
    private const val QQ_SETTING_ME = "com.tencent.mobileqq.activity.QQSettingMeActivity"
    private const val MSG_RETRANSMIT_UI = "com.tencent.mm.ui.transmit.MsgRetransmitUI"
    private const val VOIP_EVENT_CLASS = "com.tencent.mm.autogen.events.VoipCheckIsDeviceUsingEvent"
    private const val AD_INFO_CLASS = "com.tencent.mm.plugin.sns.storage.ADInfo"
    private const val LOCATION_SDK_LISTENER = "com.tencent.map.geolocation.sapp.TencentLocationListener"
    private const val LOCATION_SDK_MANAGER = "com.tencent.map.geolocation.sapp.TencentLocationManager"
    private const val APP_BRAND_BRIDGE = "com.tencent.mm.appbrand.commonjni.AppBrandJsBridgeBinding"
    private const val PROCESS_RESULT_CLASS =
            "com.tencent.mm.plugin.appbrand.ipc.AppBrandProxyUIProcessTask\$ProcessResult"
    private const val CHANNELS_RESULT_CLASS =
            "com.tencent.mm.plugin.appbrand.jsapi.channels.OpenChannelsRewardedVideoAdResult"
    private const val EXT_LOGIN_ACTIVITY = "com.tencent.mm.plugin.webwx.ui.ExtDeviceWXLoginUI"
    private const val EMOJI_INFO = "com.tencent.mm.storage.emotion.EmojiInfo"
    private const val PAY_MONEY_VIEW = "com.tencent.mm.plugin.wallet_core.ui.view.WcPayMoneyLoadingView"
    private const val TICKER_VIEW = "com.robinhood.ticker.TickerView"
    private const val WALLET_CELL_VIEW = "com.tencent.mm.plugin.mall.ui.MallWalletSectionCellView"
    private const val SNS_OBJECT = "com.tencent.mm.protocal.protobuf.SnsObject"
    private const val VOICE_SILK_CLASS = "com.tencent.mm.modelvoice.MediaRecorder"
    private const val VOICE_MP3_CLASS = "com.tencent.mm.plugin.appbrand.media.encode.Mp3EncodeJni"

    private val VOICE_SYMBOLS: List<String> = listOf(
                WeChatSymbols.CURRENT_USER, WeChatSymbols.VOICE_INFO, WeChatSymbols.VOICE_FILE,
                WeChatSymbols.VOICE_MESSAGE, WeChatSymbols.VOICE_SCENE, WeChatSymbols.VOICE_STORAGE,
                WeChatSymbols.SEND_QUEUE, WeChatSymbols.SCENE_BASE, WeChatSymbols.QUEUE_IMPL,
                WeChatSymbols.VFS_SERVICE, WeChatSymbols.VFS_CONTEXT, WeChatSymbols.VFS_PATH,
                WeChatSymbols.VFS_FILE, WeChatSymbols.MESSAGE_ENTITY
    )

    private const val QQ_JSON_GRAY_ELEMENT = "com.tencent.qqnt.kernelpublic.nativeinterface.JsonGrayElement"
    private const val QQ_JSON_GRAY_ELEMENT_LEGACY = "com.tencent.qqnt.kernel.nativeinterface.JsonGrayElement"
    private const val QQ_SPLASH_MANAGER = "cooperation.vip.qqbanner.manager.VasADImmersionBannerManager"

    private val QQ_MODEL = listOf(
            "com.tencent.qqnt.kernel.nativeinterface.MsgRecord",
            "com.tencent.qqnt.kernel.nativeinterface.MsgElement",
            "com.tencent.qqnt.kernel.nativeinterface.TextElement",
            "com.tencent.qqnt.kernel.nativeinterface.ElementType"
    )

    private val QQ_KERNEL = listOf(
            "com.tencent.qqnt.kernel.api.IKernelService",
            "com.tencent.qqnt.kernel.nativeinterface.IKernelMsgService",
            "com.tencent.qqnt.kernel.nativeinterface.IQQNTWrapperSession\$CppProxy",
            "mqq.app.AppRuntime",
            "mqq.app.MobileQQ"
    )

    private val QQ_GRAY_TIP = listOf(
            "com.tencent.qqnt.graytips.local.LocalGrayTip\$LocalGrayTipBuilder",
            "com.tencent.qqnt.graytips.local.LocalGrayTip",
            "com.tencent.qqnt.graytips.api.INtGrayTipApi",
            "com.tencent.qqnt.kernel.nativeinterface.JsonGrayMsgInfo",
            "com.tencent.mobileqq.qroute.QRoute",
            "com.tencent.qqnt.kernelpublic.nativeinterface.Contact",
            QQ_JSON_GRAY_ELEMENT_LEGACY
    )
}
