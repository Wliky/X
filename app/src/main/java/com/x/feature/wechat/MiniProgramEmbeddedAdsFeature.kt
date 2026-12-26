package com.x.feature.wechat

import com.x.core.XLog
import com.x.diagnostics.FeatureCapability
import com.x.feature.Feature
import com.x.feature.FeatureContext
import io.github.libxposed.api.XposedInterface

/** 小程序嵌入广告的请求参数与广告槽响应清理。 */
class MiniProgramEmbeddedAdsFeature : Feature {
    override val spec = WeChatFeatures.MINI_PROGRAM_EMBEDDED_ADS

    override fun install(context: FeatureContext) {
        val request = context.targetClass("mini_ad_request")
        val transfer = context.target("brand_ad_transfer")
        if (request == null || transfer == null) {
            XLog.w("X/MiniEmbedded", "广告请求或响应入口未命中，功能不可用")
            FeatureCapability.runtimeFailure(spec.id, "广告请求或响应入口未命中", required = true)
            return
        }
        val constructors = request.declaredConstructors.filter { String::class.java in it.parameterTypes }
        if (constructors.isEmpty()) {
            XLog.w("X/MiniEmbedded", "广告请求构造入口缺失，功能不可用")
            FeatureCapability.runtimeFailure(spec.id, "广告请求构造入口缺失", required = true)
            return
        }
        FeatureCapability.clearRuntime(spec.id, "广告请求")
        for (constructor in constructors) {
            context.hooks.hook(constructor, XposedInterface.Hooker { chain ->
                if (!enabled(context)) return@Hooker chain.proceed()
                val arguments = chain.args.toTypedArray()
                for (index in arguments.indices) {
                    val text = arguments[index] as? String ?: continue
                    try {
                        val edit = AdPayloadCleaner.request(text) ?: continue
                        arguments[index] = edit.text
                    } catch (_: Exception) {
                    }
                }
                chain.proceed(arguments)
            }, "x.mini_embedded.request.${constructor.parameterCount}")
        }
        context.hooks.hook(transfer, XposedInterface.Hooker { chain ->
            if (enabled(context)) {
                chain.args.firstOrNull()?.let { result ->
                    try {
                        HostProtoAccess.cleanTransfer(result)
                    } catch (_: Exception) {
                    }
                }
            }
            chain.proceed()
        }, "x.mini_embedded.transfer")
    }

    private fun enabled(context: FeatureContext): Boolean = FeatureSwitch.on(context.config, spec.configKey, false)
}
