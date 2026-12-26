package com.x.diagnostics

import android.content.SharedPreferences
import java.util.concurrent.ConcurrentHashMap

/**
 * 功能运行期原因记录。
 *
 * 功能安装或运行时发现宿主接口不可用，按必需或部分限制写入诊断；
 * 恢复后按原因前缀清掉，不覆盖必需能力故障。
 */
object FeatureCapability {

    private const val SOURCE = "runtime"

    @Volatile
    private var preferences: SharedPreferences? = null

    /** 运行期去重：同一功能对同一原因只写一次。 */
    private val runtimeReported = ConcurrentHashMap<String, String>()

    /** 绑定诊断配置，供运行期上报使用。 */
    fun bind(target: SharedPreferences?) {
        preferences = target
    }

    /** 记录运行期失败原因；已有必需能力故障时只保留原故障。 */
    fun runtimeFailure(id: String, error: String, required: Boolean = false) {
        val prefs = preferences ?: return
        val failed = prefs.getBoolean(XDiagnostics.installationFailedKey(id), false) &&
                XDiagnostics.validIssueSource(prefs.getString(XDiagnostics.issueSourceKey(id), null))
        if (!required && failed) return
        val key = (if (required) "1|" else "0|") + error
        if (runtimeReported.put(id, key) == key) return
        XDiagnostics.recordFeatureIssue(prefs, id, error, required, source = SOURCE)
    }

    /** 恢复后清掉同一前缀的运行期原因。 */
    fun clearRuntime(id: String, prefix: String) {
        val reported = runtimeReported[id]
        if (reported != null && reported.substringAfter('|').startsWith(prefix)) runtimeReported.remove(id, reported)
        XDiagnostics.clearFeatureIssue(preferences, id, prefix)
    }
}
