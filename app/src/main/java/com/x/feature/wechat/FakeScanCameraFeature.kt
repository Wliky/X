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
import java.lang.reflect.Method

private const val TAG = "X/ScanCamera"

/** 相册扫码伪装：把相册与长按识图的来源参数改成相机。 */
class FakeScanCameraFeature : Feature {

    /** 功能元数据。 */
    override val spec: FeatureSpec = FeatureRegistry.find("fake_scan_camera")!!

    /** 安装扫码入口参数改写钩子。 */
    override fun install(context: FeatureContext) {
        val handlers = context.targetList("scan_camera_handler")
                .filter { ScanHandlerSignature.matches(it) }
        if (handlers.isEmpty()) {
            XLog.w(TAG, "扫码入口未命中，功能不可用")
            FeatureCapability.runtimeFailure(spec.id, "扫码入口未命中", required = true)
            return
        }
        val config = context.config
        val diagnostics = context.diagnostics
        val id = spec.id
        var installed = 0
        for (handler in handlers) {
            val params = handler.parameterTypes.size
            val handle = context.hooks.hook(
                    handler,
                    XposedInterface.Hooker { chain ->
                        if (!FeatureSwitch.on(
                                        config,
                                        XConfig.KEY_FAKE_SCAN_CAMERA,
                                        XConfig.DEFAULT_FAKE_SCAN_CAMERA
                                )) {
                            chain.proceed()
                        } else {
                            val source = chain.getArgs()
                            val args = arrayOfNulls<Any>(source.size)
                            for (index in args.indices) args[index] = source[index]
                            if (ScanArgs.patch(args)) {
                                XDiagnostics.hit(diagnostics, id)
                                XLog.i(TAG, "扫码来源已改写：$params 参")
                                chain.proceed(args)
                            } else {
                                chain.proceed()
                            }
                        }
                    },
                    "x.scan_camera.$params"
            )
            if (handle != null) installed++
        }
        if (installed > 0) FeatureCapability.clearRuntime(spec.id, "扫码入口")
        else FeatureCapability.runtimeFailure(spec.id, "扫码入口钩子安装失败", required = true)
        XLog.i(TAG, "扫码入口接管 $installed/${handlers.size} 个")
    }
}

/** 扫码入口方法形状。 */
object ScanHandlerSignature {

    /** 是否为 15 或 16 参、首参 Activity、次参 String 的 void 方法。 */
    fun matches(method: Method): Boolean {
        val types = method.parameterTypes
        return method.returnType == Void.TYPE &&
                (types.size == 15 || types.size == 16) &&
                isActivity(types[0]) &&
                types[1] == String::class.java
    }

    /** 是否为 Activity 或其子类。 */
    fun isActivity(type: Class<*>): Boolean {
        var current: Class<*>? = type
        while (current != null) {
            if (current.name == "android.app.Activity") return true
            current = current.superclass
        }
        return false
    }
}

/** 扫码来源参数改写。 */
object ScanArgs {

    /** 把相册与长按识图的 source/scene 改成相机取值。 */
    fun patch(args: Array<Any?>): Boolean {
        if (args.size < 5) return false
        val layouts: Array<IntArray> = if (args.size >= 16) {
            arrayOf(intArrayOf(3, 4), intArrayOf(2, 3))
        } else {
            arrayOf(intArrayOf(2, 3))
        }
        for (layout in layouts) {
            val sourceIndex = layout[0]
            val sceneIndex = layout[1]
            val source = intArg(args[sourceIndex]) ?: continue
            val scene = intArg(args[sceneIndex]) ?: continue
            if (!isAlbumOrLongPress(source, scene)) continue
            args[sourceIndex] = 0
            args[sceneIndex] = 4
            return true
        }
        return false
    }

    /** 是否为相册或长按识图来源。 */
    private fun isAlbumOrLongPress(source: Int, scene: Int): Boolean =
            (source == 1 && scene == 34) || (source == 4 && scene == 37)

    /** 取整数参数。 */
    private fun intArg(value: Any?): Int? = when (value) {
        is Int -> value
        is Number -> value.toInt()
        else -> null
    }
}
