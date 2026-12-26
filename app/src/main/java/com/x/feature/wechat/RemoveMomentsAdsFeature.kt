package com.x.feature.wechat

import com.x.config.XConfig
import com.x.core.XLog
import com.x.diagnostics.FeatureCapability
import com.x.diagnostics.XDiagnostics
import com.x.feature.Feature
import com.x.feature.FeatureContext
import com.x.feature.FeatureRegistry
import com.x.feature.FeatureSpec
import io.github.libxposed.api.XposedInterface

private const val TAG = "X/MomentsAds"
private const val AD_INFO_CLASS = "com.tencent.mm.plugin.sns.storage.ADInfo"

/** 朋友圈去广告：跳过广告信息构造。 */
class RemoveMomentsAdsFeature : Feature {

    /** 功能元数据。 */
    override val spec: FeatureSpec = FeatureRegistry.find("remove_moments_ads")!!

    /** 安装广告构造接管钩子。 */
    override fun install(context: FeatureContext) {
        val constructor = try {
            Class.forName(AD_INFO_CLASS, false, context.loader)
                    .getDeclaredConstructor(String::class.java)
        } catch (t: Throwable) {
            XLog.w(TAG, "广告信息构造未命中：${t.message}")
            FeatureCapability.runtimeFailure(spec.id, "广告信息构造未命中", required = true)
            return
        }
        val config = context.config
        val diagnostics = context.diagnostics
        val id = spec.id
        val handle = context.hooks.hook(
                constructor,
                XposedInterface.Hooker { chain ->
                    if (!FeatureSwitch.on(
                                    config,
                                    XConfig.KEY_REMOVE_MOMENTS_ADS,
                                    XConfig.DEFAULT_REMOVE_MOMENTS_ADS
                            )) {
                        chain.proceed()
                    } else {
                        XDiagnostics.hit(diagnostics, id)
                        XLog.d(TAG, "已跳过广告信息构造")
                        null
                    }
                },
                "x.remove_moments_ads.ctor"
        )
        if (handle != null) FeatureCapability.clearRuntime(spec.id, "广告信息")
        else FeatureCapability.runtimeFailure(spec.id, "广告信息钩子安装失败", required = true)
        XLog.i(
                TAG,
                if (handle != null) "朋友圈广告构造已接管: $AD_INFO_CLASS(String)"
                else "朋友圈广告构造钩子安装失败"
        )
    }
}
