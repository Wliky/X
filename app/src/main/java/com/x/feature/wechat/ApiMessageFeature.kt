package com.x.feature.wechat

import com.x.core.CachePrune
import com.x.feature.Feature
import com.x.feature.FeatureContext
import java.io.File

/** 通用接口的请求、转换与宿主提交通道，入口在聊天加号面板，并支持收到消息时自动触发。 */
internal class ApiMessageFeature : Feature {
    override val spec = WeChatFeatures.API_MESSAGE
    override fun install(context: FeatureContext) {
        context.markPureRegistration()
        val service = ApiMediaRuntime.bind(context)
        context.hooks.onRollback { ApiMediaRuntime.reset(service) }
        if (context.isMainProcess) {
            ApiTriggerRuntime.install(context)
            AiChatSummaryEntry.installShared(context)
            context.appContext?.applicationContext?.let { app ->
                CachePrune.run(File(app.cacheDir, ApiMediaService.CACHE_DIRECTORY),
                        ApiMediaService.CACHE_MAX_BYTES, ApiMediaService.CACHE_MAX_AGE_MS)
            }
        }
    }
    override fun onConfigChanged(featureId: String, enabled: Boolean) { if (!enabled) ApiMediaRuntime.current?.cancel() }
}
