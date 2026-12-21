package com.x.feature.wechat

import android.view.View
import com.x.ai.AiRuntime
import com.x.ai.AiTask
import com.x.ai.AiText
import com.x.feature.FeatureContext
import com.x.ui.AiResultOverlay
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/** 聊天加号按钮长按中的 AI 快捷入口。 */
internal object AiChatSummaryEntry {
    fun installShared(context: FeatureContext) {
        runCatching { context.hooks.shared("wechat.ai.chat_actions_entry") { install(context.withHooks(it)) } }
                .onFailure { com.x.core.XLog.w("X/AI", "聊天加号长按入口未就绪") }
    }

    fun install(context: FeatureContext) {
        val bind = context.target("ai_chat_plus_bind") ?: return
        val talker = context.target("ai_chat_talker") ?: return
        check(bind.parameterTypes.contentEquals(arrayOf(View::class.java, String::class.java)) &&
                talker.parameterTypes.contentEquals(arrayOf(String::class.java)) && bind.declaringClass == talker.declaringClass)
        ChatFooterBinding.install(context)
        val buttons = WeakHashMap<View, Pair<WeakReference<Any>, Boolean>>()
        context.hooks.hook(bind, XposedInterface.Hooker { chain ->
            val result = chain.proceed()
            val args = chain.getArgs()
            val view = args.firstOrNull() as? View
            val footer = chain.getThisObject()
            if (args.getOrNull(1) == "chat_plus_btn" && view != null && footer != null) {
                synchronized(buttons) { buttons[view] = WeakReference(footer) to (buttons[view]?.second ?: view.isLongClickable) }
                view.isLongClickable = true
            }
            result
        }, "x.ai.chat_plus_bind")
        context.hooks.hook(View::class.java.getDeclaredMethod("performLongClick"), XposedInterface.Hooker { chain ->
            val view = chain.getThisObject() as? View
            val footer = synchronized(buttons) { buttons[view]?.first?.get() }
            val target = ChatFooterBinding.room(footer)
            val activity = UiSupport.activityOf(view)
            val available = {
                AiRuntime.current?.let { it.enabled(AiTask.SUMMARY) || it.enabled(AiTask.REPLY) } == true ||
                        ApiMediaRuntime.current?.enabled() == true ||
                        ScheduledSendFeature.current()?.snapshot?.value?.enabled == true
            }
            if (view != null && view.isShown && footer != null && !target.isNullOrBlank() && available() &&
                    AiText.conversation(target) && activity != null) {
                view.post { if (view.isAttachedToWindow && available()) AiResultOverlay.showActions(activity, target) }
                true
            } else chain.proceed()
        }, "x.ai.chat_plus_long_click")
        context.hooks.onRollback {
            synchronized(buttons) { buttons.forEach { (view, state) -> view.post { view.isLongClickable = state.second } }; buttons.clear() }
        }
    }
}
