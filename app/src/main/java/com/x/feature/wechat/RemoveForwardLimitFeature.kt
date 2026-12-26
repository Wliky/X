package com.x.feature.wechat

import android.content.Intent
import com.x.config.XConfig
import com.x.core.MethodDescriptor
import com.x.core.Reflect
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

private const val TAG = "X/ForwardLimit"

/** 移除转发限制：转发到多个会话时不再卡在 9 个。 */
class RemoveForwardLimitFeature : Feature {

    /** 功能元数据。 */
    override val spec: FeatureSpec = FeatureRegistry.find("remove_forward_limit")!!

    /** 接管多选页与新版转发配置的 Intent；上限判定能解析到时一并跳过。 */
    override fun install(context: FeatureContext) {
        val mvvmContact = context.target("forward_limit_mvvm_contact")
        val uic = context.target("forward_limit_uic")
        val uicContact = context.target("forward_limit_uic_contact")
        if (mvvmContact == null && uic == null && uicContact == null) {
            XLog.w(TAG, "未命中任何转发选择页，功能不可用")
            FeatureCapability.runtimeFailure(spec.id, "未命中任何转发选择页", required = true)
            return
        }
        FeatureCapability.clearRuntime(spec.id, "未命中任何转发选择页")
        val config = context.config
        val diagnostics = context.diagnostics
        val id = spec.id
        val on = {
            FeatureSwitch.on(
                    config,
                    XConfig.KEY_REMOVE_FORWARD_LIMIT,
                    XConfig.DEFAULT_REMOVE_FORWARD_LIMIT
            )
        }
        val check = context.target("forward_limit_check")
        var installed = 0
        if (check != null && ForwardLimitSignature.matches(check)) {
            context.hooks.hook(
                    check,
                    XposedInterface.Hooker { chain ->
                        if (!on()) {
                            chain.proceed()
                        } else {
                            XDiagnostics.hit(diagnostics, id)
                            false
                        }
                    },
                    "x.remove_forward_limit.check"
            )
            FeatureCapability.clearRuntime(spec.id, "转发上限判定")
            installed++
        } else {
            FeatureCapability.runtimeFailure(spec.id, "转发上限判定未命中")
        }
        val page = context.target("forward_limit_page")
        val contact = context.target("forward_limit_contact")
        for ((method, prefix) in listOf(
                page to "page",
                contact to "contact",
                mvvmContact to "mvvm_contact"
        )) {
            if (method == null || !ForwardLimitIntent.pageMatches(method)) continue
            context.hooks.hook(
                    method,
                    XposedInterface.Hooker { chain ->
                        // 页面 onCreate 里会立刻读 Intent，必须在原方法前改写。
                        if (on()) rewriteIntent(chain.thisObject)
                        chain.proceed()
                    },
                    "x.remove_forward_limit.$prefix"
            )
            installed++
        }
        if (uic != null && ForwardLimitIntent.uicMatches(uic)) {
            context.hooks.hook(
                    uic,
                    XposedInterface.Hooker { chain ->
                        if (on()) rewriteIntent(chain.thisObject)
                        chain.proceed()
                    },
                    "x.remove_forward_limit.uic"
            )
            installed++
        }
        if (uicContact != null && ForwardLimitIntent.copyMatches(uicContact)) {
            context.hooks.hook(
                    uicContact,
                    XposedInterface.Hooker { chain ->
                        val result = chain.proceed()
                        // 参数复制发生在页面构造时，复制完再改才不会被原方法的 9 覆盖。
                        val intent = chain.args.getOrNull(1) as? Intent
                        if (intent != null && on()) rewriteLimit(intent, forwardOnly = false)
                        result
                    },
                    "x.remove_forward_limit.uic_contact"
            )
            installed++
        }
        if (installed == 0) {
            FeatureCapability.runtimeFailure(spec.id, "转发限制入口未安装", required = true)
        } else {
            FeatureCapability.clearRuntime(spec.id, "转发限制入口")
        }
        XLog.i(
                TAG,
                "上限判定 " + (check?.let { MethodDescriptor.describe(it) } ?: "未命中") +
                        "，会话页 " + (page?.let { MethodDescriptor.describe(it) } ?: "未命中") +
                        "，联系人页 " + (contact?.let { MethodDescriptor.describe(it) } ?: "未命中") +
                        "，多选页 " + (mvvmContact?.let { MethodDescriptor.describe(it) } ?: "未命中") +
                        "，UIC " + (uic?.let { MethodDescriptor.describe(it) } ?: "未命中") +
                        "，UIC 复制 " + (uicContact?.let { MethodDescriptor.describe(it) } ?: "未命中")
        )
    }

