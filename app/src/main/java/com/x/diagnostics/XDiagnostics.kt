package com.x.diagnostics

import android.app.Application
import android.content.SharedPreferences
import android.os.Build
import android.os.Process
import com.x.adapt.TargetReport
import com.x.adapt.TargetStatus
import com.x.core.XLog
import com.x.feature.FeatureRegistry
import com.x.feature.FeatureProcess
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 运行诊断：hook 命中计数与功能健康状态。
 *
 * <p>计数先在内存累加，只在首次与每 [FLUSH_INTERVAL] 次落盘，避免在消息回调里频繁写配置；
 * 设置页读的就是这份数据。</p>
 */
object XDiagnostics {

    private const val TAG = "X/Diag"

    private const val PREFIX = "diag_"

    /** 诊断计数文件（不含 .xml），内容全部可再生。 */
    const val FILE_NAME = "x_diagnostics"

    const val KEY_VERSION = PREFIX + "version"
    const val KEY_ADAPTER = PREFIX + "adapter"
    const val KEY_STATUS = PREFIX + "status"
    const val KEY_FRAMEWORK = PREFIX + "framework"
    const val KEY_TARGET_SUMMARY = PREFIX + "target_summary"
    const val KEY_TARGETS = PREFIX + "targets"
    const val KEY_TARGET_OPTIONAL_MISSING = PREFIX + "target_optional_missing"
    const val KEY_CHECKED_AT = PREFIX + "checked_at"
    const val KEY_HOST_ID = "host_id"
    const val KEY_HOST_VERSION = "host_version"
    const val KEY_MODULE_APK = "module_apk"
    const val KEY_ADAPTATION_REPORT = "adaptation_report"
    const val KEY_ANCHOR_CANDIDATES = "anchor_candidates"
    const val KEY_ANCHOR_RESOLVED = PREFIX + "anchor_resolved"
    const val KEY_ADAPT_SOURCE = PREFIX + "adapt_source"
    const val KEY_TARGET_SNAPSHOT = PREFIX + "target_snapshot"
    const val KEY_TARGET_DRIFT = PREFIX + "target_drift"
    const val KEY_TARGET_DRIFT_DETAIL = PREFIX + "target_drift_detail"
    const val KEY_PARSE_COST = PREFIX + "parse_cost"
    const val KEY_PARSE_SLOW_FRAMES = PREFIX + "parse_slow_frames"

    private const val FLUSH_INTERVAL = 50L

    private val hitCounts = ConcurrentHashMap<String, AtomicLong>()
    private val failureCounts = ConcurrentHashMap<String, AtomicLong>()
    private val counterLock = Any()
    private val storageLock = Any()
    private val pendingCounters = HashMap<Long, MutableSet<PendingCounter>>()
    private val scheduledCounterFlushes = HashSet<Long>()
    private val disabledFeatures = HashSet<String>()
    private var counterEpoch = 0L
    private val counterWriter = Executors.newSingleThreadExecutor { task ->
        Thread(task, "X-Diagnostics").apply { isDaemon = true }
    }

    private data class PendingCounter(val id: String, val error: Boolean, val service: Boolean = false)

    private data class CounterSnapshot(
            val id: String,
            val hits: Long?,
            val failures: Long?,
            val disabled: Boolean,
            val service: Boolean
    )

    @Volatile
    private var preferences: SharedPreferences? = null

    @Volatile
    private var cachedProcessTag: String? = null

    /** 功能状态键。 */
    fun stateKey(id: String): String = PREFIX + "feature_" + id + "_state"

    /** 功能命中键。 */
    fun hitsKey(id: String): String = PREFIX + "feature_" + id + "_hits"

    /** 功能失败键。 */
    fun failuresKey(id: String): String = PREFIX + "feature_" + id + "_failures"

    /** 功能错误键。 */
    fun errorKey(id: String): String = PREFIX + "feature_" + id + "_error"

    /** 功能不可用原因键。 */
    fun blockedKey(id: String): String = PREFIX + "feature_" + id + "_blocked"

    fun installationKey(id: String): String = PREFIX + "feature_" + id + "_installation"

