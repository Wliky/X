package com.x.adapt.qq

import com.x.adapt.AdaptRequest
import com.x.adapt.Resolution
import com.x.adapt.ResolveContext
import com.x.adapt.RuleTargetSpecs
import com.x.compat.CompatibilityStatus
import com.x.compat.CompatibilityResolver
import com.x.compat.HostAdapter
import com.x.core.XLog
import com.x.dex.AnchorResolver
import com.x.host.HostVersion

/** QQ 宿主适配入口：全部目标按规则锚点在运行时定位。 */
object QqTargets : HostAdapter {

    const val PUSH = "qq.push"
    const val INIT_SERVICE = "qq.init_service"
    const val LIST_UPDATE = "qq.list_update"
    const val LIST_ADD = "qq.list_add"
    const val CHAT_ITEM_BIND = "qq.chat_item_bind"
    const val MENU_ROWS = "qq.menu_rows"

    /** 长按菜单的菜单项与菜单模型：复读功能运行时造项、读项列表时用。 */
    const val MENU_ITEM_CLASS = "com.tencent.qqnt.aio.menu.b"
    const val MENU_MODEL_CLASS = "com.tencent.qqnt.aio.menu.ui.c"

    /** 缺失即阻断功能的 QQ 目标，其余目标缺失只降级。 */
    private val REQUIRED = setOf(LIST_UPDATE, LIST_ADD, CHAT_ITEM_BIND, MENU_ROWS)

    private const val TAG = "X/Adapt"

    override val hostId: String = "qq"

    override fun appliesTo(version: HostVersion): Boolean = version.isKnown

    /** 最近一次解析结果；解析完成前不给出结论。 */
    @Volatile
    private var lastStatus: CompatibilityStatus = CompatibilityStatus.UNVERIFIED

    override fun statusFor(version: HostVersion): CompatibilityStatus {
        if (!version.isKnown) return CompatibilityStatus.UNVERIFIED
        return lastStatus
    }

    override fun open(request: AdaptRequest): Resolution {
        if (!request.version.isKnown) {
            lastStatus = CompatibilityStatus.UNVERIFIED
            return Resolution.failure(this, listOf("宿主版本未知"))
        }
        var resolver: AnchorResolver? = null
        return try {
            resolver = if (request.enabled) runCatching { request.dex() }.getOrNull() else null
            val registry = RuleTargetSpecs.registry(request.ruleSet, REQUIRED)
            val wanted = (request.targetIds ?: registry.specifications().map { it.id }.toSet()) -
                    request.ruleSet.conflictIds
            val result = registry.resolve(ResolveContext(request.loader, resolver, request.onProgress), wanted)
            lastStatus = CompatibilityResolver.runtimeStatus(request.version, request.ruleSet, result.report)
            XLog.i(TAG, "QQ 目标：${lastStatus.label()} 报告：${result.report.summary()}")
            Resolution.success(this, result)
        } catch (t: Throwable) {
            lastStatus = CompatibilityStatus.UNSUPPORTED
            Resolution.failure(this, listOf("目标解析异常: ${t.javaClass.simpleName} ${t.message}"))
        } finally {
            try { resolver?.close() } catch (_: Throwable) { }
        }
    }
}
