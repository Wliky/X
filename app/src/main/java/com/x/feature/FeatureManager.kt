package com.x.feature

import com.x.config.XConfig
import com.x.core.XLog
import com.x.feature.qq.QqAntiRecallFeature
import com.x.feature.qq.QqFeatures
import com.x.feature.qq.QqMessageTimeFeature
import com.x.feature.qq.QqRepeatFeature
import com.x.feature.qq.QqSettingsEntryFeature
import com.x.feature.qq.QqSplashAdFeature
import com.x.feature.wechat.AntiRevokeFeature
import com.x.feature.wechat.AutoOriginalImageFeature
import com.x.feature.wechat.AutoRedPacketFeature
import com.x.feature.wechat.AutoReceiveTransferFeature
import com.x.feature.wechat.CallMediaLimitFeature
import com.x.feature.wechat.RemoveForwardLimitFeature
import com.x.feature.wechat.DisableHotUpdateFeature
import com.x.feature.wechat.EditMessageFeature
import com.x.feature.wechat.EmojiSaveFeature
import com.x.feature.wechat.ExtLoginFeature
import com.x.feature.wechat.FakeBalanceFeature
import com.x.feature.wechat.FakeLocationFeature
import com.x.feature.wechat.FakeScanCameraFeature
import com.x.feature.wechat.FakeVoiceDurationFeature
import com.x.feature.wechat.GameEmojiFeature
import com.x.feature.wechat.HostDiagnosticsFeature
import com.x.feature.wechat.MessageTailFeature
import com.x.feature.wechat.MessageTimeFeature
import com.x.feature.wechat.MiniProgramSplashAdsFeature
import com.x.feature.wechat.MiniProgramVideoAdsFeature
import com.x.feature.wechat.MiniProgramEmbeddedAdsFeature
import com.x.feature.wechat.OfficialAccountAdsFeature
import com.x.feature.wechat.MomentsBottomDetailFeature
import com.x.feature.wechat.PlusMenuFeature
import com.x.feature.wechat.GroupActivityFeature
import com.x.feature.wechat.GroupMemberHistoryFeature
import com.x.feature.wechat.GroupMemberInviterFeature
import com.x.feature.wechat.FriendCheckFeature
import com.x.feature.wechat.ProfileIdFeature
import com.x.feature.wechat.RealNameTailFeature
import com.x.feature.wechat.RedPacketDetailsFeature
import com.x.feature.wechat.RemoveMomentsAdsFeature
import com.x.feature.wechat.MomentsSourceFeature
import com.x.feature.wechat.RepeatMessageFeature
import com.x.feature.wechat.SettingsEntryFeature
import com.x.feature.wechat.SnsAntiRecallFeature
import com.x.feature.wechat.SnsFakeCommentFeature
import com.x.feature.wechat.SnsFakeLikeFeature
import com.x.feature.wechat.SnsForwardFeature
import com.x.feature.wechat.TabletModeFeature
import com.x.feature.wechat.TypingReportBlockFeature
import com.x.feature.wechat.VoiceForwardFeature
import com.x.feature.wechat.WeChatStepFeature
import com.x.feature.wechat.AiTextFeature
import com.x.feature.wechat.AiAutoReplyFeature
import com.x.feature.wechat.ScheduledSendFeature
import com.x.feature.wechat.SecMsgFeature
import com.x.diagnostics.AdaptationCheck
import com.x.host.XActivity

private const val TAG = "X/Feature"

/** 一次功能安装的结果。 */
class InstallReport(
        /** 已装上的功能 id。 */
        val installed: Set<String>,
        /** 因缺少目标被跳过的功能与原因。 */
        val degraded: Map<String, String>,
        /** 安装抛异常的功能与原因。 */
        val failed: Map<String, String>,
        /** 钩子装上了、但开关是关的，行为上等同于不生效。 */
        val disabled: Set<String> = emptySet(),
        val partial: Map<String, String> = emptyMap(),
        /** 等待宿主运行时条件满足后继续安装的功能。 */
        val deferred: Map<String, String> = emptyMap()
)

