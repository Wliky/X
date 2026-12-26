package com.x.feature.wechat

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
import java.lang.reflect.Modifier

private const val TAG = "X/TypingReport"
private const val CHATTING_COMPONENT_PREFIX = "com.tencent.mm.ui.chatting.component."

/** 不显示正在输入：拦截输入状态上报。 */
class TypingReportBlockFeature : Feature {

    /** 功能元数据。 */
    override val spec: FeatureSpec = FeatureRegistry.find("block_typing_report")!!

    /** 安装输入状态上报拦截钩子。 */
    override fun install(context: FeatureContext) {
        val method = context.target("block_typing_report")
        if (method == null) {
            XLog.w(TAG, "未命中正在输入上报方法，功能不可用")
            FeatureCapability.runtimeFailure(spec.id, "正在输入上报方法未命中", required = true)
            return
        }
        if (!TypingReportSignature.matches(method)) {
            XLog.w(TAG, "正在输入上报方法签名不符：${MethodDescriptor.describe(method)}")
            FeatureCapability.runtimeFailure(spec.id, "正在输入上报方法签名不符", required = true)
            return
        }
        val config = context.config
        val diagnostics = context.diagnostics
        val id = spec.id
        val handle = context.hooks.hook(
                method,
                XposedInterface.Hooker { chain ->
                    if (!FeatureSwitch.on(
                                    config,
                                    XConfig.KEY_TYPING_REPORT_BLOCK,
                                    XConfig.DEFAULT_TYPING_REPORT_BLOCK
                            )) {
                        chain.proceed()
                    } else {
                        XDiagnostics.hit(diagnostics, id)
                        XLog.d(TAG, "已跳过正在输入上报")
                        null
                    }
                },
                "x.block_typing_report.send"
        )
        if (handle != null) FeatureCapability.clearRuntime(spec.id, "正在输入上报")
        else FeatureCapability.runtimeFailure(spec.id, "正在输入上报钩子安装失败", required = true)
        XLog.i(
                TAG,
                if (handle != null) "正在输入上报已接管: ${MethodDescriptor.describe(method)}"
                else "正在输入上报钩子安装失败"
        )
    }
}

/** 输入状态上报方法签名校验。 */
object TypingReportSignature {

    /** 是否为输入状态上报方法。 */
    fun matches(method: Method): Boolean {
        val params = method.parameterTypes
        return method.declaringClass.name.startsWith(CHATTING_COMPONENT_PREFIX) &&
                method.returnType == Void.TYPE &&
                params.size == 1 &&
                params[0] == java.lang.Integer.TYPE &&
                !Modifier.isStatic(method.modifiers) &&
                !Modifier.isAbstract(method.modifiers)
    }
}