    /** 改写页面 Intent 的会话数上限。 */
    private fun rewriteIntent(owner: Any?) {
        if (owner == null) return
        val intent = try {
            // getIntent 声明在 Activity/ContextWrapper 上，子类没有覆盖，必须沿父类链找。
            Reflect.methodUp(owner.javaClass, "getIntent")?.invoke(owner) as? Intent
        } catch (_: Throwable) {
            null
        } ?: return
        rewriteLimit(intent, forwardOnly = true)
    }

    /** 把上限 9 改成更高的值；转发入口写死的上限就是 9，带转发标记时其它正数上限也一并放宽。 */
    private fun rewriteLimit(intent: Intent, forwardOnly: Boolean) {
        val limit = intent.getIntExtra(EXTRA_MAX, -1)
        if (limit <= 0 || limit == REWRITE_LIMIT) return
        if (forwardOnly && limit != WECHAT_LIMIT && !forwarding(intent)) return
        intent.putExtra(EXTRA_MAX, REWRITE_LIMIT)
        intent.removeExtra(EXTRA_TIP)
        XLog.i(TAG, "转发上限已写入 Intent：$limit -> $REWRITE_LIMIT，tip 已移除")
    }

    /** Intent 是否带转发标记。 */
    private fun forwarding(intent: Intent): Boolean =
            intent.getIntExtra(EXTRA_LIST_TYPE, -1) == FORWARD_LIST_TYPE ||
                    intent.getBooleanExtra(EXTRA_FORWARD_BY_UIC, false) ||
                    intent.hasExtra(EXTRA_RETRIEVE_ID) ||
                    intent.hasExtra(EXTRA_RETRIEVE_MODEL)

    private companion object {
        const val EXTRA_LIST_TYPE = "list_type"
        const val EXTRA_FORWARD_BY_UIC = "ForwardParams_ForwardByUIC"
        const val EXTRA_RETRIEVE_ID = "Retr_Msg_Id"
        const val EXTRA_RETRIEVE_MODEL = "Retr_Msg_view_model"
        const val EXTRA_MAX = "max_limit_num"
        const val EXTRA_TIP = "too_many_member_tip_string"
        const val FORWARD_LIST_TYPE = 14
        const val WECHAT_LIMIT = 9

        /** 改写后的可选数量，直接放到整数上限，页面再按自己的规则收敛。 */
        const val REWRITE_LIMIT = Int.MAX_VALUE
    }
}

/** 转发上限判定方法签名校验：实例方法，单布尔入参，返回布尔。 */
object ForwardLimitSignature {

    /** 是否为转发上限判定方法。 */
    fun matches(method: Method): Boolean {
        val params = method.parameterTypes
        return method.returnType == java.lang.Boolean.TYPE &&
                params.size == 1 &&
                params[0] == java.lang.Boolean.TYPE &&
                !Modifier.isStatic(method.modifiers) &&
                !Modifier.isAbstract(method.modifiers)
    }
}

/** 两个 Intent 改写点的签名校验。 */
object ForwardLimitIntent {

    /** 选择页 onCreate(Bundle)。 */
    fun pageMatches(method: Method): Boolean =
            method.name == "onCreate" &&
                    method.returnType == Void.TYPE &&
                    method.parameterTypes.size == 1 &&
                    method.parameterTypes[0] == android.os.Bundle::class.java &&
                    !Modifier.isStatic(method.modifiers)

    /** 新版配置方法：无参、返回引用类型。 */
    fun uicMatches(method: Method): Boolean =
            method.parameterTypes.isEmpty() &&
                    method.returnType != Void.TYPE &&
                    !method.returnType.isPrimitive &&
                    !Modifier.isStatic(method.modifiers) &&
                    !Modifier.isAbstract(method.modifiers)

    /** 多选页参数复制：静态、两个参数（页面实例、目标 Intent）、返回 void。 */
    fun copyMatches(method: Method): Boolean =
            method.returnType == Void.TYPE &&
                    method.parameterTypes.size == 2 &&
                    method.parameterTypes[1] == Intent::class.java &&
                    Modifier.isStatic(method.modifiers)
}
