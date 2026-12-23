package com.x.diagnostics

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import com.x.BuildConfig
import com.x.adapt.TargetReport
import com.x.adapt.TargetStatus
import com.x.core.XLog
import com.x.compat.CompatibilityStatus
import com.x.feature.FeatureRegistry
import com.x.feature.InstallReport
import com.x.host.HostRegistry
import com.x.host.XActivity
import com.x.ui.XAdaptationOverlay
import com.x.ui.XParseProgress
import com.x.ui.PendingRestartState
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** 宿主适配检查、报告确认与重启提示。 */
object AdaptationCheck {

    private const val TAG = "X/Adaptation"

    const val KEY_FINGERPRINT = "adaptation_fingerprint"
    const val KEY_PENDING_REPORT = "adaptation_pending_report"
    const val KEY_PENDING_ISSUES = "adaptation_pending_issues"

    /** 弹窗正文按行展示用的事实，缺失时退回 [Result.body] 的整段文本。 */
    const val KEY_PENDING_FACTS = "adaptation_pending_facts"

    /** 本轮需要重启，弹窗主按钮给「立即重启」。 */
    const val KEY_PENDING_RESTART = "adaptation_pending_restart"

    /** 已确认的报告指纹：跨重启沿用，同一个问题只弹一次。 */
    const val KEY_ACK_FINGERPRINT = "adaptation_ack_fingerprint"

    /** 早期版本写过的报告指纹键，当前没有读取方。 */
    private val LEGACY_KEYS = listOf("adaptation_restart_notice_fp", "adaptation_acknowledged_fp")

    /** 清掉早期版本遗留的报告指纹。 */
    fun clearLegacyKeys(preferences: SharedPreferences?) {
        val prefs = preferences ?: return
        val stale = LEGACY_KEYS.filter { prefs.contains(it) }
        if (stale.isEmpty()) return
        prefs.edit().apply { stale.forEach { remove(it) } }.apply()
    }

    /** 当前进程内用户已确认的报告。 */
    @Volatile
    private var acknowledgedFingerprint = ""

    private const val RETRY_INTERVAL_MS = 500L
    private const val RETRY_LIMIT = 60

    /** 报告首次排期前的等待，避开宿主启动首帧。 */
    private const val FIRST_SHOW_DELAY_MS = 300L
    private const val SETTLE_DELAY_MS = 1_200L

    /** 适配弹窗刚关掉时等一小会儿再补弹报告，避免两窗一关一开贴着抖动。 */
    private const val RETRY_AFTER_CLOSE_MS = 400L

    /** 当前宿主主界面。闪屏还没走时只认它，避免报告挂到启动链上的临时页面。 */
    @Volatile
    private var mainPage = ""

    /** 主界面类名自带 Splash 的宿主（QQ），不能按名字把主界面当加载页。 */
    @Volatile
    private var splashIsMainPage = false

    private val showing = AtomicBoolean(false)
    private val rechecking = AtomicBoolean(false)
    private val showGeneration = AtomicInteger()
    private val reportGeneration = AtomicInteger()
    private val main by lazy { Handler(Looper.getMainLooper()) }

    @Volatile
    private var activeReportFingerprint = ""

    /** 本进程是否已经处理过上一会话遗留的重启提示，保证只清一次。 */
    private val staleCleared = AtomicBoolean(false)

    /**
     * 闪屏页是否已经离场。
     *
     * <p>冷启动时前台还是微信的闪屏页，弹上去会跟着一起销毁；闪屏页一 onPause
     * 就说明主界面要来了，从这一刻起任意可用页面都能承接弹窗。</p>
     */
    @Volatile
    private var splashGone = false

    /** 本次初始化是否全绿，决定过期报告要不要写回去重弹。 */
    @Volatile
    private var healthy = false

    @Volatile
    private var rechecker: ((Boolean) -> Result)? = null

    @Volatile
    private var latestResult: Result? = null
    @Volatile private var history: AdaptationHistory? = null
    private const val LAST_PASS = "adaptation_last_pass"
    private val observers = java.util.concurrent.CopyOnWriteArraySet<() -> Unit>()

    internal fun observe(observer: () -> Unit): () -> Unit {
        observers.add(observer)
        return { observers.remove(observer) }
    }

    private fun recordCheck(prefs: SharedPreferences, result: Result, reason: String) {
        val now = System.currentTimeMillis()
        val passed = result.isHealthy && result.report.partial.isEmpty() && result.report.deferred.isEmpty() &&
                !result.environmentIncomplete && result.waitingFeatures.isEmpty()
        if (passed) prefs.edit().putLong(LAST_PASS, now).apply()
        history = AdaptationHistory(reason, now, if (passed) now else prefs.getLong(LAST_PASS, 0L))
    }

    @Volatile
    private var initializationFailure: String? = null

    /** 当前进程最近一次适配的完整诊断。 */
    fun diagnostic(): AdaptationDiagnostic? {
        val result = latestResult
        if (result != null) return AdaptationDiagnostic(result.body(), result.facts(), result.issues, history)
        val failure = initializationFailure ?: return null
        return AdaptationDiagnostic(
                "适配未完成：$failure", AdaptationFacts.EMPTY,
                listOf(AdaptationIssue("initialization", "未完成", failure, name = "宿主适配"))
        )
    }

    /** 最近一次传入的配置，供弹窗关闭后立刻补弹报告。 */
    @Volatile
    private var lastPreferences: SharedPreferences? = null

