package com.x.feature.wechat

import com.x.ai.AiText
import com.x.api.ApiTrigger
import com.x.core.XLog
import com.x.feature.FeatureContext
import java.lang.reflect.Method

/** 接口调用：消息入库后的关键词/@ 触发订阅，以及不依赖 AI 的文本发送通道。 */
internal object ApiTriggerRuntime {
    private const val TAG = "X/Api"
    /** 只处理入库后的新消息。 */
    private const val FRESH_MS = 5 * 60_000L

    fun install(context: FeatureContext) {
        runCatching { WeChatTextChannel.install(context) }.onFailure { WeChatTextChannel.logInstallFailure(it) }
        if (context.target("ai_message_insert") == null || context.target("message_identity") == null) {
            XLog.w(TAG, "消息入库接口未命中，接口自动触发不可用")
            return
        }
        val mentions = context.target("ai_message_mentions")?.apply { isAccessible = true }
        val names = HostWriteApi(context)
        runCatching {
            MessageInsertObserver.subscribe(context, WeChatFeatures.API_MESSAGE.id) { info ->
                handle(info, mentions, names)
            }
        }.onFailure { XLog.w(TAG, "接口触发订阅失败：${it.message ?: XLog.errorType(it)}") }
    }

    /** 只在他人文字消息上匹配；群消息先去掉发送者前缀和开头 @昵称。 */
    private fun handle(info: ChatBinding.MessageInfo, mentions: Method?, names: HostWriteApi) {
        val service = ApiMediaRuntime.current ?: return
        if (!service.enabled() || info.isSend != 0) return
        if (!service.hasTrigger()) return
        if ((info.type and 0xFFFF) != 1) return
        val now = System.currentTimeMillis()
        if (info.createTimeMillis <= 0 || now - info.createTimeMillis > FRESH_MS) return
        val talker = info.talker?.takeIf { it.isNotBlank() } ?: return
        val content = info.content ?: return
        val owner = service.account()
        if (owner.isBlank()) return
        val group = AiText.groupChat(talker)
        val body = ApiTrigger.body(content, group)
        if (body.isEmpty()) return
        val atMe = group && (mention(info, mentions, owner) || body.contains('@') && AiText.mentionsAny(body, selfNames(names, owner, talker)))
        service.triggered(owner, talker, body, group, atMe)
    }

    private fun mention(info: ChatBinding.MessageInfo, method: Method?, owner: String): Boolean {
        val target = method ?: return false
        if (!target.declaringClass.isInstance(info.raw)) return false
        return runCatching { target.invoke(info.raw, owner) == true }.getOrDefault(false)
    }

    private fun selfNames(names: HostWriteApi, owner: String, talker: String): List<String> {
        val result = LinkedHashSet<String>()
        runCatching { names.aiName(owner, owner, talker) }.getOrNull()?.takeIf { it.isNotBlank() }?.let(result::add)
        runCatching { names.contactName(owner) }.getOrNull()?.takeIf { it.isNotBlank() }?.let(result::add)
        result.remove(owner)
        return result.toList()
    }
}
