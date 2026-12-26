package com.x.diagnostics

import android.content.SharedPreferences
import com.x.core.XLog
import java.util.concurrent.ConcurrentHashMap

/**
 * 功能依赖的宿主接口检查与运行期原因记录。
 *
 * 安装期按类或成员形状检查固定名依赖，缺失时把原因写进诊断并让功能行显示待适配；
 * 运行期失败先记为部分可用的限制原因，恢复后按前缀清掉，不覆盖必需能力故障。
 */
object FeatureCapability {

    /** 必需接口缺失时的统一说明前缀。 */
    const val CHANGED = "接口已变化，待适配"

    /** 可选接口缺失时的统一说明前缀。 */
    const val PARTIAL_CHANGED = "部分接口已变化，待适配"

    private const val TAG = "X/Capability"
    private const val SOURCE = "capability"
    private const val RUNTIME_SOURCE = "runtime"

    /** 一项接口检查，[ready] 返回当前宿主是否具备该能力。 */
    class Check(val label: String, val ready: () -> Boolean)

    @Volatile
    private var preferences: SharedPreferences? = null

    /** 运行期去重：同一功能对同一原因只写一次。 */
    private val runtimeReported = ConcurrentHashMap<String, String>()

    /** 绑定诊断配置，供运行期上报使用。 */
    fun bind(target: SharedPreferences?) {
        preferences = target
    }

    /**
     * 检查功能依赖的宿主接口。
     *
     * 必需项缺失记录不可用并返回 false；可选缺失只记录为部分可用；
     * 全部就绪时清掉此前同前缀的接口问题。
     */
    fun verify(
            id: String,
            prefs: SharedPreferences?,
            required: List<Check> = emptyList(),
            optional: List<Check> = emptyList()
    ): Boolean {
        val missingRequired = required.filterNot(::ready)
        if (missingRequired.isNotEmpty()) {
            val error = CHANGED + "：" + missingRequired.joinToString("、") { it.label }
            XLog.w(TAG, "$id $error")
            XDiagnostics.recordFeatureIssue(prefs, id, error, required = true, source = SOURCE)
            return false
        }
        val missingOptional = optional.filterNot(::ready)
        if (missingOptional.isNotEmpty()) {
            val error = PARTIAL_CHANGED + "：" + missingOptional.joinToString("、") { it.label }
            XLog.w(TAG, "$id $error")
            val current = prefs?.getString(XDiagnostics.installationKey(id), null)
            if (current == null || current.startsWith(CHANGED) || current.startsWith(PARTIAL_CHANGED)) {
                XDiagnostics.recordFeatureIssue(prefs, id, error, required = false, source = SOURCE)
            }
        } else {
            XDiagnostics.clearFeatureIssue(prefs, id, CHANGED)
            XDiagnostics.clearFeatureIssue(prefs, id, PARTIAL_CHANGED)
        }
        return true
    }

    /** 记录运行期失败原因；已有必需能力故障时只保留原故障。 */
    fun runtimeFailure(id: String, error: String, required: Boolean = false) {
        val prefs = preferences ?: return
        if (!required && prefs.getBoolean(XDiagnostics.installationFailedKey(id), false)) return
        val key = (if (required) "1|" else "0|") + error
        if (runtimeReported.put(id, key) == key) return
        XDiagnostics.recordFeatureIssue(prefs, id, error, required, source = RUNTIME_SOURCE)
    }

    /** 恢复后清掉同一前缀的运行期原因。 */
    fun clearRuntime(id: String, prefix: String) {
        val reported = runtimeReported[id]
        if (reported != null && reported.substringAfter('|').startsWith(prefix)) runtimeReported.remove(id, reported)
        XDiagnostics.clearFeatureIssue(preferences, id, prefix)
    }

    /** 类能被加载即具备。 */
    fun classPresent(loader: ClassLoader, className: String): Boolean =
            runCatching { Class.forName(className, false, loader) }.isSuccess

    private fun ready(check: Check): Boolean = try {
        check.ready()
    } catch (_: Throwable) {
        false
    }
}