    /** 一次启动的检查结果。 */
    data class Result(
            val hostId: String,
            val hostLabel: String,
            val moduleVersion: String,
            val moduleStamp: String,
            val status: String,
            /** 来源统计，例如「自动 40 / 命中 40 / 缺失 0」。 */
            val adaptation: String,
            val report: InstallReport,
            val missing: List<String>,
            val literalIds: List<String>,
            val ready: Int,
            val triggered: Int,
            val hotUpdate: String,
            /** 逐目标解析记录，用来展开每条问题的原因；为空时明细只有功能级的降级/失败。 */
            val targets: TargetReport? = null,
            val rulesVersion: Int = 0,
            val environment: String = "",
            val failures: List<String> = emptyList(),
            val enabledFeatures: Set<String> = FeatureRegistry.of(hostId)
                    .filter { it.locked || !it.toggleable || it.defaultEnabled }.map { it.id }.toSet(),
            val waitingFeatures: Set<String> = emptySet(),
            val environmentIncomplete: Boolean = false
    ) {

        /** 没有降级、没有安装失败、没有必需目标缺失。 */
        val isHealthy: Boolean
            get() = report.degraded.isEmpty() && report.failed.isEmpty() && missing.isEmpty() &&
                    targets?.blockingUnresolvedIds().orEmpty().isEmpty() && failures.isEmpty() &&
                    status == CompatibilityStatus.AUTO.label()

        /** 待修条目：目标缺失/歧义/阻塞加上功能降级/安装失败，按 id 去重。 */
        val issues: List<AdaptationIssue>
            get() {
                val names = targetNames()
                val list = ArrayList<AdaptationIssue>()
                targets?.entries()?.forEach { entry ->
                    if (entry.status == TargetStatus.RESOLVED) return@forEach
                    list.add(
                            AdaptationIssue(
                                    entry.id,
                                    when (entry.status) {
                                        TargetStatus.AMBIGUOUS -> "多个候选"
                                        TargetStatus.BLOCKED -> "依赖未就绪"
                                        TargetStatus.OPTIONAL_MISSING -> "可选能力缺失"
                                        else -> "缺失"
                                    },
                                    entry.detail(),
                                    expected = entry.status == TargetStatus.OPTIONAL_MISSING,
                                    name = names[entry.id] ?: entry.label
                            )
                    )
                }
                for ((id, reason) in report.degraded) {
                    list.add(AdaptationIssue(id, "降级", reason, name = featureName(id)))
                }
                for ((id, reason) in report.failed) {
                    list.add(AdaptationIssue(id, "安装失败", reason, name = featureName(id)))
                }
                for ((id, reason) in report.partial) {
                    list.add(AdaptationIssue(id, "部分可用", reason, name = featureName(id)))
                }
                for (id in missing.filter { missingId -> list.none { it.id == missingId } }) {
                    list.add(AdaptationIssue(id, "缺失", "目标未定位", name = names[id].orEmpty()))
                }
                for ((index, reason) in failures.withIndex()) {
                    list.add(AdaptationIssue("environment_$index", "适配未完成", reason, name = "宿主适配"))
                }
                return list.distinctBy { it.id + "|" + it.state }
            }

        /** 影响已开启功能的适配问题。 */
        val attentionIssues: List<AdaptationIssue>
            get() {
                val dependencies = FeatureRegistry.of(hostId).filter { it.id in enabledFeatures }
                        .flatMap { it.requiredTargets }.toSet()
                return issues.filter { issue ->
                    !issue.expected && (issue.id in dependencies || issue.id in enabledFeatures ||
                            (environmentIncomplete && enabledFeatures.isNotEmpty() &&
                                    issue.id.startsWith("environment_")))
                }
            }

        val requiresAttention: Boolean get() = attentionIssues.isNotEmpty()

        /**
         * 受影响的功能：功能本身降级/失败/部分可用，或它的必需目标缺失。
         *
         * <p>目标条目和功能降级说的是同一件事，计数要按功能去重，
         * 否则一个功能坏掉会被数成「2 项」「3 项」。</p>
         */
        val affectedFeatures: Set<String>
            get() {
                val broken = issues.filter { !it.expected }.mapTo(HashSet()) { it.id }
                val involved = report.degraded.keys + report.failed.keys + report.partial.keys
                return FeatureRegistry.of(hostId)
                        .filter { it.id in enabledFeatures }
                        .filter { spec -> spec.id in involved || spec.requiredTargets.any { it in broken } }
                        .mapTo(LinkedHashSet()) { it.id }
            }

        /** 影响已开启功能的问题数量，按功能去重。 */
        val attentionFeatureCount: Int get() = affectedFeatures.size

        /** 受影响功能的显示名，弹窗按此逐条列出，避免只说数量。 */
        val affectedFeatureTitles: List<String> get() {
            val specs = FeatureRegistry.of(hostId).associateBy { it.id }
            return affectedFeatures.map { specs[it]?.label ?: it }
        }

        /** 本轮已安装且启用的功能中，是否存在命中锚点、晚挂后需要重启才能从启动时加载的功能。 */
        val restartRelevant: Boolean
            get() = enabledFeatures.any { id ->
                val spec = FeatureRegistry.find(id) ?: return@any false
                if (id !in report.installed || id in report.disabled ||
                        id in report.degraded || id in report.failed) {
                    return@any false
                }
                (spec.requiredTargets + spec.optionalTargets).any { target ->
                    targets?.statusOf(target) == TargetStatus.RESOLVED
                }
            }

        /** 按新目标结果核对原有安装与待重启功能。 */
        fun rechecked(
                targets: TargetReport,
                failures: List<String>,
                status: String,
                environment: String,
                environmentIncomplete: Boolean = false
        ): Result {
            val specs = FeatureRegistry.of(hostId).associateBy { it.id }
            val degraded = report.degraded.mapNotNull { (id, reason) ->
                val spec = specs[id] ?: return@mapNotNull id to reason
                val missing = spec.requiredTargets.filter { targets.statusOf(it) != TargetStatus.RESOLVED }
                if (missing.isEmpty()) null else id to missing.joinToString("、")
            }.toMap()
            val previous = this.targets?.entries().orEmpty().associateBy { it.id }
            val changed = targets.entries().filter { entry ->
                entry.status == TargetStatus.RESOLVED && previous[entry.id]?.let {
                    it.status == TargetStatus.RESOLVED && it.descriptor != entry.descriptor
                } == true
            }.mapTo(HashSet()) { it.id }
            val changedBindings = report.installed.filter { id ->
                specs[id]?.requiredTargets?.any { it in changed } == true
            }
            val recovered = (report.degraded.keys - degraded.keys + changedBindings).intersect(enabledFeatures)
            return copy(
                    targets = targets, missing = targets.blockingUnresolvedIds(), adaptation = targets.summary(),
                    literalIds = targets.idsWithLiteralNames(), failures = failures,
                    status = status, environment = environment,
                    report = InstallReport(report.installed, degraded, report.failed, report.disabled, report.partial, report.deferred),
                    waitingFeatures = recovered, environmentIncomplete = environmentIncomplete
            )
        }

        /** 目标 id → 依赖它的功能名，多个功能共用时按顺序拼接。 */
        private fun targetNames(): Map<String, String> =
                FeatureRegistry.of(hostId)
                        .flatMap { spec -> spec.requiredTargets.map { id -> id to spec.label } }
                        .groupBy({ it.first }, { it.second })
                        .mapValues { (_, labels) -> labels.distinct().joinToString("、") }

        private fun featureName(id: String): String =
                FeatureRegistry.find(id)?.label.orEmpty()

        /** 目标 id 加中文名，没有解析记录时只给 id。 */
        private fun targetLabel(id: String): String = targets?.displayOf(id) ?: id

        /** 弹窗正文的行：环境、来源、安装与运行状态。 */
        fun facts(): AdaptationFacts {
            val rows = ArrayList<AdaptationFacts.Row>()
            rows.add(AdaptationFacts.Row(hostTitle(), hostLabel))
            rows.add(AdaptationFacts.Row("模块版本", "v" + moduleVersion))
            rows.add(AdaptationFacts.Row("适配状态", status))
            rows.add(AdaptationFacts.Row("解析统计", adaptation))
            if (literalIds.isNotEmpty()) {
                rows.add(
                        AdaptationFacts.Row(
                                "隐性写死名",
                                literalIds.joinToString("、") { targetLabel(it) }
                        )
                )
            }
            rows.add(
                    AdaptationFacts.Row(
                            "功能安装",
                            "已装 " + (report.installed.size - report.disabled.size) +
                                    " / 降级 " + report.degraded.size +
                                    " / 关闭 " + report.disabled.size +
                                    " / 失败 " + report.failed.size
                    )
            )
            rows.add(AdaptationFacts.Row("运行状态", "就绪 " + ready + " / 已触发 " + triggered))
            rows.add(AdaptationFacts.Row("热更新", hotUpdate))
            if (waitingFeatures.isNotEmpty()) {
                rows.add(AdaptationFacts.Row("待重启生效", waitingFeatures.joinToString("、", transform = ::featureName)))
            }
            rows.addAll(featureFacts())
            return AdaptationFacts(rows)
        }

        /** 逐项列出功能状态与它依赖的宿主接口。 */
        private fun featureFacts(): List<AdaptationFacts.Row> {
            val specs = FeatureRegistry.of(hostId)
            val owners = specs.flatMap { spec -> spec.requiredTargets + spec.optionalTargets }.toSet()
            return buildList {
                specs.forEach { spec ->
                    val declared = spec.requiredTargets + spec.optionalTargets
                    val interfaces = if (declared.isEmpty()) {
                        "无接口依赖"
                    } else {
                        declared.joinToString("、") { targetId -> targetFact(targetId) }
                    }
                    add(AdaptationFacts.Row(
                            "功能 · ${spec.label}",
                            "${featureState(spec.id)}；接口：$interfaces"
                    ))
                }
                targets?.entries()?.filter { it.id !in owners }?.forEach { entry ->
                    add(AdaptationFacts.Row(
                            "接口 · ${entry.display()}",
                            entry.result() + entry.detail().takeIf { it.isNotBlank() }
                                    ?.let { " · $it" }.orEmpty()
                    ))
                }
            }
        }

        private fun featureState(id: String): String = when {
            report.failed.containsKey(id) -> "安装失败"
            report.partial.containsKey(id) -> "部分可用"
            report.degraded.containsKey(id) -> "降级"
            id in report.disabled -> "已关闭"
            id in waitingFeatures -> "待重启"
            id in report.installed && id in enabledFeatures -> "已开启"
            id in report.installed -> "已安装"
            id in enabledFeatures -> "未安装"
            else -> "未启用"
        }

        private fun targetFact(id: String): String {
            val entry = targets?.entries()?.firstOrNull { it.id == id }
                    ?: return "$id（未记录）"
            val label = entry.label.takeIf { it.isNotBlank() } ?: id
            val detail = entry.detail().takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
            return "$label [$id] · ${entry.result()}$detail"
        }

        /** 宿主名，例如「微信」。 */
        private fun hostTitle(): String =
                HostRegistry.all().firstOrNull { it.id == hostId }?.label ?: "宿主"

        /** 当前适配报告的环境与问题指纹。 */
        fun fingerprint(): String {
            val stamp = if (BuildConfig.DEBUG) moduleStamp else "release"
            return "$hostId|$hostLabel|$moduleVersion|$stamp|r$rulesVersion|$environment|$status|$hotUpdate|$adaptation|" +
                    "${report.installed.size}|${report.degraded.size}|${report.failed.size}|" +
                    "enabled=${enabledFeatures.sorted().joinToString(",")}|" +
                    issues.map { "${it.id}:${it.state}:${it.detail}" }.sorted().joinToString(";")
        }

        /** 弹窗正文：环境与安装概况，逐条问题交给明细列表。 */
        fun body(): String = buildString {
            append(com.x.host.HostRegistry.all().firstOrNull { it.id == hostId }?.label ?: "宿主")
                    .append(' ').append(hostLabel).append('\n')
            append("模块 ").append(moduleVersion).append('\n')
            append("适配状态：").append(status).append('\n')
            append("解析统计：").append(adaptation).append('\n')
            if (literalIds.isNotEmpty()) {
                append("隐性写死名：").append(literalIds.joinToString("、") { targetLabel(it) })
                        .append('\n')
            }
            // 关闭的功能钩子也装着，但不算「已装」，否则会和「关闭」重复计数。
            append("功能安装：已装 ").append(report.installed.size - report.disabled.size)
            append(" / 降级 ").append(report.degraded.size)
            append(" / 关闭 ").append(report.disabled.size)
            append(" / 失败 ").append(report.failed.size).append('\n')
            append("运行状态：就绪 ").append(ready)
            append(" / 已触发 ").append(triggered).append('\n')
            append("热更新：").append(hotUpdate)
            if (waitingFeatures.isNotEmpty()) {
                append("\n待重启生效：").append(waitingFeatures.joinToString("、", transform = ::featureName))
            }
            append("\n\n「就绪」表示已装好但还没触发过，「已触发」表示至少处理过一次。")
        }
    }

