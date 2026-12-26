package com.x.ai

import com.x.core.XLog
import kotlinx.serialization.json.*
import java.util.concurrent.CancellationException

/** 自动回复可调用的当前会话聊天总结。 */
internal object AiChatSummaryTools {
    const val TOOL_NAME = "summarize_chat"
    private val rangeKeys = listOf("today", "yesterday", "recent_1h", "recent_24h", "recent_7d")
    private val formatKeys = listOf("image", "text")

    internal fun range(key: String, now: Long): AiTimeRange? = when (key) {
        "today" -> AiTimeRange.today(now)
        "yesterday" -> AiTimeRange.yesterday(now)
        "recent_1h" -> AiTimeRange.recent(1, now)
        "recent_24h" -> AiTimeRange.recent(24, now)
        "recent_7d" -> AiTimeRange.recent(168, now)
        else -> null
    }

    fun register(registry: AiToolRegistry, call: AiCall, verify: () -> Unit = {},
                 now: () -> Long = System::currentTimeMillis,
                 summarize: (AiTimeRange) -> AiSummaryResult,
                 emitImage: ((AiTimeRange, AiSummaryResult) -> Unit)? = null) {
        val schema = AiToolRegistry.objectSchema(mapOf(
                "range" to buildJsonObject {
                    put("type", "string")
                    put("description", "总结时段：today 今天，yesterday 昨天，recent_1h 最近1小时，recent_24h 最近24小时，recent_7d 最近7天")
                    put("enum", JsonArray(rangeKeys.map(::JsonPrimitive)))
                },
                "format" to buildJsonObject {
                    put("type", "string")
                    put("description", "image 默认，生成内置聊天总结图片并随本条回复发送；text 只返回文字总结，仅用户明确只要文字时使用")
                    put("enum", JsonArray(formatKeys.map(::JsonPrimitive)))
                }), required = listOf("range"))
        registry.add(TOOL_NAME,
                "总结当前会话指定时段的聊天记录；默认把总结排版为内置聊天总结长图并随本条回复发送。用户要求总结今天、昨天、最近聊天或图片总结、总结成图片、发总结图时调用；仅用户明确只要文字总结时传 format=text。",
                schema, media = true, once = true, validate = { args ->
                    val range = args["range"] as? JsonPrimitive
                    require(range?.isString == true && range.content in rangeKeys) { "请选择有效的总结时段" }
                    val format = args["format"]
                    if (format != null) require(format is JsonPrimitive && format.isString && format.content in formatKeys) { "请选择有效的总结形式" }
                }) { args ->
                    call.check()
                    verify()
                    val range = requireNotNull(range((args.getValue("range") as JsonPrimitive).content, now()))
                    val format = (args["format"] as? JsonPrimitive)?.contentOrNull ?: "image"
                    val result = summarize(range)
                    val renderer = emitImage
                    if (format == "text" || renderer == null || result.text.isBlank() || result.stats?.messages == 0L) {
                        return@add result.text
                    }
                    try {
                        call.check()
                        verify()
                        renderer(range, result)
                        "聊天总结图片已生成，将随本条回复发送至原会话。默认只发图片，不要复述或重新输出总结文字。"
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        verify()
                        XLog.w("X/AI", "聊天总结图片生成失败，改用文字总结：error=${XLog.errorType(error)}")
                        result.text
                    }
                }
    }
}
