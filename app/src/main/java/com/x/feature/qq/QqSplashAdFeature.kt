package com.x.feature.qq

import android.view.View
import com.x.config.XConfig
import com.x.core.Reflect
import com.x.core.XLog
import com.x.diagnostics.FeatureCapability
import com.x.feature.Feature
import com.x.feature.FeatureContext
import com.x.feature.wechat.FeatureSwitch
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Modifier

private const val TAG = "X/QqSplashAd"

/** 启动闪屏广告：广告视图取不到，宿主就没有可展示的闪屏。 */
class QqSplashAdFeature : Feature {

    /** 功能元数据。 */
    override val spec = QqFeatures.SPLASH_AD

    /** 接管闪屏广告视图的创建入口。 */
    override fun install(context: FeatureContext) {
        val type = Reflect.classOf(MANAGER_CLASS, context.loader) ?: run {
            XLog.w(TAG, "闪屏广告管理器未命中：$MANAGER_CLASS")
            FeatureCapability.runtimeFailure(spec.id, "闪屏广告管理器未命中", required = true)
            return
        }
        val candidates = candidates(type)
        if (candidates.isEmpty()) {
            XLog.w(TAG, "闪屏广告视图方法未命中：$MANAGER_CLASS")
            FeatureCapability.runtimeFailure(spec.id, "闪屏广告视图方法未命中", required = true)
            return
        }
        var installed = 0
        candidates.forEachIndexed { index, method ->
            val handle = context.hooks.hook(
                    method,
                    XposedInterface.Hooker { chain ->
                        if (FeatureSwitch.on(context.config, XConfig.KEY_QQ_SPLASH_AD,
                                        spec.defaultEnabled)) {
                            null
                        } else {
                            chain.proceed()
                        }
                    },
                    "x.qq_splash.$index"
            )
            if (handle != null) installed++
        }
        if (installed > 0) FeatureCapability.clearRuntime(spec.id, "闪屏广告")
        else FeatureCapability.runtimeFailure(spec.id, "闪屏广告钩子未安装", required = true)
        XLog.d(TAG, "闪屏广告已接管 $installed/${candidates.size} 个：" +
                candidates.joinToString(",") { it.name })
    }

    private companion object {
        /** 闪屏沉浸式广告管理器，类名未混淆。 */
        const val MANAGER_CLASS = "cooperation.vip.qqbanner.manager.VasADImmersionBannerManager"

        /** 零参、返回 View、非静态的方法就是广告视图的创建入口。 */
        fun candidates(type: Class<*>): List<java.lang.reflect.Method> {
            val found = ArrayList<java.lang.reflect.Method>()
            var current: Class<*>? = type
            while (current != null && current != Any::class.java) {
                for (method in current.declaredMethods) {
                    if (Modifier.isStatic(method.modifiers)) continue
                    if (method.parameterCount != 0) continue
                    if (!View::class.java.isAssignableFrom(method.returnType)) continue
                    found.add(method)
                }
                current = current.superclass
            }
            return found
        }
    }
}