    /** 实时重查的结论。 */
    data class Recheck(
            /** 是否真的跑了一次；false 表示上下文缺失或已有一次在跑。 */
            val ran: Boolean,
            /** 直接显示在弹窗里的一行结论。 */
            val text: String,
            /** 启动时缺失、重查成功：重启微信后依赖内部 API 的功能才会装上。 */
            val improved: Boolean,
            val result: Result? = null,
            val needsRestart: Boolean = improved
    )

    /**
     * 新进程启动：上一个进程留下的待展示报告到此作废。
     *
     * <p>那条结论的前提是「还没重启」，而现在进程已经重新起来了。继续留着它，
     * 用户每次回到前台都会收到一句早已过期的「要重启」，哪怕这次钩子已经赶上。
     * 本轮到底还需不需要重启，交给本次解析自己判断，它会重新写一份新报告。</p>
     *
     * <p>必须在 [maybeShow] 之前执行：启动时 onResume 往往早于本轮解析，
     * 不清就会先弹旧账。</p>
     */
    private fun clearStalePending(prefs: SharedPreferences) {
        if (!staleCleared.compareAndSet(false, true)) return
        val hasPending = prefs.getBoolean(KEY_PENDING_RESTART, false) ||
                prefs.contains(KEY_PENDING_REPORT)
        if (!hasPending) return
        prefs.edit()
                .remove(KEY_PENDING_REPORT)
                .remove(KEY_PENDING_ISSUES)
                .remove(KEY_PENDING_FACTS)
                .remove(KEY_PENDING_RESTART)
                .apply()
        XLog.i(TAG, "新进程启动：上一会话的待展示报告作废")
    }

