package com.x.feature.wechat

import com.x.ai.AiRuntime
import com.x.diagnostics.FeatureCapability
import com.x.feature.Feature
import com.x.feature.FeatureContext

/** 聊天总结。 */
internal class AiTextFeature : Feature {
    override val spec = WeChatFeatures.AI_SUMMARY

    override fun install(context: FeatureContext) {
        AiRuntime.bind(context)
        AiTextSender.install(context)
        try {
            RepeatTransparentHook.install(context)
            FeatureCapability.clearRuntime(spec.id, "图片发送页外观接口")
        } catch (_: Exception) {
            com.x.core.XLog.w("X/AI", "图片发送页外观接口暂不可用")
            FeatureCapability.runtimeFailure(spec.id, "图片发送页外观接口暂不可用")
        }
        AiChatSummaryEntry.installShared(context)
    }

    override fun onConfigChanged(featureId: String, enabled: Boolean) {
        if (!enabled) {
            AiRuntime.cancelAll()
            AiRuntime.current?.clearSummaryCache()
        }
    }
}

/** 消息入库后的按联系人自动回复。 */
internal class AiAutoReplyFeature : Feature {
    override val spec = WeChatFeatures.AI_REPLY

    override fun install(context: FeatureContext) {
        val runtime = AiRuntime.bind(context)
        val accountReady = requireNotNull(context.target("ai_account_ready"))
        val accountRelease = requireNotNull(context.target("ai_account_release"))
        check(java.lang.reflect.Modifier.isStatic(accountReady.modifiers) && accountReady.parameterCount == 0 && accountReady.returnType == java.lang.Boolean.TYPE)
        check(accountRelease.parameterCount == 0 && accountRelease.returnType == java.lang.Void.TYPE)
        check(context.hooks.hook(accountReady, io.github.libxposed.api.XposedInterface.Hooker { chain ->
            val result = chain.proceed()
            runCatching { runtime.replyAccountStatus(result == true) }
                    .onFailure { com.x.core.XLog.w("X/AI", "自动回复会话状态更新失败") }
            result
        }, "x.ai.account_ready") != null)
        check(context.hooks.hook(accountRelease, io.github.libxposed.api.XposedInterface.Hooker { chain ->
            runCatching { runtime.replyAccountStatus(false) }
                    .onFailure { com.x.core.XLog.w("X/AI", "自动回复会话退出状态更新失败") }
            try { chain.proceed() } finally {
                runCatching { runtime.replyAccountStatus(false) }
                        .onFailure { com.x.core.XLog.w("X/AI", "自动回复会话退出状态更新失败") }
            }
        }, "x.ai.account_release") != null)
        runtime.refreshReplySession()
        context.hooks.onRollback { runtime.replyAccountStatus(false) }
        AiTextSender.install(context)
        AiChatSummaryEntry.installShared(context)
        val entity = requireNotNull(context.target("message_identity")).returnType
        val mentions = requireNotNull(context.target("ai_message_mentions")).apply { isAccessible = true }
        check(mentions.declaringClass.isAssignableFrom(entity) && mentions.parameterTypes.contentEquals(arrayOf(String::class.java)) &&
                mentions.returnType == java.lang.Boolean.TYPE && !java.lang.reflect.Modifier.isStatic(mentions.modifiers)) { "消息提及接口签名不匹配" }
        MessageInsertObserver.subscribe(context, spec.id) { info ->
            runtime.received(info) { raw, account -> mentions.invoke(raw, account) == true }
        }
    }

    override fun onConfigChanged(featureId: String, enabled: Boolean) {
        AiRuntime.current?.refreshReplySession()
    }
}

internal object AiTextSender {
    fun install(context: FeatureContext) {
        WeChatTextChannel.install(context)
    }
}
