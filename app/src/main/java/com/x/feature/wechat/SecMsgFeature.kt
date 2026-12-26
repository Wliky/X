package com.x.feature.wechat

import com.x.config.ConfigSource
import com.x.core.XLog
import com.x.diagnostics.FeatureCapability
import com.x.diagnostics.XDiagnostics
import com.x.feature.Feature
import com.x.feature.FeatureContext
import com.x.feature.FeatureRegistry
import com.x.feature.FeatureSpec
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method

private const val TAG = "X/SecMsg"

/** 安全消息：正常发送的文本消息附带安全节点，或屏蔽本机安全消息效果。 */
class SecMsgFeature : Feature {

    /** 功能元数据。 */
    override val spec: FeatureSpec = FeatureRegistry.find("sec_msg")!!

    @Volatile
    private var merge: Method? = null

    private var binding: ChatBinding? = null

    /** 安装入库注入与反安全消息钩子。 */
    override fun install(context: FeatureContext) {
        val diagnostics = context.diagnostics
        val id = spec.id
        binding = ChatBinding().apply { resolveMessageClass(context) }

        MessageInsertObserver.beforeInsert(context, id) { message -> injectMessage(context, message) }

        val mergeMethod = context.target("sec_msg_merge")
        if (mergeMethod == null || !SecMsgLogic.mergeMatches(mergeMethod)) {
            XLog.w(TAG, "安全消息节点接口缺失或签名不符")
            FeatureCapability.runtimeFailure(id, "安全消息节点接口未适配")
        } else {
            merge = mergeMethod
            FeatureCapability.clearRuntime(id, "安全消息节点接口")
        }

        val raw = context.target("sec_msg_raw_sfn")
        if (raw != null && SecMsgLogic.rawMatches(raw)) {
            installAntiSec(context.config, diagnostics, id, raw, context)
        } else {
            XLog.w(TAG, "安全消息判定接口缺失或签名不符")
            FeatureCapability.runtimeFailure(id, "反安全消息判定接口未适配")
        }

        context.hooks.onRollback { merge = null; binding = null }
    }

    /** 入库前为开关开启时发出的所有本机文本消息写入安全节点。 */
    private fun injectMessage(context: FeatureContext, message: Any?) {
        if (message == null) return
        if (!SecMsgLogic.sendEnabled(context.config)) return
        val mergeMethod = merge ?: return
        if (!mergeMethod.parameterTypes[0].isInstance(message)) return
        val info = runCatching { binding?.read(message) }.getOrNull() ?: return
        if (!SecMsgLogic.isSelfText(info.isSend, info.type)) return
        try {
            mergeMethod.invoke(null, message, SecMsgLogic.SEC_XML, false)
            XDiagnostics.hit(context.diagnostics, spec.id)
            FeatureCapability.clearRuntime(spec.id, "安全消息节点")
        } catch (error: Throwable) {
            XLog.w(TAG, "安全消息节点写入失败：${XLog.errorType(error)}")
            FeatureCapability.runtimeFailure(spec.id, "安全消息节点写入失败")
        }
    }

    /** 反安全消息：原始判定与完整判定都强制返回 false。 */
    private fun installAntiSec(
            config: ConfigSource,
            diagnostics: android.content.SharedPreferences?,
            id: String,
            raw: Method,
            context: FeatureContext
    ) {
        val full = SecMsgLogic.antiTargets(raw, context.targetList("sec_msg_full_check"))
        val targets = listOf(raw) + full
        targets.forEachIndexed { index, method ->
            val handle = context.hooks.hook(
                    method,
                    XposedInterface.Hooker { chain ->
                        if (SecMsgLogic.antiEnabled(config)) {
                            XDiagnostics.hit(diagnostics, id)
                            false
                        } else {
                            chain.proceed()
                        }
                    },
                    "x.sec_msg.anti.$index"
            )
            if (handle == null) {
                XLog.w(TAG, "反安全消息钩子安装失败：${method.name}")
                FeatureCapability.runtimeFailure(id, "反安全消息钩子安装失败")
            }
        }
        if (full.isEmpty()) {
            XLog.w(TAG, "未找到安全消息完整判定接口")
            FeatureCapability.runtimeFailure(id, "反安全消息完整判定接口未适配")
        } else {
            FeatureCapability.clearRuntime(id, "反安全消息")
        }
    }
}
