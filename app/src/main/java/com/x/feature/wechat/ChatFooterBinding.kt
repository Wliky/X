package com.x.feature.wechat

import android.view.View
import com.x.feature.FeatureContext
import io.github.libxposed.api.XposedInterface
import java.util.WeakHashMap

/** 输入栏与当前会话的绑定关系。 */
internal object ChatFooterBinding {
    private val rooms = WeakHashMap<Any, String>()

    fun install(context: FeatureContext) {
        val method = requireNotNull(context.target("ai_chat_talker"))
        context.hooks.shared("wechat.chat_footer_room") { hooks ->
            hooks.onRollback { synchronized(rooms) { rooms.clear() } }
            hooks.hook(method, XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                chain.getThisObject()?.let { footer ->
                    val room = chain.getArgs().firstOrNull() as? String ?: ""
                    synchronized(rooms) { rooms[footer] = room }
                }
                result
            }, "x.chat.footer_room")
        }
    }

    fun room(footer: Any?): String? = synchronized(rooms) { rooms[footer] }

    fun visible(root: View): List<View> = synchronized(rooms) {
        rooms.keys.filterIsInstance<View>().filter { it.isShown && it.rootView === root }
    }
}