    /**
     * 记录检查结果，决定是否需要提示。
     */
    fun evaluate(preferences: SharedPreferences?, result: Result) {
        if (preferences != null) recordCheck(preferences, result, "启动检查")
        evaluateNotice(preferences, result)
    }

    private fun evaluateNotice(preferences: SharedPreferences?, result: Result) {
        if (preferences == null) return
        lastPreferences = preferences
        clearStalePending(preferences)
        try {
            HostRegistry.byId(result.hostId)?.let { profile ->
                mainPage = profile.mainActivity
                splashIsMainPage = profile.mainActivity.contains("Splash")
            }
            val fingerprint = result.fingerprint()
            latestResult = result
            healthy = !result.requiresAttention
            val editor = preferences.edit()
                    .putString(KEY_FINGERPRINT, fingerprint)
            if (healthy) {
                showGeneration.incrementAndGet()
                acknowledgedFingerprint = ""
                editor.remove(KEY_PENDING_REPORT)
                        .remove(KEY_PENDING_ISSUES)
                        .remove(KEY_PENDING_FACTS)
                        .remove(KEY_PENDING_RESTART)
                        .remove(KEY_ACK_FINGERPRINT)
                        .apply()
                return
            }
            // 已确认的指纹跟着宿主配置走：同一个问题只提示一次，冷启动不再重弹。
            val acknowledged = acknowledgedFingerprint.ifEmpty {
                preferences.getString(KEY_ACK_FINGERPRINT, "").orEmpty()
            }
            if (!AdaptationPromptPolicy.shouldReport(
                            healthy, fingerprint,
                            acknowledged
                    )) {
                editor.apply()
                return
            }
            XLog.i(TAG, "生成未确认的适配报告：$fingerprint")
            editor.putString(KEY_PENDING_REPORT, result.body())
                    .putString(KEY_PENDING_ISSUES, AdaptationIssue.encode(result.issues))
                    .putString(KEY_PENDING_FACTS, result.facts().encode())
                    .putBoolean(KEY_PENDING_RESTART, false)
                    .apply()
            scheduleShow(preferences, 0)
        } catch (t: Throwable) {
            XLog.w(TAG, "适配指纹计算失败：${t.message}")
        }
    }

