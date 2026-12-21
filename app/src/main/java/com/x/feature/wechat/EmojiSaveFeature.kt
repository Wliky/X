package com.x.feature.wechat

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Toast
import com.x.config.XConfig
import com.x.core.XLog
import com.x.feature.Feature
import com.x.feature.FeatureContext
import com.x.feature.FeatureRegistry
import com.x.feature.FeatureSpec

private const val TAG = "X/EmojiSave"
private const val MENU_EMOJI_SAVE = 0x584D454D
private const val TITLE_SAVE = "保存"

/** 保存表情包：长按表情消息把表情解码成图片存到相册。 */
class EmojiSaveFeature : Feature {

    /** 功能元数据。 */
    override val spec: FeatureSpec = FeatureRegistry.find("emoji_save")!!

    /** 登记表情保存菜单动作。 */
    override fun install(context: FeatureContext) {
        val loader = context.loader
        ChatMenuHost.register(
                context,
                ChatMenuAction(
                        id = MENU_EMOJI_SAVE,
                        title = TITLE_SAVE,
                        key = XConfig.KEY_EMOJI_SAVE,
                        diagId = spec.id,
                        iconNames = MenuIcons.names(MenuIcons.ICON_DOWNLOAD),
                        iconKind = MenuIconKind.DOWNLOAD,
                        reuseTitle = TITLE_SAVE,
                        moveAfter = "复读",
                        fallbackToFront = true,
                        accepts = { info -> EmojiSaveLogic.accepts(info) },
                        run = { view, _, info -> EmojiSaveLogic.save(view, info, loader) }
                )
        )
        ChatMenuHost.install(context)
    }
}

/** 表情读取与落盘。 */
object EmojiSaveLogic {

    private val main = Handler(Looper.getMainLooper())

    /** 是否为表情消息。 */
    fun accepts(info: ChatBinding.MessageInfo?): Boolean {
        if (info == null) return false
        return info.type and 0xFFFF == 47
    }

    /** 解密表情并保存，返回是否已接受这次保存。 */
    fun save(view: View?, info: ChatBinding.MessageInfo?, loader: ClassLoader): Boolean {
        if (!accepts(info)) return false
        val context = view?.context ?: return false
        val app = context.applicationContext ?: context
        val imgPath = info?.imgPath
        val content = info?.content
        XLog.i(TAG, "开始保存表情：路径长度 ${imgPath?.length ?: 0} 类型 ${info?.type}")
        Thread({
            val path = EmojiSaveSupport.save(app, loader, imgPath, content)
            toast(app, path)
        }, "X-EmojiSave").start()
        return true
    }

    private fun toast(context: Context, path: String?) {
        val text = if (path.isNullOrEmpty()) "表情保存失败" else "表情已保存：" + path
        main.post {
            try {
                UiSupport.toast(context, text, Toast.LENGTH_LONG)
            } catch (_: Throwable) {
            }
        }
    }
}
