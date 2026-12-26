package com.x.feature.wechat

import android.view.View
import android.widget.Button
import com.x.config.XConfig
import com.x.core.MethodDescriptor
import com.x.core.XLog
import com.x.diagnostics.FeatureCapability
import com.x.diagnostics.XDiagnostics
import com.x.feature.Feature
import com.x.feature.FeatureContext
import com.x.feature.FeatureRegistry
import com.x.feature.FeatureSpec
import com.x.host.CallUiDetector
import com.x.host.EarlyPadCheck
import com.x.host.EarlyPadScope
import io.github.libxposed.api.XposedInterface
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "X/TabletMode"

/** 平板模式：按平板方式登录，可与手机同时在线。 */
class TabletModeFeature : Feature {

    /** 功能元数据。 */
    override val spec: FeatureSpec = FeatureRegistry.find("tablet_mode")!!

    /** 安装平板判定、判定入口与登录按钮钩子。 */
    override fun install(context: FeatureContext) {
        val pad = context.target("tablet_pad_check")
        if (pad == null) {
            XLog.w(TAG, "未命中平板判定方法，功能不可用（微信结构可能已变）")
            FeatureCapability.runtimeFailure(spec.id, "平板判定方法未命中", required = true)
            return
        }
        // 判定方法被上层包装：包装方法先查静态缓存，不触到被包装的判定本身，
        // 真正被各处调用的是包装方法，必须一并接管。
        val entries = context.targetList("tablet_pad_entry").filter { it != pad }
        cacheDescriptors(context, pad, entries)
        val config = context.config
        val diagnostics = context.diagnostics
        val id = spec.id
        var installed = 0
        if (hookPad(context, pad, config, diagnostics, id)) installed++
        for (entry in entries) {
            if (hookPad(context, entry, config, diagnostics, id)) installed++
        }
        val login = context.target("tablet_login_button")
        if (login != null) {
            val handle = context.hooks.hook(
                    login,
                    XposedInterface.Hooker { chain ->
                        val result = chain.proceed()
                        try {
                            if (FeatureSwitch.on(
                                            config,
                                            XConfig.KEY_TABLET_MODE,
                                            XConfig.DEFAULT_TABLET_MODE
                                    )) {
                                val count = TabletLogic.showButtons(chain.getArgs().toList())
                                if (count > 0) XDiagnostics.hit(diagnostics, id)
                            }
                        } catch (_: Throwable) {
                        }
                        result
                    },
                    "x.tablet.login_button"
            )
            if (handle != null) installed++
        }
        if (installed > 0) FeatureCapability.clearRuntime(spec.id, "平板判定")
        else FeatureCapability.runtimeFailure(spec.id, "平板判定钩子安装失败", required = true)
        XLog.i(TAG, "平板模式接管 $installed 个：平板判定 ${pad.name}，登录态 ${login?.name ?: "未命中"}")
    }

    /** 缓存判定与入口的描述符，供下次启动应用创建前直接反射取方法。 */
    private fun cacheDescriptors(context: FeatureContext, pad: java.lang.reflect.Method, entries: List<java.lang.reflect.Method>) {
        val prefs = context.preferences ?: return
        val info = context.appContext?.applicationInfo
        val scope = EarlyPadScope.of(info?.sourceDir, info?.dataDir, context.moduleApk, context.loader)
        val editor = prefs.edit()
        val cache = scope?.let {
            EarlyPadScope.Cache(
                    it,
                    MethodDescriptor.of(pad),
                    entries.takeIf { list -> list.isNotEmpty() }
                            ?.joinToString("|") { method -> MethodDescriptor.of(method) }
            )
        }
        if (cache == null) editor.remove(EarlyPadScope.KEY)
        else editor.putString(EarlyPadScope.KEY, cache.encode())
        editor.apply()
    }

    private fun hookPad(
            context: FeatureContext,
            method: java.lang.reflect.Method,
            config: com.x.config.ConfigSource,
            diagnostics: android.content.SharedPreferences?,
            id: String
    ): Boolean {
        if (EarlyPadCheck.owns(method)) return true
        return try {
            val handle = context.hooks.hook(
                    method,
                    XposedInterface.Hooker { chain ->
                        val original = chain.proceed()
                        if (!FeatureSwitch.on(
                                        config,
                                        XConfig.KEY_TABLET_MODE,
                                        XConfig.DEFAULT_TABLET_MODE
                                )) {
                            original
                        } else {
                            XDiagnostics.hit(diagnostics, id)
                            TabletLogic.logCall(method)
                            !CallUiDetector.inCallUi()
                        }
                    },
                    "x.tablet.pad." + method.name
            )
            handle != null
        } catch (t: Throwable) {
            XLog.w(TAG, "平板判定钩子安装失败：" + method.name + " " + t.message)
            false
        }
    }
}

/** 平板模式判定。 */
object TabletLogic {

    private val CALL_LOG = ConcurrentHashMap<String, Int>()

    /** 每个候选最多打 3 条调用日志，确认运行时生效的是哪个判定。 */
    fun logCall(method: java.lang.reflect.Method) {
        val key = method.declaringClass.name + "#" + method.name
        val count = (CALL_LOG[key] ?: 0) + 1
        CALL_LOG[key] = count
        if (count <= 3) XLog.i(TAG, "平板判定被调用（第 $count 次）：$key")
    }

    /** 显示参数中的登录按钮。 */
    fun showButtons(args: List<Any?>): Int {
        var count = 0
        for (arg in args.filterIsInstance<Button>()) {
            try {
                if (arg.visibility != View.VISIBLE) {
                    arg.visibility = View.VISIBLE
                    count++
                }
            } catch (_: Throwable) {
            }
            return count
        }
        return count
    }
}
