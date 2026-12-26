package com.x.ai

/** AI 生成路由与宿主消息/发送实现之间的服务边界。 */
internal class AiGenerationEngine(
        private val routes: AiRouteRepository,
        private val providerRouter: AiProviderRouter = AiProviderRouter()
) {
    @ConsistentCopyVisibility
    data class Session internal constructor(val snapshot: List<String?>, val resolved: AiResolvedRoute, val capability: AiCapability)

    fun prepare(capability: AiCapability): Session {
        var snapshot = routes.snapshot()
        repeat(3) {
            val resolved = routes.resolve(capability)
            val current = routes.snapshot()
            if (current == snapshot) return Session(current, resolved, capability)
            snapshot = current
        }
        error("AI 接口配置持续变化，无法开始本次任务")
    }

    fun generate(session: Session, call: AiCall, task: AiTask, input: String, prompt: String = "",
                 instruction: String = task.instruction, maxOutputTokens: Int? = null, images: List<ByteArray> = emptyList(),
                 tools: Boolean = false, allowTruncated: Boolean = false, verify: () -> Unit = {}): String {
        verify()
        check(session.snapshot == routes.snapshot()) { "接口配置已变化，本次任务已取消" }
        val result = providerRouter.generate(session.resolved.profile, session.resolved.route,
                session.capability, call, task, input, prompt, instruction, maxOutputTokens, images, tools, allowTruncated)
        verify()
        check(session.snapshot == routes.snapshot()) { "接口配置已变化，本次结果已取消" }
        return result
    }

    /** 生图按协议选择 Responses image_generation 或 OpenAI 兼容图片端点。 */
    fun generateImages(session: Session, call: AiCall, prompt: String, size: String = "1024x1024",
                       verify: () -> Unit = {}): List<ByteArray> {
        verify()
        check(session.capability == AiCapability.IMAGE_GENERATION) { "当前模型不支持图片生成" }
        check(session.snapshot == routes.snapshot()) { "接口配置已变化，本次任务已取消" }
        require(providerRouter.supports(session.resolved.profile.kind, AiCapability.IMAGE_GENERATION)) {
            "${session.resolved.profile.name} 不支持图片生成"
        }
        val bytes = call.generateImages(session.resolved.options(), prompt, size)
        verify()
        check(session.snapshot == routes.snapshot()) { "接口配置已变化，本次结果已取消" }
        return bytes
    }

    /** 语音生成按能力路由调用语音端点。 */
    fun generateSpeech(session: Session, call: AiCall, input: String, verify: () -> Unit = {}): ByteArray {
        verify()
        check(session.capability == AiCapability.AUDIO_GENERATION) { "当前模型不支持语音生成" }
        check(session.snapshot == routes.snapshot()) { "接口配置已变化，本次任务已取消" }
        require(providerRouter.supports(session.resolved.profile.kind, AiCapability.AUDIO_GENERATION)) {
            "${session.resolved.profile.name} 不支持语音生成"
        }
        val bytes = providerRouter.generateSpeech(session.resolved.profile, session.resolved.route, call, input)
        verify()
        check(session.snapshot == routes.snapshot()) { "接口配置已变化，本次结果已取消" }
        return bytes
    }

    /** 视频生成按能力路由提交任务并取回成品。 */
    fun generateVideo(session: Session, call: AiCall, prompt: String, verify: () -> Unit = {}): ByteArray {
        verify()
        check(session.capability == AiCapability.VIDEO_GENERATION) { "当前模型不支持视频生成" }
        check(session.snapshot == routes.snapshot()) { "接口配置已变化，本次任务已取消" }
        require(providerRouter.supports(session.resolved.profile.kind, AiCapability.VIDEO_GENERATION)) {
            "${session.resolved.profile.name} 不支持视频生成"
        }
        val bytes = providerRouter.generateVideo(session.resolved.profile, session.resolved.route, call, prompt)
        verify()
        check(session.snapshot == routes.snapshot()) { "接口配置已变化，本次结果已取消" }
        return bytes
    }
}
