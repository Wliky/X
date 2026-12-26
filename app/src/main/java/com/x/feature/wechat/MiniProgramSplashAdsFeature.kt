package com.x.feature.wechat

import com.x.config.ConfigSource
import com.x.config.XConfig
import com.x.core.MethodDescriptor
import com.x.core.XLog
import com.x.diagnostics.FeatureCapability
import com.x.diagnostics.XDiagnostics
import com.x.feature.Feature
import com.x.feature.FeatureContext
import com.x.feature.FeatureRegistry
import com.x.feature.FeatureSpec
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "X/MiniProgramSplash"
private const val APP_BRAND_PREFIX = "com.tencent.mm.plugin.appbrand."

/** 小程序开屏广告：冷启动改准入判定，热启动直接掐掉广告请求。 */
class MiniProgramSplashAdsFeature : Feature {

    /** 功能元数据。 */
    override val spec: FeatureSpec = FeatureRegistry.find("mini_program_splash_ads")!!

    /** 安装准入判定与广告请求两个钩子。 */
    override fun install(context: FeatureContext) {
        val gates = context.targetList("appbrand_splash_ad_gate").filter { isSplashAdGate(it) }
        val requests = context.targetList("appbrand_splash_ad_request").filter { isSplashAdRequest(it) }
        var installed = 0
        installed += hookGate(context, gates)
        installed += hookRequest(context, requests)
        if (installed > 0) FeatureCapability.clearRuntime(spec.id, "开屏广告")
        else FeatureCapability.runtimeFailure(spec.id, "开屏广告钩子未安装", required = true)
        XLog.i(TAG, "小程序开屏广告接管 $installed 个钩子")
    }

    /** 冷启动准入判定：返回「这条小程序没有可展示的广告」。 */
    private fun hookGate(context: FeatureContext, gates: List<Method>): Int {
        if (gates.isEmpty()) {
            XLog.w(TAG, "开屏广告判定未命中")
            FeatureCapability.runtimeFailure(spec.id, "开屏广告判定未命中")
            return 0
        }
        val config = context.config
        val diagnostics = context.diagnostics
        val id = spec.id
        val announced = AtomicBoolean(false)
        val called = AtomicBoolean(false)
        var installed = 0
        gates.forEachIndexed { index, gate ->
            val handle = context.hooks.hook(
                    gate,
                    XposedInterface.Hooker { chain ->
                        val on = enabled(config)
                        if (called.compareAndSet(false, true)) {
                            XLog.i(
                                    TAG,
                                    "开屏判定被调用: ${MethodDescriptor.signature(gate)} arg=" +
                                            (chain.args.getOrNull(0)?.javaClass?.name ?: "null") +
                                            " enabled=$on config=${config.origin}"
                            )
                        }
                        if (!on) {
                            chain.proceed()
                        } else {
                            XDiagnostics.hit(diagnostics, id)
                            if (announced.compareAndSet(false, true)) {
                                XLog.i(TAG, "小程序开屏广告已跳过：${MethodDescriptor.signature(gate)}")
                            }
                            false
                        }
                    },
                    "x.mini_program_splash.$index.${gate.declaringClass.name}#${gate.name}"
            )
            if (handle != null) installed++
        }
        return installed
    }

    /** 热启动广告请求：不发请求，宿主就没有广告可展示。 */
    private fun hookRequest(context: FeatureContext, requests: List<Method>): Int {
        if (requests.isEmpty()) {
            XLog.w(TAG, "开屏广告请求未命中")
            FeatureCapability.runtimeFailure(spec.id, "开屏广告请求未命中")
            return 0
        }
        val config = context.config
        val diagnostics = context.diagnostics
        val id = spec.id
        val announced = AtomicBoolean(false)
        val called = AtomicBoolean(false)
        var installed = 0
        requests.forEachIndexed { index, request ->
            val handle = context.hooks.hook(
                    request,
                    XposedInterface.Hooker { chain ->
                        val on = enabled(config)
                        if (called.compareAndSet(false, true)) {
                            XLog.i(TAG, "开屏请求被调用: ${MethodDescriptor.signature(request)} " +
                                    "enabled=$on config=${config.origin}")
                        }
                        if (!on) {
                            chain.proceed()
                        } else {
                            XDiagnostics.hit(diagnostics, id)
                            if (announced.compareAndSet(false, true)) {
                                XLog.i(TAG, "开屏广告请求已拦截：${MethodDescriptor.signature(request)}")
                            }
                            null
                        }
                    },
                    "x.mini_program_splash.request.$index." +
                            "${request.declaringClass.name}#${request.name}"
            )
            if (handle != null) installed++
        }
        return installed
    }

    /** 总开关与开屏广告开关都打开才拦。 */
    private fun enabled(config: ConfigSource): Boolean = FeatureSwitch.on(
            config,
            XConfig.KEY_SKIP_MINI_PROGRAM_SPLASH_ADS,
            XConfig.DEFAULT_SKIP_MINI_PROGRAM_SPLASH_ADS
    )

    /** 准入判定的形状：单参、返回 boolean、参数是小程序初始化配置。 */
    private fun isSplashAdGate(method: Method): Boolean {
        val types = method.parameterTypes
        return method.returnType == java.lang.Boolean.TYPE &&
                types.size == 1 &&
                types[0].name.startsWith(APP_BRAND_PREFIX)
    }

    /** 广告请求的形状：单个 int 参数、无返回值。 */
    private fun isSplashAdRequest(method: Method): Boolean {
        val types = method.parameterTypes
        return method.returnType == java.lang.Void.TYPE &&
                types.size == 1 &&
                types[0] == java.lang.Integer.TYPE
    }
}