private data class FeatureInstallResult(
        val installed: Boolean,
        val deferred: String,
        val partial: List<String>
)

/** 功能安装调度。 */
class FeatureManager(
        /** 当前宿主编号，只安装归属该宿主的功能。 */
        private val hostId: String = FeatureRegistry.WECHAT,
        private val features: List<Feature> = featuresFor(hostId),
        /** 当前进程类别，只装配声明了该类别的功能。 */
        private val processKinds: Set<FeatureProcess> = setOf(FeatureProcess.MAIN)
) {

    private val installed = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val partial = java.util.concurrent.ConcurrentHashMap<String, String>()

    private var tracked = false

    /** 安装当前宿主和进程的功能，总开关关闭时仅安装常驻入口。 */
    fun install(context: FeatureContext, lockedOnly: Boolean = false): InstallReport {
        trackActivities(context)
        val degraded = LinkedHashMap<String, String>()
        val failed = LinkedHashMap<String, String>()
        val disabled = LinkedHashSet<String>()
        val deferred = LinkedHashMap<String, String>()
        var count = 0
        var skippedByProcess = 0
        for (feature in features) {
            val spec = feature.spec
            if (spec.hostId != hostId) continue
            if (installed.contains(spec.id)) continue
            if (spec.processes.none { it in processKinds }) {
                skippedByProcess++
                continue
            }
            if (lockedOnly && !spec.locked) {
                disabled.add(spec.id)
                continue
            }
            val missing = try {
                missingTargets(spec, context)
            } catch (error: Throwable) {
                failed[spec.id] = "目标解析失败：${XLog.errorType(error)}"
                XLog.e(TAG, "功能目标解析失败 ${spec.id}", error)
                continue
            }
            if (missing.isNotEmpty()) {
                degraded[spec.id] = missing.joinToString("、")
                XLog.w(TAG, "功能降级 ${spec.id}: 缺少 ${missing.joinToString()}")
                continue
            }
            fun recordInstalled() {
                if (spec.toggleable && !spec.locked &&
                        !context.config.getBoolean(spec.configKey, spec.defaultEnabled)
                ) {
                    disabled.add(spec.id)
                }
                count++
            }
            val capability = FeatureCapabilities.checks(hostId, spec.id, context)
            if (!com.x.diagnostics.FeatureCapability.verify(
                            spec.id, context.diagnostics, capability.required, capability.optional
                    )) {
                installed.add(spec.id)
                FeatureRuntime.register(feature)
                recordInstalled()
                XLog.w(TAG, "功能接口已变化 ${spec.id}")
                continue
            }
            try {
                val outcome = installFeature(feature, context)
                if (outcome.deferred.isNotEmpty()) deferred[spec.id] = outcome.deferred
                if (outcome.installed) {
                    recordInstalled()
                    XLog.i(TAG, "功能已安装 ${spec.id}")
                } else {
                    deferred[spec.id] = outcome.deferred
                    XLog.i(TAG, "功能等待运行时安装 ${spec.id}: ${outcome.deferred}")
                }
            } catch (t: Throwable) {
                XLog.w(TAG, "功能安装失败，重试一次 ${spec.id}：${t.message.orEmpty()}")
                try {
                    val outcome = installFeature(feature, context)
                    if (outcome.deferred.isNotEmpty()) deferred[spec.id] = outcome.deferred
                    if (outcome.installed) {
                        recordInstalled()
                        XLog.i(TAG, "功能重试后已安装 ${spec.id}")
                    } else {
                        deferred[spec.id] = outcome.deferred
                        XLog.i(TAG, "功能重试后等待运行时安装 ${spec.id}: ${outcome.deferred}")
                    }
                } catch (again: Throwable) {
                    failed[spec.id] = again.message ?: again.javaClass.simpleName
                    XLog.e(TAG, "功能安装失败 ${spec.id}", again)
                    com.x.diagnostics.FeatureCapability.runtimeFailure(
                            spec.id, "功能安装失败：${XLog.errorType(again)}", required = true
                    )
                }
            }
        }
        XLog.i(
                TAG,
                "功能汇总: 安装=$count/${features.size} 关闭=${disabled.size} " +
                        "降级=${degraded.size} 跨进程跳过=$skippedByProcess " +
                        "锚点=${context.targets.size}"
        )
        return InstallReport(installed.toSet(), degraded, failed, disabled, partial.toMap(), deferred)
    }

    /** 按当前锚点补装此前降级的功能。 */
    fun reinstall(context: FeatureContext, eligible: Set<String>? = null): Int {
        var count = 0
        val lockedOnly = !context.config.getBoolean(XConfig.KEY_ENABLED, XConfig.DEFAULT_ENABLED)
        for (feature in features) {
            val spec = feature.spec
            if (spec.hostId != hostId) continue
            if (eligible != null && spec.id !in eligible) continue
            if (lockedOnly && !spec.locked) continue
            if (installed.contains(spec.id)) continue
            if (spec.processes.none { it in processKinds }) continue
            try {
                if (missingTargets(spec, context).isNotEmpty()) continue
                val capability = FeatureCapabilities.checks(hostId, spec.id, context)
                if (!com.x.diagnostics.FeatureCapability.verify(
                                spec.id, context.diagnostics, capability.required, capability.optional
                        )) {
                    installed.add(spec.id)
                    FeatureRuntime.register(feature)
                    count++
                    XLog.w(TAG, "功能接口已变化 ${spec.id}")
                    continue
                }
                val outcome = installFeature(feature, context)
                if (outcome.installed) {
                    count++
                    XLog.i(TAG, "功能补装 ${spec.id}")
                } else {
                    XLog.i(TAG, "功能补装等待运行时 ${spec.id}: ${outcome.deferred}")
                }
            } catch (t: Throwable) {
                XLog.e(TAG, "功能补装失败 ${spec.id}", t)
            }
        }
        return count
    }

    /** 已安装功能数。 */
    fun installedCount(): Int = installed.size

    internal fun installedIds(): Set<String> = installed.toSet()

    private fun installFeature(feature: Feature, context: FeatureContext): FeatureInstallResult {
        val id = feature.spec.id
        val priorIssue = com.x.diagnostics.XDiagnostics.installationIssue(context.diagnostics, id)
        val committed = java.util.concurrent.atomic.AtomicBoolean(false)
        val hooks = context.hooks.forFeature { hook, required ->
            XLog.w(TAG, "${if (required) "必需" else "可选"}钩子失败 $id: $hook")
            if (committed.get()) {
                if (required) {
                    installed.remove(id)
                    FeatureRuntime.unregister(id)
                }
                com.x.diagnostics.XDiagnostics.recordInstallIssue(context.diagnostics, id, hook, required)
            }
        }
        try {
            val featureContext = context.newInstallation(hooks)
            featureContext.onDeferredResolved { reason ->
                installed.add(id)
                FeatureRuntime.register(feature)
                if (reason.isNotEmpty()) {
                    com.x.diagnostics.XDiagnostics.clearInstallIssue(context.diagnostics, id, reason)
                }
            }
            feature.install(featureContext)
            val active = hooks.hasFeatureActivity()
            val intent = featureContext.installationIntent()
            if (!active && intent == InstallationIntent.NONE) {
                throw IllegalStateException("功能未登记钩子或安装结果：$id")
            }
            val warnings = hooks.complete {
                committed.set(true)
            }
            if (warnings.isNotEmpty()) partial[id] = "可选钩子失败：${warnings.joinToString()}"
            else partial.remove(id)
            check(hooks.isActive) { "必需钩子异步安装失败" }
            val installedNow = active || intent == InstallationIntent.PURE
            if (installedNow) {
                installed.add(id)
                FeatureRuntime.register(feature)
                if (warnings.isEmpty()) {
                    com.x.diagnostics.XDiagnostics.clearRecoveredInstallation(context.diagnostics, id, priorIssue)
                }
            }
            return FeatureInstallResult(
                    installedNow,
                    if (intent == InstallationIntent.DEFERRED) featureContext.installationReason() else "",
                    warnings
            )
        } catch (error: Throwable) {
            hooks.rollback()
            throw error
        }
    }

    /** 记录宿主前台 Activity，并在主界面接手适配检查提示。 */
    private fun trackActivities(context: FeatureContext) {
        if (tracked) return
        tracked = true
        XActivity.observe(context.hooks, onResumed = {
            AdaptationCheck.maybeShow(it, context.preferences)
        })
        context.hooks.onRollback { tracked = false }
        XActivity.current()?.let { activity ->
            activity.runOnUiThread {
                if (context.hooks.isActive && XActivity.current() === activity) {
                    AdaptationCheck.maybeShow(activity, context.preferences)
                }
            }
        }
    }

    companion object {
        /** 按宿主列出功能实例。 */
        fun featuresFor(hostId: String): List<Feature> = when (hostId) {
            FeatureRegistry.QQ -> listOf(
                    HostDiagnosticsFeature(QqFeatures.HOST_DIAGNOSTICS),
                    QqAntiRecallFeature(),
                    QqMessageTimeFeature(),
                    QqRepeatFeature(),
                    QqSplashAdFeature(),
                    QqSettingsEntryFeature()
            )
            FeatureRegistry.WECHAT -> listOf(
                    AntiRevokeFeature(),
                    TypingReportBlockFeature(),
                    FakeVoiceDurationFeature(),
                    RemoveMomentsAdsFeature(),
                    MiniProgramSplashAdsFeature(),
                    MiniProgramVideoAdsFeature(),
                    MiniProgramEmbeddedAdsFeature(),
                    OfficialAccountAdsFeature(article = true),
                    OfficialAccountAdsFeature(article = false),
                    FakeScanCameraFeature(),
                    RedPacketDetailsFeature(),
                    AutoRedPacketFeature(),
                    AutoReceiveTransferFeature(),
                    HostDiagnosticsFeature(),
                    ExtLoginFeature(),
                    FakeLocationFeature(),
                    MessageTimeFeature(),
                    MessageTailFeature(),
                    ProfileIdFeature(),
                    RealNameTailFeature(),
                    GroupMemberInviterFeature(),
                    GroupMemberHistoryFeature(),
                    FriendCheckFeature(),
                    MomentsSourceFeature(),
                    RepeatMessageFeature(),
                    VoiceForwardFeature(),
                    EmojiSaveFeature(),
                    EditMessageFeature(),
                    CallMediaLimitFeature(),
                    MomentsBottomDetailFeature(),
                    SnsAntiRecallFeature(),
                    SnsFakeLikeFeature(),
                    SnsFakeCommentFeature(),
                    SnsForwardFeature(),
                    SecMsgFeature(),
                    GameEmojiFeature(),
                    FakeBalanceFeature(),
                    DisableHotUpdateFeature(),
                    AutoOriginalImageFeature(),
                    RemoveForwardLimitFeature(),
                    TabletModeFeature(),
                    WeChatStepFeature(),
                    SettingsEntryFeature(),
                    PlusMenuFeature(),
                    AiTextFeature(),
                    AiAutoReplyFeature(),
                    GroupActivityFeature(),
                    com.x.feature.wechat.ApiMessageFeature(),
                    ScheduledSendFeature()
            )
            else -> emptyList()
        }

        /** 列出缺失目标，缺失项会触发一次补解析。 */
        fun missingTargets(spec: FeatureSpec, context: FeatureContext): List<String> =
                spec.requiredTargets.filterNot { context.has(it) }

        /** 按已解析的目标集合列出缺失项，不触发补解析。 */
        fun missingTargets(spec: FeatureSpec, targets: Map<String, Any?>): List<String> =
                spec.requiredTargets.filterNot { targets.containsKey(it) }
    }
}
