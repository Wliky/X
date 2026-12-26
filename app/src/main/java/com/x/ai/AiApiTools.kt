package com.x.ai

import com.x.api.*
import java.io.File
import java.util.UUID

/** 通用 HTTP 接口到模型函数工具的调用桥。 */
internal object AiApiTools {
    fun register(registry: AiToolRegistry, profiles: List<ApiProfile>, directory: File, files: File,
                 call: AiCall, verify: () -> Unit, request: String = "", media: (ApiMedia) -> Unit) {
        var remembered: ApiCard? = null
        val enabled = profiles.filter { it.enabled && it.aiTool }
        enabled.forEach { profile ->
            registry.add(AiToolRegistry.apiName(profile), "${profile.name}。只填写用户当前要求的内容，不要把历史背景、说明或多余文字带入参数；返回媒体后仅附用户明确要求的文字。", AiToolRegistry.apiSchema(profile),
                    parallel = profile.method == ApiMethod.GET, once = true, validate = { call.check(); AiToolRegistry.apiInputs(profile, it) }, execute = { arguments ->
                call.check()
                verify()
                val external = ApiCall()
                val detach = call.attach(external)
                try {
                    call.requestStage?.invoke("正在调用${profile.name}")
                    val result = external.result(profile, AiToolRegistry.apiInputs(profile, arguments), File(directory, UUID.randomUUID().toString()))
                    call.check(); verify()
                    when (result.kind) {
                        ApiKind.IMAGE, ApiKind.AUDIO, ApiKind.VIDEO -> {
                            call.onToolOutput { verify(); media(result) }
                            val count = result.allFiles().size
                            val label = when (result.kind) {
                                ApiKind.IMAGE -> if (count > 1) "图片（$count 张）" else "图片"
                                ApiKind.AUDIO -> "语音"
                                else -> "视频"
                            }
                            "$label 结果已生成，将随本次回复直接发送给用户。" +
                                    "本轮不要再调用接口，仅附用户明确要求的文字。"
                        }
                        ApiKind.CARD -> {
                            val card = result.card
                            call.onToolOutput {
                                verify()
                                val merged = card?.let { merge(it, remembered, profile.name) }
                                remembered = null
                                media(if (merged == null) result else ApiMedia(result.file, result.kind, result.text, merged, result.files))
                            }
                            "音乐卡片「${card?.title.orEmpty()}」已生成，将随本次回复直接发送给用户。" +
                                    "除非用户另外要求了歌词、介绍等文字内容，否则不要输出任何正文，直接结束回复；" +
                                    "需要输出时只写用户要的那部分，不要复述歌名、不要说「已为你找到」「请查收」这类话。"
                        }
                        ApiKind.TEXT -> {
                            val card = result.card?.takeIf { it.title.isNotBlank() }
                            if (card != null) call.onToolOutput { remembered = card }
                            result.text
                        }
                        ApiKind.FILE -> {
                            check(files.mkdirs() || files.isDirectory)
                            pruneFiles(files)
                            result.file.copyTo(File(files, "${UUID.randomUUID()}.bin"))
                            "接口返回文件，已保存在模块本地；当前聊天通道不能自动发送此格式，不能向对方声称已经发送文件"
                        }
                    }
                } finally { detach() }
            })
        }
        if (enabled.size > 4 && request.isNotBlank()) {
            val terms = AiReplyHistory.terms(request)
            val ranked = enabled.map { profile ->
                val label = profile.name.trim()
                val score = if (label.isNotBlank() && request.contains(label, ignoreCase = true)) Int.MAX_VALUE
                        else AiReplyHistory.terms(label).count { it in terms }
                profile to score
            }.filter { it.second > 0 }.sortedByDescending { it.second }.take(4).map { it.first }
            registry.deferApis(enabled.filterNot { it in ranked })
        }
    }

    /** 接口文件目录只保留最近的若干个，避免长期增长。 */
    private fun pruneFiles(directory: File) {
        val files = directory.listFiles()?.sortedByDescending { it.lastModified() } ?: return
        files.drop(MAX_FILES).forEach { runCatching { it.delete() } }
    }

    /** 仅补全同一首歌缺少的卡片字段。 */
    internal fun merge(card: ApiCard, remembered: ApiCard?, name: String): ApiCard {
        if (remembered == null) return card
        fun distinct(a: String, b: String) = a.isNotBlank() && b.isNotBlank() && !a.trim().equals(b.trim(), ignoreCase = true)
        if ((card.title != name && distinct(card.title, remembered.title)) ||
                distinct(card.singer, remembered.singer)) return card
        val title = card.title.takeIf { it.isNotBlank() && it != name }
                ?: remembered.title.takeIf(String::isNotBlank) ?: card.title
        return ApiCard(title, card.singer.ifBlank { remembered.singer }, card.playUrl,
                card.pageUrl.ifBlank { remembered.pageUrl },
                card.coverUrl.ifBlank { remembered.coverUrl }, card.lyric,
                card.durationMs.takeIf { it > 0 } ?: remembered.durationMs)
    }

    private const val MAX_FILES = 64
}