    /**
     * 解析收尾：合并适配报告与本轮重启提示。
     */
    fun noteParsed(
            preferences: SharedPreferences?,
            summary: String,
            late: Boolean,
            missing: Int
    ) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { noteParsed(preferences, summary, late, missing) }
            return
        }
        val prefs = preferences
        if (prefs == null) {
            XAdaptationOverlay.endParsing()
            return
        }
        val fingerprint = prefs.getString(KEY_FINGERPRINT, "").orEmpty()
        val needsRestart = AdaptationPromptPolicy.shouldSuggestRestart(late, latestResult?.restartRelevant == true)
        PendingRestartState.record("adaptation", if (needsRestart) {
            "适配在页面出现后完成，建议重启，让已就绪功能从启动时完整加载。"
        } else null)
        val pending = prefs.getString(KEY_PENDING_REPORT, "").orEmpty()
        if (!needsRestart && pending.isEmpty()) {
            XLog.i(
                    TAG,
                    "解析完成，本轮不提示重启：晚于首帧=$late，缺失=$missing"
            )
            if (healthy && XAdaptationOverlay.showParsingDone(summary, latestResult)) return
            XAdaptationOverlay.endParsing()
            return
        }
        val editor = prefs.edit().putBoolean(KEY_PENDING_RESTART, needsRestart)
        if (pending.isEmpty()) {
            editor.putString(KEY_PENDING_REPORT, latestResult?.body() ?: restartBody(summary))
                    .putString(KEY_PENDING_ISSUES, AdaptationIssue.encode(latestResult?.issues.orEmpty()))
                    .putString(KEY_PENDING_FACTS, (latestResult?.facts() ?: restartFacts(summary)).encode())
        }
        editor.apply()
        lastPreferences = prefs
        val report = prefs.getString(KEY_PENDING_REPORT, "").orEmpty()
        val issues = AdaptationIssue.decode(prefs.getString(KEY_PENDING_ISSUES, "").orEmpty())
        val facts = AdaptationFacts.decode(prefs.getString(KEY_PENDING_FACTS, "").orEmpty())
        if (XAdaptationOverlay.showReportInPlace(report, facts, issues, needsRestart,
                        latestResult?.attentionFeatureCount ?: issues.count { !it.expected },
                        latestResult?.affectedFeatureTitles.orEmpty())) {
            prefs.edit()
                    .remove(KEY_PENDING_REPORT)
                    .remove(KEY_PENDING_ISSUES)
                    .remove(KEY_PENDING_FACTS)
                    .remove(KEY_PENDING_RESTART)
                    .apply()
            XLog.i(TAG, "解析结束，适配结论并入当前弹窗：需重启=$needsRestart")
            XAdaptationOverlay.hostActivity()?.let { activity ->
                activeReportFingerprint = fingerprint
                showGeneration.incrementAndGet()
                verifyHost(prefs, activity, report, facts, issues, needsRestart)
            }
            return
        }
        XAdaptationOverlay.endParsing()
        scheduleShow(prefs, 0)
    }

    private fun restartBody(summary: String): String = buildString {
        append("目标已按当前版本重新定位。\n")
        append("适配在页面出现后完成，建议重启，让已就绪功能从启动时完整加载。\n\n")
        append("目标：").append(summary)
    }

    /** 解析或安装中断后的失败报告。 */
    fun noteFailure(preferences: SharedPreferences?, reason: String) {
        val prefs = preferences ?: run {
            XAdaptationOverlay.endParsing()
            return
        }
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { noteFailure(prefs, reason) }
            return
        }
        clearStalePending(prefs)
        healthy = false
        latestResult = null
        initializationFailure = reason
        rechecker = null
        onForeground = null
        lastPreferences = prefs
        val issue = AdaptationIssue("initialization", "未完成", reason, name = "宿主适配")
        prefs.edit()
                .putString(KEY_FINGERPRINT, "initialization|$reason")
                .putString(KEY_PENDING_REPORT, "适配未完成：$reason\n可在设置中检查适配或复制诊断。")
                .putString(KEY_PENDING_ISSUES, AdaptationIssue.encode(listOf(issue)))
                .putString(KEY_PENDING_FACTS, "")
                .putBoolean(KEY_PENDING_RESTART, false)
                .apply()
        val report = prefs.getString(KEY_PENDING_REPORT, "").orEmpty()
        if (XAdaptationOverlay.showReportInPlace(report, AdaptationFacts.EMPTY, listOf(issue), false)) {
            activeReportFingerprint = prefs.getString(KEY_FINGERPRINT, "").orEmpty()
            prefs.edit().remove(KEY_PENDING_REPORT).remove(KEY_PENDING_ISSUES)
                    .remove(KEY_PENDING_FACTS).remove(KEY_PENDING_RESTART).apply()
            XAdaptationOverlay.hostActivity()?.let { activity ->
                verifyHost(prefs, activity, report, AdaptationFacts.EMPTY, listOf(issue), false)
            }
        } else {
            XAdaptationOverlay.endParsing()
            scheduleShow(prefs, 0)
        }
    }

    private fun restartFacts(summary: String): AdaptationFacts = AdaptationFacts(
            listOf(
                    AdaptationFacts.Row("适配解析", "已完成"),
                    AdaptationFacts.Row("解析目标", summary),
                    AdaptationFacts.Row("生效建议", "适配晚于页面出现，建议重启一次")
            )
    )

    @Volatile internal var onForeground: (() -> Unit)? = null

    /** 绑定完整的实时适配重查。 */
    fun bindRecheck(block: (Boolean) -> Result) {
        rechecker = block
    }

    /**
     * 后台重查一次，完成后回调；回调在线程上执行，调用方自行切主线程。
     *
     * <p>同一时间只允许一次，避免同时打开两套 DEX 索引。</p>
     */
    fun recheckAsync(force: Boolean = false, automatic: Boolean = false, callback: (Recheck) -> Unit) {
        val block = rechecker
        if (block == null) {
            callback(Recheck(false, "", false))
            return
        }
        if (!rechecking.compareAndSet(false, true)) {
            callback(Recheck(false, "", false))
            return
        }
        Thread({
            val outcome = try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                recheck(automatic, force) { block(force) }
            } catch (t: Throwable) {
                XLog.w(TAG, "实时重查失败：${t.message}")
                Recheck(true, "实时重查失败：" + t.message.orEmpty(), false)
            } finally {
                rechecking.set(false)
            }
            callback(outcome)
        }, "X-Recheck").apply { isDaemon = true }.start()
    }

    /** 用户确认后的保存、重新打开与报告消费。 */
    internal fun requestRestart(
            context: Context,
            preferences: SharedPreferences? = lastPreferences,
            onFailure: (String) -> Unit
    ) {
        com.x.host.XRestart.request(context, preferences, beforeExit = {
            XAdaptationOverlay.markRestarting()
            reportGeneration.incrementAndGet()
            showGeneration.incrementAndGet()
        }, onFailure = onFailure)
    }

    /** 用户确认当前报告。 */
    fun acknowledgeReport() {
        reportGeneration.incrementAndGet()
        showGeneration.incrementAndGet()
        val fingerprint = activeReportFingerprint
        activeReportFingerprint = ""
        if (fingerprint.isEmpty()) return
        acknowledgedFingerprint = fingerprint
        val prefs = lastPreferences ?: return
        if (fingerprint != prefs.getString(KEY_FINGERPRINT, "").orEmpty()) return
        prefs.edit()
                .putString(KEY_ACK_FINGERPRINT, fingerprint)
                .remove(KEY_PENDING_REPORT)
                .remove(KEY_PENDING_ISSUES)
                .remove(KEY_PENDING_FACTS)
                .remove(KEY_PENDING_RESTART)
                .apply()
    }

    /** 清空本轮适配报告与进程内确认状态。 */
    fun forgetRestartNotice(preferences: SharedPreferences?) {
        val prefs = preferences ?: return
        acknowledgedFingerprint = ""
        reportGeneration.incrementAndGet()
        showGeneration.incrementAndGet()
        try {
            prefs.edit()
                    .remove(KEY_PENDING_REPORT)
                    .remove(KEY_PENDING_ISSUES)
                    .remove(KEY_PENDING_FACTS)
                    .remove(KEY_PENDING_RESTART)
                    .remove(KEY_ACK_FINGERPRINT)
                    .apply()
            XLog.i(TAG, "适配缓存已清空，重启提示记账随之作废")
        } catch (t: Throwable) {
            XLog.w(TAG, "清理重启提示记账失败：${t.message}")
        }
    }

    /** 宿主 Activity 恢复时调用：有报告就弹一次；页面不可用就原样留着，等下一次。 */
    fun maybeShow(target: Activity?, preferences: SharedPreferences?) {
        val activity = target ?: return
        onForeground?.invoke()
        XLog.i(TAG, "maybeShow 进入：" + activity.javaClass.name)
        if (preferences == null) {
            XLog.i(TAG, "回到前台但没拿到配置实例")
            return
        }
        // 进程刚起来时先结掉上一会话的旧账：onResume 可能早于本轮解析，
        // 不清的话会先弹一句「要重启」，而实际上这次启动钩子可能已经跟上了。
        clearStalePending(preferences)
        if (!canHost(activity)) {
            XLog.i(
                    TAG,
                    "回到前台但页面不能承接弹窗：" + activity.javaClass.name +
                            " splashGone=" + splashGone + " 主界面=" + mainPage
            )
            if (!preferences.getString(KEY_PENDING_REPORT, "").isNullOrEmpty() &&
                    !XAdaptationOverlay.isShowing()) {
                scheduleShow(preferences, 0)
            }
            return
        }
        lastPreferences = preferences
        val report = preferences.getString(KEY_PENDING_REPORT, "").orEmpty()
        if (report.isEmpty()) {
            XLog.i(TAG, "回到前台，没有待展示报告")
            return
        }
        // 解析进行中、页面上已有弹窗：同一时间只允许一个弹窗，报告等它关掉再弹。
        if (XParseProgress.isRunning() || XAdaptationOverlay.isShowing() ||
                XAdaptationOverlay.hasForegroundUi()) {
            XLog.i(
                    TAG,
                    "回到前台但被占用：解析中=" + XParseProgress.isRunning() +
                            " 弹窗在=" + XAdaptationOverlay.isShowing()
            )
            return
        }
        val issues = AdaptationIssue.decode(
                preferences.getString(KEY_PENDING_ISSUES, "").orEmpty()
        )
        val facts = AdaptationFacts.decode(
                preferences.getString(KEY_PENDING_FACTS, "").orEmpty()
        )
        val needsRestart = preferences.getBoolean(KEY_PENDING_RESTART, false)
        if (!showing.compareAndSet(false, true)) return
        try {
            if (XAdaptationOverlay.show(activity, report, facts, issues, needsRestart,
                            latestResult?.attentionFeatureCount ?: issues.count { !it.expected },
                            latestResult?.affectedFeatureTitles.orEmpty())) {
                activeReportFingerprint = preferences.getString(KEY_FINGERPRINT, "").orEmpty()
                showGeneration.incrementAndGet()
                preferences.edit()
                            .remove(KEY_PENDING_REPORT)
                            .remove(KEY_PENDING_ISSUES)
                            .remove(KEY_PENDING_FACTS)
                            .remove(KEY_PENDING_RESTART)
                            .apply()
                XLog.i(TAG, "适配弹窗已显示（需重启：$needsRestart），挂载页面：" + activity.javaClass.name)
                verifyHost(preferences, activity, report, facts, issues, needsRestart)
            } else {
                XLog.w(TAG, "页面不可用，报告留到下次 onResume")
            }
        } catch (t: Throwable) {
            XLog.w(TAG, "适配弹窗失败：${t.message}")
        } finally {
            showing.set(false)
        }
    }

    /**
     * 适配弹窗刚被用户关掉：攒下的报告在这里补弹。
     *
     * <p>弹窗是盖在 decorView 上的 View，关掉不触发 Activity 生命周期，
     * 不能只等下一次 onResume。</p>
     */
    fun retryPending() {
        val preferences = lastPreferences ?: return
        scheduleShow(preferences, 0, delayMs = RETRY_AFTER_CLOSE_MS)
    }

    /**
     * 闪屏页 onPause：宿主正要切到主界面，从这一刻起任意可用页面都能承接弹窗。
     */
    fun notePaused(activity: Activity?) {
        if (activity == null || splashGone || !isLoadingPage(activity)) return
        splashGone = true
        XLog.i(TAG, "闪屏页已离场，适配报告改为在下一个可用页面弹出")
    }

    /**
     * 初始化时微信往往已经在前台，onResume 不会再触发，所以主动找一次页面；
     * 找不到就隔一会儿再试，报告一直留着，不会被提前消费。
     */
    private fun scheduleShow(
            preferences: SharedPreferences,
            attempt: Int,
            token: Int = showGeneration.incrementAndGet(),
            delayMs: Long = if (attempt == 0) FIRST_SHOW_DELAY_MS else RETRY_INTERVAL_MS
    ) {
        main.postDelayed({
            if (token != showGeneration.get() ||
                    preferences.getString(KEY_PENDING_REPORT, "").isNullOrEmpty()) return@postDelayed
            val activity = XActivity.current()
            // 闪屏页也算可用页面，但它几秒后就销毁，弹在这里等于白弹一次，继续等主界面。
            // 解析或别的弹窗占着页面时继续排队，别把报告丢掉。
            val busy = XParseProgress.isRunning() || XAdaptationOverlay.isShowing() ||
                    XAdaptationOverlay.hasForegroundUi()
            if (attempt < 3) {
                XLog.i(
                        TAG,
                        "排期第 $attempt 次：busy=$busy 页面=" + (activity?.javaClass?.name ?: "无") +
                                " 可承接=" + canHost(activity)
                )
            }
            if (!busy && canHost(activity)) {
                splashGone = true
                maybeShow(activity, preferences)
                return@postDelayed
            }
            if (attempt % 10 == 0) {
                XLog.d(
                        TAG,
                        "等待可用页面：第 $attempt 次，busy=$busy 当前=" +
                                (activity?.javaClass?.name ?: "无")
                )
            }
            if (attempt >= RETRY_LIMIT) {
                XLog.w(TAG, "还没有可用页面，报告留到下次 onResume")
                return@postDelayed
            }
            scheduleShow(preferences, attempt + 1, token)
        }, delayMs)
    }

    /**
     * 弹窗挂上时宿主可能正在切页：启动页销毁、窗口重建都会把 root 一起带走。
     * 等一小会儿再确认一次，不在了就把报告写回去重新排期。
     */
    private fun verifyHost(
            preferences: SharedPreferences,
            activity: Activity,
            report: String,
            facts: AdaptationFacts,
            issues: List<AdaptationIssue>,
            needsRestart: Boolean,
            token: Int = reportGeneration.incrementAndGet(),
            fingerprint: String = activeReportFingerprint
    ) {
        main.postDelayed({
            if (token != reportGeneration.get()) return@postDelayed
            // 用户已经点掉了（或从弹窗进了设置页）：不能再把报告写回去，否则会盖住设置页。
            if (XAdaptationOverlay.wasDismissedByUser()) return@postDelayed
            if (!activity.isFinishing && !activity.isDestroyed &&
                    XAdaptationOverlay.isAttachedTo(activity) &&
                    (XActivity.current()?.let { it === activity } != false)
            ) {
                verifyHost(preferences, activity, report, facts, issues, needsRestart, token, fingerprint)
                return@postDelayed
            }
            XAdaptationOverlay.close()
            if (fingerprint == preferences.getString(KEY_FINGERPRINT, "").orEmpty()) {
                preferences.edit()
                        .putString(KEY_PENDING_REPORT, report)
                        .putString(KEY_PENDING_ISSUES, AdaptationIssue.encode(issues))
                        .putString(KEY_PENDING_FACTS, facts.encode())
                        .putBoolean(KEY_PENDING_RESTART, needsRestart)
                        .apply()
            }
            XLog.w(TAG, "弹窗挂载页面已销毁或窗口已重建（" + activity.javaClass.name + "），报告留到下次")
            scheduleShow(preferences, 0)
        }, SETTLE_DELAY_MS)
    }

    private fun recheck(automatic: Boolean, force: Boolean, block: () -> Result): Recheck {
        val startedAt = SystemClock.elapsedRealtime()
        val result = block()
        val cost = SystemClock.elapsedRealtime() - startedAt
        val improved = result.waitingFeatures.isNotEmpty()
        val needsRestart = improved || PendingRestartState.pending.isPending
        val text = buildString {
            if (improved) append("恢复的 ${result.waitingFeatures.size} 项功能重启后生效。")
            if (result.requiresAttention && result.attentionFeatureCount == 0) append("检查未完成，暂时无法确认影响范围。")
            else if (result.requiresAttention) append("仍有 ${result.attentionFeatureCount} 个功能受影响。")
            else if (!improved) append("已开启功能的适配检查通过。")
            val other = result.issues.size - result.attentionIssues.size
            if (other > 0) append("另有 $other 项不影响已开启功能的记录，可在诊断页查看。")
            append("（${cost}ms）")
        }
        XLog.i(TAG, "实时重查完成：$text")
        val reason = when {
            force -> "完整重新扫描"
            !automatic -> "手动检查"
            latestResult?.environment != result.environment -> "宿主环境变化"
            else -> "自动复查"
        }
        main.post {
            lastPreferences?.let { recordCheck(it, result, reason) }
            publishRecheck(result)
            observers.forEach { it() }
        }
        return Recheck(true, text, improved, result, needsRestart)
    }

    private fun publishRecheck(result: Result) {
        val previous = latestResult
        latestResult = result
        healthy = !result.requiresAttention
        PendingRestartState.record("recovered", if (result.waitingFeatures.isEmpty()) null else {
            "恢复的 ${result.waitingFeatures.size} 项功能重启后生效。"
        })
        val prefs = lastPreferences ?: return
        val fingerprint = result.fingerprint()
        if (result.requiresAttention && previous?.fingerprint() != fingerprint &&
                !XAdaptationOverlay.isShowing()) evaluateNotice(prefs, result)
        val editor = prefs.edit().putString(KEY_FINGERPRINT, fingerprint)
        val needsRestart = PendingRestartState.pending.isPending
        if (!prefs.getString(KEY_PENDING_REPORT, "").isNullOrBlank()) {
            if (healthy && !needsRestart) {
                editor.remove(KEY_PENDING_REPORT).remove(KEY_PENDING_ISSUES)
                        .remove(KEY_PENDING_FACTS).remove(KEY_PENDING_RESTART)
            } else {
                editor.putString(KEY_PENDING_REPORT, result.body())
                        .putString(KEY_PENDING_ISSUES, AdaptationIssue.encode(result.issues))
                        .putString(KEY_PENDING_FACTS, result.facts().encode())
                        .putBoolean(KEY_PENDING_RESTART, needsRestart)
            }
        }
        editor.apply()
        reportGeneration.incrementAndGet()
        XAdaptationOverlay.hostActivity()?.let { activity ->
            activeReportFingerprint = fingerprint
            if (healthy && !needsRestart) {
                activeReportFingerprint = ""
            } else {
                verifyHost(prefs, activity, result.body(), result.facts(), result.issues, needsRestart)
            }
        }
    }

    /**
     * 启动页 / 闪屏页：冷启动时窗口在，但几秒后就被主界面替换。
     */
    private fun isLoadingPage(activity: Activity): Boolean {
        val name = activity.javaClass.name
        val splashIsMain = splashIsMainPage ||
                HostRegistry.find(activity.packageName)?.mainActivity?.contains("Splash") == true
        if (splashIsMain) return name.contains("Loading")
        return name.contains("Splash") || name.contains("Loading")
    }

    /**
     * 页面还得真的看得见：熄屏或锁屏时 decorView 依然在，报告如果在此时被消费掉，
     * 用户解锁后什么都看不到。
     */
    private fun isUsable(activity: Activity?): Boolean {
        if (activity == null || activity.isFinishing || activity.isDestroyed) return false
        val window = activity.window ?: return false
        val decor = window.peekDecorView() ?: return false
        if (!decor.isAttachedToWindow || !decor.isShown || !activity.hasWindowFocus()) return false
        val power = activity.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (power != null && !power.isInteractive) return false
        val keyguard = activity.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        return keyguard == null || !keyguard.isKeyguardLocked
    }

    /**
     * 页面能否承接弹窗：活着、看得见，而且不是冷启动时的闪屏 / 加载页。
     *
     * <p>不挑具体页面：用户回桌面再进来，落在哪儿就在哪儿弹。让人为了撞上一个
     * 特定页面来回切，比弹在不合时宜的页面更难受。</p>
     */
    internal fun canHost(activity: Activity?): Boolean {
        val page = activity ?: return false
        if (!isUsable(page) || isLoadingPage(page)) return false
        // 闪屏还没走：这时候弹上去会被下面的主界面盖掉，只认主界面。
        return splashGone || mainPage.isEmpty() || page.javaClass.name == mainPage
    }
}