    fun installationFailedKey(id: String): String = PREFIX + "feature_" + id + "_installation_failed"

    fun installationDeferredKey(id: String): String = PREFIX + "feature_" + id + "_installation_deferred"

    fun issueSourceKey(id: String): String = PREFIX + "feature_" + id + "_issue_source"

    /** 最近一次运行（命中或失败）的时间戳，用来区分「装了但从没生效」。 */
    fun lastSeenKey(id: String): String = PREFIX + "feature_" + id + "_seen"

    /** 该功能最近一次写入计数的进程短名，用来区分命中发生在哪个进程。 */
    fun procKey(id: String): String = PREFIX + "feature_" + id + "_proc"

    private const val PROC_PREFIX = PREFIX + "proc_"

    private const val SOURCE_INSTALL = "install"
    private const val SOURCE_RUNTIME = "runtime"

    /** 有效的问题来源：安装期钩子失败与运行期能力限制。 */
    internal fun validIssueSource(source: String?): Boolean =
            source == SOURCE_INSTALL || source == SOURCE_RUNTIME

    /** 单进程功能记录键：值为 `命中|失败|状态|错误|时间`，多进程各写各的。 */
    fun procKey(id: String, tag: String): String = PROC_PREFIX + id + "_" + tag

    /** 某功能在各进程留下的记录。 */
    internal fun procHealth(values: Map<String, *>, id: String): List<ProcHealth> {
        val prefix = PROC_PREFIX + id + "_"
        return try {
            values.entries.mapNotNull { entry ->
                val key = entry.key
                val value = entry.value
                if (!key.startsWith(prefix) || value !is String) return@mapNotNull null
                val parts = value.split('|')
                if (parts.size < 5) return@mapNotNull null
                ProcHealth(
                        tag = key.substring(prefix.length),
                        hits = parts[0].toLongOrNull() ?: 0L,
                        failures = parts[1].toLongOrNull() ?: 0L,
                        state = parts[2],
                        error = parts[3],
                        seen = parts[4].toLongOrNull() ?: 0L
                )
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /** 一个进程内某功能的状态与计数。 */
    internal data class ProcHealth(
            val tag: String,
            val hits: Long,
            val failures: Long,
            val state: String,
            val error: String,
            val seen: Long
    )

    /** 绑定计数落盘用的配置。 */
    fun bind(target: SharedPreferences?) {
        preferences = target
    }

    /** 功能真正处理了一次（拦截到撤回、渲染了一次时间标签等）。 */
    fun hit(preferences: SharedPreferences?, id: String) {
        bind(preferences)
        hit(id)
    }

    /** 功能真正处理了一次（拦截到撤回、渲染了一次时间标签等）。 */
    fun hit(id: String) {
        bump(hitCounts, id, false)
    }

    /** 功能处理过程中出现异常或写入失败。 */
    fun fail(id: String) {
        bump(failureCounts, id, true)
    }

    /** 外部接口或服务返回失败：只累计失败次数与时长，功能状态保持原样。 */
    fun serviceFailure(id: String) {
        bump(failureCounts, id, true, true)
    }

    /** 本进程累计命中次数。 */
    fun hits(id: String): Long = hitCounts[id]?.get() ?: 0L

    /** 本进程累计失败次数。 */
    fun failures(id: String): Long = failureCounts[id]?.get() ?: 0L

    /**
     * 设置页「重置诊断统计」。
     *
     * <p>内存计数必须一起清：只清磁盘的话下一次累加会把旧值原样写回去。</p>
     */
    fun reset(target: SharedPreferences?) {
        synchronized(storageLock) {
            synchronized(counterLock) {
                counterEpoch++
                hitCounts.clear()
                failureCounts.clear()
                pendingCounters.clear()
                scheduledCounterFlushes.clear()
            }
            if (target == null) return
            try {
                val editor = target.edit()
                for (key in target.all.keys) {
                    if (key != null && key.startsWith(PREFIX)) editor.remove(key)
                }
                editor.apply()
            } catch (_: Throwable) {
            }
        }
    }

    /** 适配检查记录。 */
    data class AdaptationRecord(
            val hostId: String,
            val hostVersion: String,
            val moduleVersion: String,
            val moduleApk: String?,
            val status: String,
            val candidates: Int,
            val missing: List<String>,
            val resolved: Int = (candidates - missing.size).coerceAtLeast(0)
    ) {
        /** 记录正文。 */
        fun report(): String = buildString {
            append(com.x.host.HostRegistry.all().firstOrNull { it.id == hostId }?.label ?: "宿主")
                    .append(' ').append(hostVersion).append('\n')
            append("模块 ").append(moduleVersion).append('\n')
            append("适配状态 ").append(status).append('\n')
            append("锚点 候选=").append(candidates).append(" 缺失=").append(missing.size)
            if (missing.isNotEmpty()) append('\n').append("缺失: ").append(missing.joinToString(", "))
        }
    }

    /**
     * 写入适配快照。
     *
     * <p>解析统计一栏放自动适配、命中与缺失的统计，适配状态一栏放档位名，
     * 两栏口径不同，不能混用同一份字符串。</p>
     */
    fun record(
            preferences: SharedPreferences?,
            record: AdaptationRecord,
            framework: String = "",
            targetSummary: String = "",
            targets: List<String> = emptyList(),
            optionalMissing: List<String> = emptyList(),
            source: AdaptSource = AdaptSource.NONE,
            descriptors: List<String> = emptyList(),
            rulesVersion: Int = 0,
            checkedAt: String = checkedAt()
    ) {
        if (preferences == null) return
        val drift = driftOf(preferences, record, rulesVersion, descriptors)
        try {
            preferences.edit()
                    .putString(KEY_HOST_ID, record.hostId)
                    .putString(KEY_HOST_VERSION, record.hostVersion)
                    .putString(KEY_MODULE_APK, record.moduleApk)
                    .putString(KEY_VERSION, record.hostVersion)
                    .putString(KEY_ADAPTER, targetSummary.ifEmpty { record.status })
                    .putString(KEY_STATUS, record.status)
                    .putString(KEY_FRAMEWORK, framework)
                    .putString(KEY_TARGET_SUMMARY, targetSummary.ifEmpty { record.report() })
                    .putString(KEY_TARGETS, targets.joinToString(" | "))
                    .putString(KEY_TARGET_OPTIONAL_MISSING, optionalMissing.joinToString(" | "))
                    .putString(KEY_CHECKED_AT, checkedAt)
                    .putString(KEY_ADAPTATION_REPORT, record.report())
                    .putInt(KEY_ANCHOR_CANDIDATES, record.candidates)
                    .putInt(KEY_ANCHOR_RESOLVED, record.resolved)
                    .putString(KEY_ADAPT_SOURCE, source.value())
                    .putInt(KEY_TARGET_DRIFT, drift.first)
                    .putString(KEY_TARGET_DRIFT_DETAIL, drift.second)
                    .apply()
        } catch (_: Throwable) {
        }
    }

    /**
     * 与上次同一宿主版本、同一份规则解析出的目标描述符比对。
     *
     * <p>命中数只证明唯一，描述符才能证明「还是那个类/方法」。版本或规则变了会换新基线，
     * 那不叫漂移；只有版本和规则都没变、目标却变了，才是宿主静默改写实现。</p>
     *
     * @return 漂移条目数与明细
     */
    private fun driftOf(
            preferences: SharedPreferences,
            record: AdaptationRecord,
            rulesVersion: Int,
            descriptors: List<String>
    ): Pair<Int, String> {
        if (descriptors.isEmpty()) return 0 to ""
        val header = "${record.hostId}|${record.hostVersion}|$rulesVersion"
        val current = descriptors.sorted()
        val previous = preferences.getString(KEY_TARGET_SNAPSHOT, null)
        val snapshot = buildString {
            append(header)
            for (line in current) append('\n').append(line)
        }
        preferences.edit().putString(KEY_TARGET_SNAPSHOT, snapshot).apply()
        val old = previous?.lineSequence()?.toList().orEmpty()
        // 还没有基线：-1 表示「本次才记下」，页面不该说成「一致」。
        if (old.isEmpty()) {
            XLog.i(TAG, "目标基线已记录：${current.size} 项")
            return -1 to ""
        }
        // 版本或规则变了：换基线，不叫漂移。
        if (old.firstOrNull() != header) {
            XLog.i(TAG, "目标基线已切换：$header（${current.size} 项）")
            return 0 to ""
        }
        val changed = diffEntries(old.drop(1), current)
        if (changed.isEmpty()) return 0 to ""
        val detail = changed.joinToString(", ")
        XLog.w(TAG, "目标漂移 ${changed.size} 项：$detail")
        return changed.size to detail
    }

    /**
     * 两组 `id=描述符` 的差异：`+` 新增、`-` 消失、`~` 描述符变了。
     *
     * <p>单独抽出来是为了能在 JVM 单测里覆盖，不依赖 SharedPreferences。</p>
     */
    internal fun diffEntries(before: List<String>, after: List<String>): List<String> {
        val old = before.mapNotNull(::splitEntry).toMap()
        val now = after.mapNotNull(::splitEntry).toMap()
        return buildList {
            now.keys.filter { it !in old }.sorted().forEach { add("+$it") }
            old.keys.filter { it !in now }.sorted().forEach { add("-$it") }
            now.keys.filter { it in old && old[it] != now[it] }
                    .sorted()
                    .forEach { add("~$it") }
        }
    }

    /** `id=描述符` 拆成键值，描述符里可能带等号，只按第一个切。 */
    private fun splitEntry(line: String): Pair<String, String>? {
        val index = line.indexOf('=')
        if (index <= 0) return null
        return line.substring(0, index) to line.substring(index + 1)
    }

    /**
     * 记录每个功能的可用性。
     *
     * <p>目标缺失、安装异常、开关关闭都会让功能跑不起来，状态与原因一并写入，
     * 设置页据此置灰开关并说明原因。功能声明的必需目标没有全部命中就算不可用。</p>
     */
    fun recordFeatureStates(
            preferences: SharedPreferences?,
            hostId: String,
            report: TargetReport,
            installed: Set<String>,
            failed: Map<String, String>,
            disabled: Set<String> = emptySet(),
            processKinds: Set<FeatureProcess> = setOf(FeatureProcess.MAIN),
            authoritative: Boolean = true,
            partial: Map<String, String> = emptyMap(),
            deferred: Map<String, String> = emptyMap()
    ) {
        if (preferences == null) return
        synchronized(storageLock) {
            try {
                val values = preferences.all
                val editor = preferences.edit()
                for (spec in FeatureRegistry.of(hostId)) {
                    if ((!spec.toggleable && !spec.locked) || spec.processes.none { it in processKinds }) continue
                    val id = spec.id
                    // 空报告只表示本轮没有目标状态，不把未知状态误判成目标缺失。
                    val blocking = if (report.entries().isEmpty()) emptyList() else {
                        spec.requiredTargets.filter { report.statusOf(it) != TargetStatus.RESOLVED }
                    }
                    val active = !disabled.contains(id) && installed.contains(id) && !failed.containsKey(id)
                    synchronized(counterLock) {
                        if (active) disabledFeatures.remove(id) else disabledFeatures.add(id)
                    }
                    val localHits = hits(id)
                    if (authoritative && localHits > (values[hitsKey(id)] as? Long ?: 0L)) {
                        editor.putLong(hitsKey(id), localHits)
                        editor.putString(procKey(id), processTag())
                    }
                    val localFailures = failures(id)
                    if (authoritative && localFailures > (values[failuresKey(id)] as? Long ?: 0L)) {
                        editor.putLong(failuresKey(id), localFailures)
                        editor.putString(procKey(id), processTag())
                    }
                    val storedIssue = values[installationKey(id)] as? String
                    val storedSource = values[issueSourceKey(id)] as? String
                    val legacyIssue = !storedIssue.isNullOrEmpty() && !validIssueSource(storedSource)
                    val storedFailed = values[installationFailedKey(id)] as? Boolean ?: false
                    val storedDeferred = values[installationDeferredKey(id)] as? Boolean ?: false
                    val preserveIssue = authoritative &&
                            failed[id] == null && partial[id] == null && deferred[id] == null &&
                            !storedIssue.isNullOrEmpty() && validIssueSource(storedSource)
                    val effectiveError = failed[id] ?: partial[id] ?: deferred[id] ?:
                            if (preserveIssue) storedIssue.orEmpty() else ""
                    val effectiveFailed = failed.containsKey(id) || (preserveIssue && storedFailed)
                    val state = when {
                        blocking.isNotEmpty() -> HealthState.TARGET_MISSING
                        effectiveFailed -> HealthState.ERROR
                        deferred.containsKey(id) || preserveIssue && storedDeferred -> HealthState.DEFERRED
                        partial.containsKey(id) || preserveIssue -> HealthState.PARTIAL
                        disabled.contains(id) || !installed.contains(id) -> HealthState.DISABLED
                        hits(id) > 0L -> HealthState.TRIGGERED
                        authoritative && values[stateKey(id)] == HealthState.TRIGGERED.name -> HealthState.TRIGGERED
                        else -> HealthState.READY
                    }
                    val error = effectiveError
                    if (authoritative) {
                        when {
                            failed.containsKey(id) -> editor.putString(installationKey(id), error)
                                    .putString(issueSourceKey(id), SOURCE_INSTALL)
                                    .putBoolean(installationFailedKey(id), true)
                                    .putBoolean(installationDeferredKey(id), false)
                            partial.containsKey(id) -> editor.putString(installationKey(id), error)
                                    .putString(issueSourceKey(id), SOURCE_INSTALL)
                                    .putBoolean(installationFailedKey(id), false)
                                    .putBoolean(installationDeferredKey(id), false)
                            deferred.containsKey(id) -> editor.putString(installationKey(id), error)
                                    .putString(issueSourceKey(id), SOURCE_INSTALL)
                                    .putBoolean(installationFailedKey(id), false)
                                    .putBoolean(installationDeferredKey(id), true)
                            preserveIssue -> Unit
                            else -> editor.remove(installationKey(id))
                                    .remove(issueSourceKey(id))
                                    .remove(installationFailedKey(id))
                                    .remove(installationDeferredKey(id))
                                    .remove(errorKey(id))
                        }
                        if (legacyIssue) {
                            rewriteLegacyProc(editor, values, id, storedIssue.orEmpty())
                        }
                        editor.putString(stateKey(id), state.name)
                        if (blocking.isNotEmpty()) {
                            editor.putString(
                                    blockedKey(id),
                                    "缺少 " + blocking.joinToString("、") { report.displayOf(it) }
                            )
                        } else {
                            editor.remove(blockedKey(id))
                        }
                        if (failed.containsKey(id) || partial.containsKey(id) || deferred.containsKey(id) ||
                                preserveIssue) {
                            editor.putString(errorKey(id), error)
                        }
                    }
                    updateProc(
                            preferences,
                            id,
                            hits = localHits,
                            failures = localFailures,
                            state = state.name,
                            error = error,
                            editor = editor,
                            values = values
                    )
                }
                editor.apply()
            } catch (_: Throwable) {
            }
        }
    }

    /** 旧来源问题不再作为有效记录，把同文本的进程残留复位，避免多进程汇总继续报异常。 */
    private fun rewriteLegacyProc(
            editor: SharedPreferences.Editor,
            values: Map<String, *>,
            id: String,
            issue: String
    ) {
        val prefix = PROC_PREFIX + id + "_"
        val text = issue.replace('|', ';')
        for ((key, value) in values) {
            if (!key.startsWith(prefix)) continue
            val parts = (value as? String)?.split('|') ?: continue
            if (parts.size < 5 || parts[3] != text) continue
            val state = parts[2]
            if (state != HealthState.ERROR.name && state != HealthState.PARTIAL.name &&
                    state != HealthState.DEFERRED.name) continue
            editor.putString(
                    key,
                    parts[0] + "|" + parts[1] + "|" + HealthState.READY.name + "||" + parts[4]
            )
        }
    }

    /** 更新开关状态并保留未恢复的安装异常。 */
    fun setEnabled(preferences: SharedPreferences?, id: String, enabled: Boolean) {
        if (preferences == null) return
        synchronized(storageLock) {
            synchronized(counterLock) {
                if (enabled) disabledFeatures.remove(id) else disabledFeatures.add(id)
            }
            try {
                val editor = preferences.edit()
                val previous = HealthState.from(preferences.getString(stateKey(id), null).orEmpty())
                val issue = preferences.getString(installationKey(id), null)
                val source = preferences.getString(issueSourceKey(id), null)
                val validIssue = !issue.isNullOrEmpty() && validIssueSource(source)
                val blocked = preferences.getString(blockedKey(id), null)
                val state = when {
                    !blocked.isNullOrEmpty() -> HealthState.TARGET_MISSING
                    validIssue && preferences.getBoolean(installationFailedKey(id), false) -> HealthState.ERROR
                    validIssue && preferences.getBoolean(installationDeferredKey(id), false) -> HealthState.DEFERRED
                    validIssue -> HealthState.PARTIAL
                    !enabled -> HealthState.DISABLED
                    previous == HealthState.TRIGGERED -> HealthState.TRIGGERED
                    else -> HealthState.READY
                }
                editor.putString(stateKey(id), state.name)
                if (!validIssue) {
                    editor.remove(installationKey(id))
                            .remove(issueSourceKey(id))
                            .remove(installationFailedKey(id))
                            .remove(installationDeferredKey(id))
                            .remove(errorKey(id))
                }
                editor.apply()
            } catch (_: Throwable) {
            }
        }
    }

    fun recordInstallIssue(preferences: SharedPreferences?, id: String, hook: String, required: Boolean) {
        recordFeatureIssue(
                preferences, id,
                "${if (required) "必需" else "辅助"}钩子安装失败：$hook",
                required, source = SOURCE_INSTALL
        )
    }

    /** 记录明确的功能限制或必需能力失败。 */
    fun recordFeatureIssue(preferences: SharedPreferences?, id: String, error: String, required: Boolean,
                           source: String = "runtime") {
        if (preferences == null) return
        synchronized(storageLock) {
            val state = if (required) HealthState.ERROR else HealthState.PARTIAL
            try {
                val editor = preferences.edit().putString(installationKey(id), error)
                        .putString(issueSourceKey(id), source)
                        .putBoolean(installationFailedKey(id), required)
                        .putBoolean(installationDeferredKey(id), false).putString(errorKey(id), error)
                val disabled = synchronized(counterLock) { id in disabledFeatures }
                if (!disabled) editor.putString(stateKey(id), state.name)
                updateProc(preferences, id, state = state.name, error = error, editor = editor)
                editor.apply()
            } catch (_: Throwable) { }
        }
    }

    /** 运行期问题恢复后清掉记录，按文本前缀匹配，避免误清其它原因。 */
    fun clearFeatureIssue(preferences: SharedPreferences?, id: String, prefix: String) {
        if (preferences == null) return
        synchronized(storageLock) {
            try {
                val current = preferences.getString(installationKey(id), null)
                if (current == null || !current.startsWith(prefix)) return
                val blocked = preferences.getString(blockedKey(id), null)
                val disabled = synchronized(counterLock) { id in disabledFeatures }
                val state = when {
                    !blocked.isNullOrEmpty() -> HealthState.TARGET_MISSING
                    disabled -> HealthState.DISABLED
                    hits(id) > 0L -> HealthState.TRIGGERED
                    else -> HealthState.READY
                }
                val editor = preferences.edit().remove(installationKey(id))
                        .remove(issueSourceKey(id))
                        .remove(installationFailedKey(id)).remove(installationDeferredKey(id)).remove(errorKey(id))
                        .putString(stateKey(id), state.name)
                updateProc(preferences, id, state = state.name, error = "", editor = editor)
                editor.apply()
            } catch (_: Throwable) {
            }
        }
    }

    /** 可选能力恢复后，只清理同一条部分可用记录，不覆盖必需失败或新问题。 */
    fun clearInstallIssue(preferences: SharedPreferences?, id: String, expected: String) {
        if (preferences == null) return
        synchronized(storageLock) {
            try {
                if (preferences.getString(installationKey(id), null) != expected ||
                        preferences.getBoolean(installationFailedKey(id), false)) return
                val disabled = synchronized(counterLock) { id in disabledFeatures } ||
                        preferences.getString(stateKey(id), null) == HealthState.DISABLED.name
                val state = when {
                    disabled -> HealthState.DISABLED
                    hits(id) > 0L -> HealthState.TRIGGERED
                    else -> HealthState.READY
                }.name
                val editor = preferences.edit().remove(installationKey(id))
                        .remove(issueSourceKey(id))
                        .remove(installationFailedKey(id)).remove(installationDeferredKey(id))
                        .remove(errorKey(id)).putString(stateKey(id), state)
                updateProc(preferences, id, state = state, error = "", editor = editor)
                editor.apply()
            } catch (_: Throwable) {
            }
        }
    }

    /** 安装重试前记录旧安装问题。 */
    fun installationIssue(preferences: SharedPreferences?, id: String): String? = synchronized(storageLock) {
        try {
            if (preferences?.getString(issueSourceKey(id), null) == SOURCE_INSTALL) {
                preferences.getString(installationKey(id), null)
            } else null
        } catch (_: Throwable) { null }
    }

    /** 成功重装后仅清理该次安装前的同一条安装问题。 */
    fun clearRecoveredInstallation(preferences: SharedPreferences?, id: String, expected: String?) {
        if (expected == null || preferences == null) return
        synchronized(storageLock) {
            if (installationIssue(preferences, id) != expected) return
            clearFeatureIssue(preferences, id, expected)
        }
    }

    /** 记下本轮解析总耗时，页面用来判断缓存到底省了多少时间。 */
    fun recordParseCost(preferences: SharedPreferences?, costMs: Long) {
        if (preferences == null || costMs < 0L) return
        try {
            preferences.edit().putLong(KEY_PARSE_COST, costMs).apply()
        } catch (_: Throwable) {
        }
    }

    /** 记下本轮解析期主线程卡顿帧数；纯缓存命中也写 0，避免页面沿用上一轮的数字。 */
    fun recordParseFrames(preferences: SharedPreferences?, slowFrames: Int) {
        if (preferences == null || slowFrames < 0) return
        try {
            preferences.edit().putInt(KEY_PARSE_SLOW_FRAMES, slowFrames).apply()
        } catch (_: Throwable) {
        }
    }

    /** 采集时间。 */
    fun checkedAt(): String =
            SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date())

    private fun bump(counters: ConcurrentHashMap<String, AtomicLong>, id: String, error: Boolean, service: Boolean = false) {
        val value: Long
        synchronized(counterLock) {
            value = counters.getOrPut(id) { AtomicLong() }.incrementAndGet()
            if ((value == 1L || value % FLUSH_INTERVAL == 0L) && preferences != null) {
                val epoch = counterEpoch
                pendingCounters.getOrPut(epoch) { LinkedHashSet() }.add(PendingCounter(id, error, service))
                if (scheduledCounterFlushes.add(epoch)) {
                    counterWriter.execute { flushCounters(epoch) }
                }
            }
        }
        if (value == 1L) {
            val first = when {
                service -> "首次接口失败："
                error -> "首次失败："
                else -> "首次命中："
            }
            XLog.i(TAG, first + id)
        }
    }

    private fun flushCounters(epoch: Long) {
        synchronized(storageLock) {
            val (current, counters) = synchronized(counterLock) {
                val pending = pendingCounters.remove(epoch).orEmpty()
                scheduledCounterFlushes.remove(epoch)
                if (epoch != counterEpoch || pending.isEmpty()) return
                val target = preferences ?: return
                target to pending.groupBy { it.id }.map { (id, changes) ->
                    CounterSnapshot(
                            id,
                            hitCounts[id]?.get().takeIf { changes.any { !it.error } },
                            failureCounts[id]?.get().takeIf { changes.any { it.error } },
                            id in disabledFeatures,
                            changes.all { it.service }
                    )
                }
            }
            try {
                val editor = current.edit()
                for (counter in counters) {
                    val counts = listOf(hitsKey(counter.id) to counter.hits,
                            failuresKey(counter.id) to counter.failures)
                    for ((key, value) in counts) {
                        if (value == null || value <= current.getLong(key, 0L)) continue
                        editor.putLong(key, value)
                                .putString(procKey(counter.id), processTag())
                                .putLong(lastSeenKey(counter.id), System.currentTimeMillis())
                    }
                    val previousState = current.getString(stateKey(counter.id), null)
                    val installationIssue = current.getString(installationKey(counter.id), null)
                    val issueSource = current.getString(issueSourceKey(counter.id), null)
                    val validIssue = !installationIssue.isNullOrEmpty() && validIssueSource(issueSource)
                    val state = when {
                        counter.failures != null && !counter.service -> HealthState.ERROR.name
                        counter.hits != null -> when {
                            validIssue && (previousState == HealthState.PARTIAL.name ||
                                    previousState == HealthState.DEFERRED.name ||
                                    previousState == HealthState.ERROR.name) -> previousState
                            else -> HealthState.TRIGGERED.name
                        }
                        else -> null
                    }
                    val activeState = state.takeUnless { counter.disabled }
                    if (activeState != null) editor.putString(stateKey(counter.id), activeState)
                    updateProc(
                            current,
                            counter.id,
                            hits = counter.hits,
                            failures = counter.failures,
                            state = activeState,
                            editor = editor
                    )
                }
                editor.apply()
            } catch (_: Throwable) {
            }
        }
    }

    internal fun awaitCounterWritesForTest(timeoutMillis: Long = 5_000L): Boolean =
            try {
                counterWriter.submit {}.get(timeoutMillis, TimeUnit.MILLISECONDS)
                true
            } catch (_: Throwable) {
                false
            }

    /**
     * 写本进程这条功能记录，没传的字段沿用旧值。
     *
     * <p>状态在启动安装时写一次、命中时又写一次，两个入口都各写整行会互相覆盖，
     * 所以这里按字段合并。错误文本里的竖线要替换掉，否则会拆坏五段格式。</p>
     */
    private fun updateProc(
            preferences: SharedPreferences,
            id: String,
            hits: Long? = null,
            failures: Long? = null,
            state: String? = null,
            error: String? = null,
            editor: SharedPreferences.Editor? = null,
            values: Map<String, *>? = null
    ) {
        try {
            val tag = processTag()
            val key = procKey(id, tag)
            val old = (if (values == null) preferences.getString(key, null)
                else values[key] as? String)?.split('|')
            val oldHits = old?.getOrNull(0)?.toLongOrNull() ?: 0L
            val oldFailures = old?.getOrNull(1)?.toLongOrNull() ?: 0L
            val oldState = old?.getOrNull(2).orEmpty()
            val oldError = old?.getOrNull(3).orEmpty()
            val oldSeen = old?.getOrNull(4)?.toLongOrNull() ?: 0L
            val touched = hits != null || failures != null || state != null
            val line = maxOf(oldHits, hits ?: 0L).toString() + "|" +
                    maxOf(oldFailures, failures ?: 0L).toString() + "|" +
                    (state ?: oldState) + "|" +
                    (error ?: oldError).replace('|', ';') + "|" +
                    (if (touched) System.currentTimeMillis() else oldSeen)
            val target = editor ?: preferences.edit()
            target.putString(key, line)
            if (editor == null) target.apply()
        } catch (_: Throwable) {
        }
    }

    /** 当前进程短名，多进程共写同一份诊断时用来标注计数来源。 */
    private fun processTag(): String {
        cachedProcessTag?.let { return it }
        val tag = try {
            val name = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                Application.getProcessName()
            } else {
                null
            }
            (name ?: ("pid" + Process.myPid())).substringAfterLast(':').ifEmpty { "main" }
        } catch (_: Throwable) {
            "pid" + Process.myPid()
        }
        cachedProcessTag = tag
        return tag
    }

}
