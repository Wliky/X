package com.x.ui

import android.app.Activity
import androidx.compose.runtime.*
import com.x.ai.*

/** 聊天中的AI对话框宿主。 */
internal object AiResultOverlay {
    private class Session(val mount: OverlayMount) {
        var show by mutableStateOf(true)
        var conversation by mutableStateOf<AiConversationState?>(null)
        var error by mutableStateOf("")
        var loading: AiCancellation? = null
        var pending: (() -> Unit)? = null
        var shortcutSwitches by mutableStateOf<List<AiShortcutSwitch>>(emptyList())
        var customSwitches by mutableStateOf<Set<String>>(emptySet())
    }
    private var current: Session? = null
    internal fun isShowing(): Boolean = current != null

    fun show(activity: Activity, task: AiTask, talker: String, text: String?) = open(activity, task, talker, text)
    fun showActions(activity: Activity, talker: String) = open(activity, null, talker, null)

    private fun open(activity: Activity, task: AiTask?, talker: String, text: String?) {
        current?.let { it.pending = { open(activity, task, talker, text) }; it.show = false; return }
        if (activity.isFinishing || activity.isDestroyed) return
        val mount = OverlayMount.create(activity) ?: return
        val session = Session(mount)
        current = session
        val service = AiRuntime.current
        val owner = service?.account().orEmpty().ifBlank { com.x.feature.wechat.ApiMediaRuntime.current?.account().orEmpty() }
        val configPrefs = activity.getSharedPreferences(com.x.config.XSettings.FILE_NAME, android.content.Context.MODE_PRIVATE)
        val hostVersion = readHostVersion(activity)
        val internalsAllowed = hostVersion?.let { version ->
            com.x.compat.CompatibilityResolver.resolve(com.x.host.HostRegistry.find(activity.packageName), version)
                    ?.statusFor(version)?.allowsHostInternals()
        } == true
        val shortcutSpecs = com.x.feature.wechat.WeChatFeatures.all.filter { it.toggleable && !it.locked }
        session.shortcutSwitches = shortcutSpecs.map { spec ->
            AiShortcutSwitch(spec.id, spec.label, spec.summary,
                    configPrefs.getBoolean(spec.configKey, spec.defaultEnabled),
                    enabled = !spec.requiresHostApis || internalsAllowed, icon = spec.icon())
        }
        val customChoices = shortcutSpecs.map { spec ->
            XChoiceOverlay.Choice(spec.id, spec.label, spec.summary)
        }
        session.customSwitches = configPrefs.getStringSet("assistant_custom_switches", DEFAULT_CUSTOM_SWITCHES)?.toSet() ?: DEFAULT_CUSTOM_SWITCHES
        mount.attach()
        session.loading = service?.conversation(talker) { response ->
            if (current === session && session.show) response.onSuccess { session.conversation = it }
                    .onFailure { session.error = it.message ?: "会话名称暂时无法读取，请稍后重试" }
        }
        mount.setThemedContent(activity) {
            val apiEnabled = com.x.feature.wechat.ApiMediaRuntime.current?.enabled() == true
            val scheduledEnabled = com.x.feature.wechat.ScheduledSendFeature.current()
                    ?.snapshot?.collectAsState()?.value?.enabled == true
            val info = session.conversation
            AiConversationDialog(show = session.show, initialTask = task,
                    conversation = info?.name ?: session.error.ifBlank {
                        when {
                            service != null -> "正在读取会话…"
                            apiEnabled -> talker
                            else -> "AI 通道未就绪"
                        }
                    },
                    summaryEnabled = info?.allowed == true && service?.enabled(AiTask.SUMMARY) == true,
                    replyEnabled = info?.allowed == true && service?.enabled(AiTask.REPLY) == true,
                    replySelected = info?.replySelected == true,
                    group = AiText.groupChat(talker),
                    observe = { callback -> service?.observeReplies(owner) { callback(it[talker]) } ?: AiCancellation {} },
                    generate = { selectedTask, range, customPrompt, progress, stream, callback ->
                        if (service == null || service.account() != owner) {
                            callback(Result.failure(IllegalStateException("账号或 AI 通道已变化，请重新打开")))
                            AiCancellation {}
                        } else {
                            var stats: AiSummaryStats? = null
                            service.generate(selectedTask, talker, text, range, customPrompt = customPrompt,
                                    progress = progress, stream = stream,
                                    statistics = { stats = it }) { response -> callback(response.map { AiSummaryResult(it, stats) }) }
                        }
                    },
                    send = { body, callback ->
                        service?.sendResult(owner, talker, body, callback) ?: run {
                            callback(Result.failure(IllegalStateException("AI 通道未就绪"))); AiCancellation {}
                        }
                    },
                    sendImage = { image, callback ->
                        service?.sendImageResult(owner, talker, activity, image, callback) ?: run {
                            callback(Result.failure(IllegalStateException("AI 通道未就绪"))); AiCancellation {}
                         }
                     },
                    summaryStats = { range, progress, callback ->
                        service?.summaryStats(talker, range, progress, callback) ?: run {
                            callback(Result.failure(IllegalStateException("AI 通道未就绪"))); AiCancellation {}
                        }
                    },
                     clearReplyContext = if (service == null) null else { callback ->
                         service.clearReplyContext(owner, talker, callback)
                     },
                    toggleReply = { selected, callback ->
                        service?.setReplySelected(owner, talker, selected, callback) ?: run {
                            callback(Result.failure(IllegalStateException("AI 通道未就绪"))); AiCancellation {}
                        }
                    },
                    conversationReady = info != null && (task == AiTask.READ || info.allowed),
                    talker = talker,
                    apiEnabled = apiEnabled,
                    scheduledEnabled = scheduledEnabled,
                    shortcutSwitches = session.shortcutSwitches,
                    customSwitches = session.customSwitches,
                    customChoices = customChoices,
                    onCustomSwitchesChange = { chosen ->
                        session.customSwitches = chosen
                        configPrefs.edit().putStringSet("assistant_custom_switches", chosen).apply()
                    },
                    onToggleShortcut = { id, enabled ->
                        val spec = shortcutSpecs.firstOrNull { it.id == id }
                        if (spec != null) {
                            try {
                                configPrefs.edit().putBoolean(spec.configKey, enabled).apply()
                                com.x.core.XLog.i("X-Menu", "功能开关：id=${spec.id} 状态=${if (enabled) "开" else "关"}")
                                if (SettingsRestartPolicy.requiresRestart(spec.configKey)) PendingRestartState.updateSettings(configPrefs.all)
                                com.x.feature.FeatureRuntime.onFeatureToggled(spec.id, enabled)
                                val diagnostics = com.x.data.XDataStore.preferences(
                                        activity.applicationContext, com.x.diagnostics.XDiagnostics.FILE_NAME)
                                Thread({ runCatching { com.x.diagnostics.XDiagnostics.setEnabled(diagnostics, spec.id, enabled) } },
                                        "X-Diag-toggle").start()
                            } catch (error: Throwable) {
                                com.x.core.XLog.w("X/AI", "功能开关切换失败：${error.message}")
                            }
                            session.shortcutSwitches = session.shortcutSwitches.map {
                                if (it.id == id) it.copy(checked = enabled) else it
                            }
                        }
                    },
                    onOpenSettings = {
                        session.loading?.cancel()
                        session.pending = {
                            val open = {
                                if (!activity.isFinishing && !activity.isDestroyed) {
                                    runCatching { com.x.ui.SettingsOverlay.show(activity) }
                                            .onFailure { com.x.core.XLog.w("X/Settings", "打开模块设置失败：${it.message}") }
                                    if (!com.x.ui.SettingsOverlay.isShowing()) {
                                        com.x.core.XLog.w("X/Settings", "模块设置页未显示")
                                    }
                                }
                            }
                            val decor = activity.window?.decorView
                            if (decor != null) decor.postDelayed(open, 150L) else open()
                        }
                        session.show = false
                    },
                    onDismiss = { session.loading?.cancel(); session.show = false }, onDismissFinished = {
                        if (current === session && !session.show) {
                            mount.postAfterDetach {
                                if (current === session) current = null
                                mount.detach()
                                val pending = session.pending
                                session.pending = null
                                if (!activity.isFinishing && !activity.isDestroyed) pending?.invoke()
                                com.x.diagnostics.AdaptationCheck.retryPending()
                            }
                        }
                    })
        }
    }
}
