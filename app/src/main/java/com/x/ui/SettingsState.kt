package com.x.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Parcelable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import com.x.BuildConfig
import com.x.ai.AiStore
import com.x.api.ApiStore
import com.x.compat.CompatibilityResolver
import com.x.compat.HostAdapter
import com.x.config.XConfig
import com.x.config.XConfigTransfer
import com.x.config.XSettings
import com.x.core.XLog
import com.x.data.XDataStore
import com.x.dex.DexCacheAdmin
import com.x.diagnostics.DiagnosticsSnapshot
import com.x.diagnostics.HealthState
import com.x.diagnostics.XDiagnostics
import com.x.feature.FeatureRegistry
import com.x.feature.FeatureSpec
import com.x.feature.FeatureRuntime
import com.x.feature.wechat.WeChatFeatures
import com.x.feature.wechat.EditMessageFeature
import com.x.feature.wechat.SnsAntiRecallFeature
import com.x.feature.wechat.SnsCommentAntiRecallFeature
import com.x.feature.wechat.REAL_NAME_NAMESPACE
import com.x.feature.wechat.SnsFakeCommentFeature
import com.x.feature.wechat.SnsFakeLikeFeature
import com.x.host.HostVersion
import kotlinx.serialization.json.JsonArray
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

private const val MESSAGE_TIME_KEY_PREFIX = "message_time_"
private const val MOMENTS_DETAIL_KEY_PREFIX = "moments_detail_"
private const val FAKE_LOCATION_PICK_REQUEST = 0x584C4F43
private const val CONFIG_EXPORT_REQUEST = 0x584C4F44
private const val CONFIG_IMPORT_REQUEST = 0x584C4F45

/** 设置页的数据源。 */
internal class SettingsState(
        private val preferences: SharedPreferences,
        private val diagnosticsPreferences: SharedPreferences,
        private val activity: Activity
) {

    var featureStates by mutableStateOf(emptyMap<String, Boolean>())
        private set

    var chat by mutableStateOf(ChatUi())
        private set

    var moments by mutableStateOf(MomentsUi())
        private set

    var tools by mutableStateOf(ToolsUi())
        private set

    var themeMode by mutableStateOf(
            ThemeMode.from(preferences.getString(XSettings.KEY_THEME, null))
    )
        private set

    var navPrefs by mutableStateOf(readNavPrefs())
        private set

    private fun readNavPrefs() = XNavPrefs(
            floatingBar = preferences.getBoolean(
                    XSettings.KEY_UI_FLOATING_NAV, XSettings.DEFAULT_UI_FLOATING_NAV
            ),
            swipeBack = preferences.getBoolean(
                    XSettings.KEY_UI_SWIPE_BACK, XSettings.DEFAULT_UI_SWIPE_BACK
            ),
            blur = preferences.getBoolean(
                    XSettings.KEY_UI_NAV_BLUR, XSettings.DEFAULT_UI_NAV_BLUR
            )
    )

    var logLevel by mutableStateOf(
            XLog.Level.fromId(preferences.getString(XSettings.KEY_LOG_LEVEL, null))
    )
        private set

    var diagnostics by mutableStateOf<DiagnosticsSnapshot?>(null)
        private set

    var adaptationDiagnostic by mutableStateOf<com.x.diagnostics.AdaptationDiagnostic?>(null)
        private set

    /** 模块版本。 */
    val appVersion: String = BuildConfig.VERSION_NAME

    val deviceModel = DeviceDescriptionState.description

    /** 宿主版本。 */
    val hostVersion: HostVersion? = readHostVersion(activity)

    /** 宿主适配入口。 */
    val hostAdapter: HostAdapter? = CompatibilityResolver.resolve(
            com.x.host.HostRegistry.find(activity.packageName), hostVersion
    )

    /** 当前宿主编号。 */
    private val hostId: String = com.x.host.HostRegistry.find(activity.packageName)?.id
            ?: FeatureRegistry.WECHAT

    var data by mutableStateOf(DataUi(hostId = hostId))
        private set

    private val mainHandler = Handler(Looper.getMainLooper())
    private var loadingDiagnostics = false
    private var diagnosticsPending = false

    var notice by mutableStateOf<SettingsNotice?>(null)
        private set

    var restarting by mutableStateOf(false)
        private set

    val pendingRestart: PendingRestart get() = PendingRestartState.pending

    fun showRestartNotice() {
        if (data.operation.isNotEmpty() || notice?.busy == true || restarting) return
        val pending = pendingRestart
        notice = if (pending.isPending) SettingsNotice(pending.title, pending.summary, true)
        else SettingsNotice("重启宿主", "将关闭并重新打开当前宿主，重新载入模块与已保存的设置。", true)
    }

    fun dismissNotice() {
        if (!restarting && notice?.busy != true) notice = null
    }

    fun restartHost() {
        if (data.operation.isNotEmpty() || restarting || notice?.busy == true || notice?.needsRestart != true) return
        restarting = true
        com.x.diagnostics.AdaptationCheck.requestRestart(activity, preferences) { reason ->
            restarting = false
            notice = SettingsNotice("尚未重启", reason, true)
        }
    }

    init {
        PendingRestartState.capture(preferences.all)
        PendingRestartState.updateSettings(preferences.all)
        refresh()
    }

    /** 功能开关。 */
    fun toggleFeature(id: String, enabled: Boolean) {
        val spec = FeatureRegistry.find(id) ?: return
        if (!spec.toggleable || spec.locked) return
        if (preferences.getBoolean(spec.configKey, spec.defaultEnabled) == enabled) return
        preferences.edit { putBoolean(spec.configKey, enabled) }
        XLog.i("X-Menu", "功能开关：id=$id 状态=${if (enabled) "开" else "关"}")
        featureStates = featureStates + (id to enabled)
        notifyToggle(id, enabled)
        refreshDiagnostics()
        refreshChat()
        refreshMoments()
        if (SettingsRestartPolicy.requiresRestart(spec.configKey)) {
            PendingRestartState.updateSettings(preferences.all)
        }
    }

    private fun notifyToggle(id: String, enabled: Boolean) {
        diagnosticsWorker.execute { XDiagnostics.setEnabled(diagnosticsPreferences, id, enabled) }
        FeatureRuntime.onFeatureToggled(id, enabled)
    }

    /** 写入字符串配置。 */
    fun updateText(key: String, value: String) {
        if (preferences.getString(key, null) == value) return
        preferences.edit { putString(key, value) }
        XLog.i("X-Menu", "更新设置：key=$key")
        chat = applyText(chat, key, value)
        moments = applyMomentsText(moments, key, value)
        tools = applyToolsText(tools, key, value)
        notifyAppearance(key)
    }

    /** 写入布尔配置。 */
    fun updateFlag(key: String, value: Boolean) {
        preferences.edit { putBoolean(key, value) }
        XLog.i("X-Menu", "更新开关：key=$key 值=$value")
        if (SettingsRestartPolicy.requiresRestart(key)) PendingRestartState.updateSettings(preferences.all)
        if (key == XSettings.KEY_FAKE_LOCATION_APPLET ||
                key == XSettings.KEY_EXT_LOGIN_SYNC_RECENT ||
                key == XSettings.KEY_EXT_LOGIN_AUTO_DEVICE ||
                key == XSettings.KEY_RED_PACKET_GRAB_SELF) {
            refreshTools()
        }
        refreshChat()
        refreshMoments()
        notifyAppearance(key)
    }

    /** 把配置改动派发给对应功能。 */
    private fun notifyAppearance(key: String) {
        appearanceFeature(key)?.let(FeatureRuntime::onAppearanceChanged)
    }

    private fun appearanceFeature(key: String): String? = when {
        key == XSettings.KEY_GROUP_ACTIVITY -> WeChatFeatures.GROUP_ACTIVITY.id
        key == XSettings.KEY_REAL_NAME_GROUP_NICKNAME ||
                key == XSettings.KEY_REAL_NAME_MASK_REPLACEMENT -> WeChatFeatures.REAL_NAME_TAIL.id
        key == XSettings.KEY_SEC_MSG_SEND || key == XSettings.KEY_SEC_MSG_ANTI -> WeChatFeatures.SEC_MSG.id
        key == XConfig.KEY_EDIT_MESSAGE_TIME -> WeChatFeatures.EDIT_MESSAGE.id
        key == XSettings.KEY_SNS_COMMENT_ANTI_RECALL ||
                key == XSettings.KEY_SNS_COMMENT_DELETED_MARK -> WeChatFeatures.SNS_ANTI_RECALL.id
        key.startsWith(MESSAGE_TIME_KEY_PREFIX) -> messageTimeSpec()?.id
        key.startsWith(MOMENTS_DETAIL_KEY_PREFIX) -> WeChatFeatures.MOMENTS_BOTTOM_DETAIL.id
        key == XSettings.KEY_MOMENTS_SOURCE_LABEL || key == XSettings.KEY_MOMENTS_SOURCE_RANDOM ->
                WeChatFeatures.MOMENTS_SOURCE.id
        key == XSettings.KEY_MESSAGE_TAIL_SOURCE_LABEL || key == XSettings.KEY_MESSAGE_TAIL_SOURCE_RANDOM ->
                WeChatFeatures.MESSAGE_TAIL.id
        key.startsWith(XConfig.KEY_ANTI_REVOKE) -> antiRevokeSpec()?.id
        key.startsWith("fake_voice_duration") -> WeChatFeatures.FAKE_VOICE_DURATION.id
        key.startsWith("auto_original") -> WeChatFeatures.AUTO_ORIGINAL_IMAGE.id
        key.startsWith("fake_location") -> WeChatFeatures.FAKE_LOCATION.id
        key.startsWith("game_emoji") -> WeChatFeatures.GAME_EMOJI.id
        key.startsWith("fake_balance") -> WeChatFeatures.FAKE_BALANCE.id
        key.startsWith("ext_login") -> WeChatFeatures.EXT_LOGIN.id
        key.startsWith("red_packet") -> WeChatFeatures.AUTO_RED_PACKET.id
        key.startsWith("transfer") -> WeChatFeatures.AUTO_RECEIVE_TRANSFER.id
        key.startsWith("wechat_step_auto_") || key.startsWith("wechat_step_quiet_") ->
                WeChatFeatures.WECHAT_STEP.id
        else -> null
    }

    /** 切换主题。 */
    fun changeTheme(mode: ThemeMode) {
        preferences.edit { putString(XSettings.KEY_THEME, mode.storageValue) }
        themeMode = mode
    }

    /** 切换导航设置。 */
    fun changeNavPrefs(next: XNavPrefs) {
        preferences.edit {
            putBoolean(XSettings.KEY_UI_FLOATING_NAV, next.floatingBar)
            putBoolean(XSettings.KEY_UI_SWIPE_BACK, next.swipeBack)
            putBoolean(XSettings.KEY_UI_NAV_BLUR, next.blur)
        }
        navPrefs = next
    }

    /** 切换日志等级。 */
    fun changeLogLevel(level: XLog.Level) {
        XLog.i("X-Menu", "日志等级：${logLevel.label} 改为 ${level.label}")
        preferences.edit { putString(XSettings.KEY_LOG_LEVEL, level.id) }
        XLog.setLevel(level)
        XLog.setVerbose(level.minPriority <= XLog.Level.DEBUG.minPriority)
        logLevel = level
        XLog.i("X-Menu", "日志等级已生效：${level.label}")
    }

    /** 刷新诊断快照。 */
    fun refreshDiagnostics() {
        if (loadingDiagnostics) {
            diagnosticsPending = true
            return
        }
        loadingDiagnostics = true
        diagnosticsWorker.execute {
            val snapshot = try {
                DiagnosticsSnapshot.read(diagnosticsPreferences, hostId)
            } catch (t: Throwable) {
                XLog.w("X", "读取排查结果失败：${XLog.errorType(t)}")
                null
            }
            val adaptation = com.x.diagnostics.AdaptationCheck.diagnostic()
            mainHandler.post {
                loadingDiagnostics = false
                if (activity.isDestroyed) return@post
                if (diagnosticsPending) {
                    diagnosticsPending = false
                    refreshDiagnostics()
                } else {
                    diagnostics = snapshot
                    adaptationDiagnostic = adaptation
                }
            }
        }
    }

    private var loadingData = false
    private var reloadDataPending = false

    /** 刷新数据概览。 */
    private fun refreshData() {
        if (loadingData) {
            reloadDataPending = true
            return
        }
        loadingData = true
        val context = activity.applicationContext
        Thread {
            val qq = FeatureRegistry.isQq(hostId)
            val cacheBytes = readDataMetric { DexCacheAdmin.sizeBytes(context, hostId) }
            val snapshot = DataUi(
                    hostId = hostId,
                    databaseBytes = readDataMetric { XDataStore.fileBytesOrNull() },
                    dexCacheBytes = cacheBytes,
                    aiCacheBytes = if (qq) null else readDataMetric { com.x.ai.AiStore(context).cacheBytes() },
                    deletedCount = if (qq) null else XDataStore.deletedCountOrNull(),
                    backupCount = if (qq) null else XDataStore.backupCountOrNull(),
                    timeOverrideCount = if (qq) null else XDataStore.messageTimeOverrideCountOrNull(),
                    commentArchiveCount = if (qq) null else XDataStore.snsCommentArchiveCountOrNull(),
                    failedBackupCount = if (qq) null else XDataStore.failedBackupCountOrNull(),
                    fakeLikeCount = if (qq) null else readDataMetric { SnsFakeLikeFeature.count(context) },
                    fakeCommentCount = if (qq) null else readDataMetric { SnsFakeCommentFeature.count(context) },
                    realNameCount = if (qq) null else XDataStore.namespaceCountOrNull(REAL_NAME_NAMESPACE)
            )
            mainHandler.post {
                loadingData = false
                if (activity.isFinishing || activity.isDestroyed) return@post
                if (reloadDataPending) {
                    reloadDataPending = false
                    refreshData()
                } else {
                    data = snapshot.copy(operation = data.operation, operationInDialog = data.operationInDialog)
                }
            }
        }.start()
    }

    private inline fun <T> readDataMetric(read: () -> T?): T? = try {
        read()
    } catch (e: Exception) {
        XLog.w("X", "读取数据概览失败：${XLog.errorType(e)}")
        null
    }

    /** 数据管理页动作。 */
    fun dataActions(): DataActions = DataActions(
            refresh = { refreshData() },
            export = { exportConfig() },
            import = { importConfig() },
            clearDeleted = { clearDeleted() },
            restoreMessageOriginals = { restoreMessageOriginals() },
            clearCommentArchive = { clearCommentArchive() },
            clearFailedBackups = { clearFailedBackups() },
            clearDexCache = { clearDexCache() },
            clearAiCache = { runClean("清除 AI 缓存") {
                val context = activity.applicationContext
                val removed = com.x.ai.AiStore(context).clearCache()
                com.x.ai.AiUsageStore(context).clear()
                "已清除 ${formatSize(removed)} AI 缓存"
            } },
            clearAllData = { clearAllData() },
            recheckAdaptation = { force -> recheckAdaptation(force) },
            restart = ::showRestartNotice,
            clearFakeLikes = { clearFakeSns(true) },
            clearFakeComments = { clearFakeSns(false) },
            clearRealNameCache = { clearRealNameCache() },
            resetDiagnostics = {
                runClean("清除诊断记录", onSuccess = {
                    refreshDiagnostics()
                    toast(it)
                }) {
                    XDiagnostics.reset(diagnosticsPreferences)
                    "诊断记录已清除"
                }
            }
    )

    /** 数据操作互斥状态。 */
    private val cleaning = AtomicBoolean(false)

    private fun beginDataOperation(label: String, inDialog: Boolean = false): Boolean {
        if (!cleaning.compareAndSet(false, true)) return false
        data = data.copy(operation = label, operationInDialog = inDialog)
        return true
    }

    private fun endDataOperation() {
        cleaning.set(false)
        data = data.copy(operation = "", operationInDialog = false)
    }

    private fun runClean(label: String, onSuccess: (String) -> Unit = ::toast, task: () -> String) {
        if (!beginDataOperation(label)) return
        Thread {
            val outcome = runCatching(task)
            mainHandler.post {
                endDataOperation()
                outcome.fold(onSuccess = onSuccess, onFailure = { throwable ->
                    XLog.w("X/Clean", "$label 失败：" + XLog.errorType(throwable))
                    toast("${label}失败：" + (throwable.message ?: "未知错误"))
                })
                if (!activity.isFinishing && !activity.isDestroyed) refreshData()
            }
        }.start()
    }

    private fun clearDeleted() {
        runClean("删除朋友圈动态") {
            val ids = XDataStore.deletedIdList()
            val removed = SnsAntiRecallFeature.purgeMoments(ids)
            when {
                ids.isEmpty() -> "没有需要删除的动态"
                removed < 0 -> "存储层未就绪，先进一次朋友圈再回来删"
                removed < ids.size ->
                    "已删除${removed}条，${ids.size - removed}条未删成，记录保留"
                else -> "已删除${removed}条动态"
            }
        }
    }

    /** 恢复全部可读的编辑备份原文，返回需要提示的结果。 */
    private fun restoreBackupContents(): String? {
        val entries = XDataStore.backupEntries()
        val legacy = XDataStore.legacyBackupCount()
        val unreadable = (XDataStore.backupCount() - legacy - entries.size).coerceAtLeast(0)
        if (entries.isEmpty()) {
            return if (legacy + unreadable > 0) "${legacy + unreadable} 条旧备份或身份异常备份已保留，未自动恢复"
            else null
        }
        val feature = EditMessageFeature.shared()
        if (feature?.ready() != true) return "数据库未就绪，先进一次聊天再试"
        if (feature.backupAccount().isBlank()) return "当前账号未确认，全部备份已保留，请登录后重试"
        var restored = 0
        var kept = 0
        var partial = 0
        var otherAccount = 0
        val failed = mutableListOf<String>()
        for (entry in entries) {
            if (entry.identity?.account != feature.backupAccount()) {
                otherAccount++
                continue
            }
            val result = feature.restoreContent(entry.key)
            if (result == com.x.feature.wechat.EditRestoreResult.COMPLETE) {
                restored++
            } else {
                if (result == com.x.feature.wechat.EditRestoreResult.QUOTE_FAILED ||
                        result == com.x.feature.wechat.EditRestoreResult.CLEANUP_FAILED) partial++
                failed.add(entry.key)
                kept++
            }
        }
        if (restored > 0) {
            for (id in failed) XDataStore.markBackupFailed(id)
        }
        val message = when {
            kept == 0 -> "已恢复${restored}条原文"
            partial > 0 -> "完整恢复 $restored 条，$partial 条部分完成，$kept 条备份保留，可重试"
            restored == 0 -> "原文未恢复：数据库可能未就绪，重进会话再试"
            else -> "已恢复 ${restored} 条，${kept} 条恢复失败，备份已保留"
        }
        val retained = otherAccount + legacy + unreadable
        return message + if (retained > 0) "；另有 $retained 条其他账号、旧版或身份异常备份已保留" else ""
    }

    private fun recheckAdaptation(force: Boolean) {
        if (!beginDataOperation("检查当前版本适配", inDialog = true)) return
        notice = SettingsNotice("检查当前版本适配", "正在核对宿主接口，请稍候。", busy = true)
        com.x.diagnostics.AdaptationCheck.recheckAsync(force) { result ->
            mainHandler.post {
                endDataOperation()
                if (activity.isFinishing || activity.isDestroyed) return@post
                if (result.ran) {
                    refreshData()
                    refreshDiagnostics()
                    notice = SettingsNotice("适配检查结果", result.text, result.needsRestart, result.result)
                } else {
                    notice = SettingsNotice("暂时无法检查", "适配尚未就绪或已有检查正在进行，请稍后重试。")
                }
            }
        }
    }

    private fun clearDexCache() {
        runClean("删除全部适配缓存", onSuccess = { message ->
            com.x.diagnostics.AdaptationCheck.forgetRestartNotice(preferences)
            PendingRestartState.record("cache", "适配缓存已删除，重启后重新解析。")
            notice = SettingsNotice("适配缓存已删除", message, true)
        }) {
            val cleared = DexCacheAdmin.clear(activity.applicationContext, hostId)
            check(cleared) { "未能清除全部适配缓存，请重试" }
            "重启宿主后重新解析，配置与运行记录已保留。"
        }
    }

    /** 删除模块写在宿主里的全部数据。 */
    private fun clearAllData() {
        runClean("删除模块全部数据", onSuccess = { message ->
            refresh()
            PendingRestartState.updateSettings(preferences.all)
            PendingRestartState.record("all", "模块数据已清空，重启宿主后回到初始状态。")
            notice = SettingsNotice("模块数据已删除", message, true)
        }) {
            val context = activity.applicationContext
            check(DexCacheAdmin.clear(context, hostId)) { "适配缓存清除失败，请重试" }
            if (!FeatureRegistry.isQq(hostId)) {
                com.x.ai.AiRuntime.cancelAll()
                com.x.ai.AiRuntime.current?.clearSummaryCache()
                com.x.feature.wechat.ApiMediaRuntime.current?.cancel()
                AiStore(context).clearCache()
                val files = java.io.File(context.filesDir, "x-ai-files")
                check(!files.exists() || files.deleteRecursively()) { "接口文件清除失败，请重试" }
            }
            XDiagnostics.reset(diagnosticsPreferences)
            val rows = if (FeatureRegistry.isQq(hostId)) XDataStore.clearAll()
                    else SnsCommentAntiRecallFeature.clearArchive(XDataStore::clearAll)
            com.x.diagnostics.AdaptationCheck.forgetRestartNotice(preferences)
            check(preferences.edit().clear().commit()) { "配置清除失败，请重试" }
            com.x.feature.wechat.WeChatStepFeature.current()?.accountChanged()
            "已删除 $rows 条记录与全部缓存，重启宿主后生效。"
        }
    }

    private fun restoreMessageOriginals() {
        runClean("清理并恢复消息时间原文") {
            val parts = ArrayList<String>()
            restoreBackupContents()?.let(parts::add)
            val removed = EditMessageFeature.shared()?.restoreTimeOverrides()
                    ?: XDataStore.clearMessageTimeOverrides()
            if (removed > 0) parts.add("已清理 $removed 条时间记录并恢复原始时间")
            if (parts.isEmpty()) "没有需要恢复的消息原文或时间记录" else parts.joinToString("；")
        }
    }

    private fun clearCommentArchive() {
        runClean("清除评论历史归档") {
            val removed = SnsCommentAntiRecallFeature.clearArchive()
            "已清除 $removed 条评论历史归档并恢复列表显示，真实评论已保留"
        }
    }

    private fun clearFailedBackups() {
        runClean("清除多次恢复失败的备份") {
            val removed = XDataStore.clearFailedBackups()
            if (removed > 0) "已清除 ${removed} 条多次恢复失败的备份" else "未清除任何备份"
        }
    }

    /** 清空伪点赞或伪评论记录，并抹掉已写进朋友圈缓存的部分。 */
    private fun clearFakeSns(likePage: Boolean) {
        runClean(if (likePage) "清空全部伪点赞" else "清空全部伪评论") {
            val cleared = if (likePage) {
                SnsFakeLikeFeature.clearAll(activity)
            } else {
                SnsFakeCommentFeature.clearAll(activity)
            }
            if (cleared < 0) "存储层未就绪，先进一次朋友圈再试"
            else if (cleared == 0) (if (likePage) "暂无伪点赞记录" else "暂无伪评论记录")
            else "已清理 " + cleared + " 条动态的" + (if (likePage) "伪点赞" else "伪评论")
        }
    }

    /** 清空本机缓存的实名校验结果。 */
    private fun clearRealNameCache() {
        runClean("清空实名缓存") {
            val removed = XDataStore.clearNamespace(REAL_NAME_NAMESPACE)
            if (removed > 0) "已清空 $removed 条实名缓存" else "没有实名缓存"
        }
    }

    /** 打开宿主地图选点。 */
    fun pickFakeLocation() {
        val intent = Intent().apply {
            setClassName(
                    activity.packageName,
                    activity.packageName + ".plugin.location.ui.RedirectUI"
            )
            putExtra("map_view_type", 8)
        }
        if (!HostResultBridge.prepare(activity, FAKE_LOCATION_PICK_REQUEST) { picked ->
                    handlePickedLocation(picked)
                }) {
            toast("宿主尚未准备好，请稍后再打开地图")
            return
        }
        try {
            @Suppress("DEPRECATION")
            activity.startActivityForResult(intent, FAKE_LOCATION_PICK_REQUEST)
        } catch (t: Throwable) {
            HostResultBridge.cancel(FAKE_LOCATION_PICK_REQUEST)
            toast("启动宿主地图失败：" + t.message.orEmpty())
        }
    }

    /** 功能列表模型。 */
    fun featureModels(): List<FeatureUi> {
        val status = hostVersion?.let { hostAdapter?.statusFor(it) }
        val hostInternalsAllowed = status?.allowsHostInternals() == true
        val currentDiagnostics = diagnostics?.takeIf { it.version == hostVersion?.displayName() }
        val healthById = currentDiagnostics?.features?.associateBy { it.id }.orEmpty()
        val blockedById = currentDiagnostics?.blocked.orEmpty()
        return FeatureRegistry.of(hostId).filter { it.toggleable || it.locked }.map { spec ->
            val blocked = blockedById[spec.id].orEmpty()
            val health = healthById[spec.id]
            val switchable = !spec.locked && (!spec.requiresHostApis || hostInternalsAllowed)
            val kind = when {
                spec.id == WeChatFeatures.API_MESSAGE.id -> FeatureKind.API
                spec.id == WeChatFeatures.SCHEDULED_SEND.id -> FeatureKind.SCHEDULED_SEND
                spec.group == "AI" -> FeatureKind.AI
                spec.configKey == XConfig.KEY_ANTI_REVOKE -> FeatureKind.ANTI_REVOKE
                spec.configKey == XConfig.KEY_MESSAGE_TIME -> FeatureKind.MESSAGE_TIME
                spec.id == WeChatFeatures.REAL_NAME_TAIL.id -> FeatureKind.REAL_NAME_TAIL
                spec.id == WeChatFeatures.HOST_DIAGNOSTICS.id ||
                        spec.id == com.x.feature.qq.QqFeatures.HOST_DIAGNOSTICS.id -> FeatureKind.DIAGNOSTICS
                spec.id == WeChatFeatures.MOMENTS_BOTTOM_DETAIL.id -> FeatureKind.MOMENTS_BOTTOM_DETAIL
                spec.id == WeChatFeatures.SNS_ANTI_RECALL.id -> FeatureKind.SNS_ANTI_RECALL
                spec.id == WeChatFeatures.FAKE_SNS_LIKE.id ||
                        spec.id == WeChatFeatures.FAKE_SNS_COMMENT.id ||
                        spec.id == WeChatFeatures.FAKE_SNS_FORWARD.id -> FeatureKind.FAKE_SNS
                spec.id == WeChatFeatures.FAKE_LOCATION.id -> FeatureKind.FAKE_LOCATION
                spec.id == WeChatFeatures.GAME_EMOJI.id -> FeatureKind.GAME_EMOJI
                spec.id == WeChatFeatures.FAKE_BALANCE.id -> FeatureKind.FAKE_BALANCE
                spec.id == WeChatFeatures.EXT_LOGIN.id -> FeatureKind.EXT_LOGIN
                spec.id == WeChatFeatures.RED_PACKET_DETAILS.id -> FeatureKind.RED_PACKET_DETAILS
                spec.id == WeChatFeatures.AUTO_RED_PACKET.id ||
                        spec.id == WeChatFeatures.AUTO_RECEIVE_TRANSFER.id -> FeatureKind.PAYMENT
                spec == WeChatFeatures.MOMENTS_SOURCE -> FeatureKind.MOMENTS_SOURCE
                spec.id == WeChatFeatures.GROUP_ACTIVITY.id -> FeatureKind.GROUP_ACTIVITY
                spec.id == WeChatFeatures.MESSAGE_TAIL.id -> FeatureKind.MESSAGE_TAIL
                spec.id == WeChatFeatures.REPEAT_MESSAGE.id -> FeatureKind.REPEAT_MESSAGE
                spec.id == WeChatFeatures.VOICE_FORWARD.id -> FeatureKind.VOICE_FORWARD
                spec.id == WeChatFeatures.FAKE_VOICE_DURATION.id -> FeatureKind.FAKE_VOICE_DURATION
                spec.id == WeChatFeatures.EDIT_MESSAGE.id -> FeatureKind.EDIT_MESSAGE
                spec.id == WeChatFeatures.AUTO_ORIGINAL_IMAGE.id -> FeatureKind.AUTO_ORIGINAL_IMAGE
                spec.id == WeChatFeatures.SEC_MSG.id -> FeatureKind.SEC_MSG
                spec.id == WeChatFeatures.WECHAT_STEP.id -> FeatureKind.WECHAT_STEP
                spec.id == WeChatFeatures.FRIEND_CHECK.id -> FeatureKind.FRIEND_CHECK
                else -> FeatureKind.GENERIC
            }
            val enabled = spec.locked || (featureStates[spec.id] ?: spec.defaultEnabled)
            FeatureUi(
                    id = spec.id,
                    title = spec.label,
                    summary = spec.summary,
                    enabled = enabled,
                    switchEnabled = switchable,
                    badge = when {
                        !switchable && !spec.locked -> "待适配"
                        enabled -> "等待检查"
                        else -> HealthState.DISABLED.label()
                    },
                    healthState = health?.state,
                    requiredTargets = (spec.requiredTargets + spec.optionalTargets).distinct(),
                    hits = health?.hits ?: 0L,
                    failures = health?.failures ?: 0L,
                    lastSeen = health?.lastSeenLabel().orEmpty(),
                    lastSeenAt = health?.lastSeenAt ?: 0L,
                    group = runCatching { FeatureGroup.valueOf(spec.group) }
                            .getOrDefault(FeatureGroup.OTHER),
                    kind = kind,
                    locked = spec.locked,
                    blockedReason = blocked.ifEmpty {
                        if (health?.state == HealthState.ERROR) health.error.ifEmpty { "安装失败，当前无法生效" } else ""
                    }
            ).withHealth(health, blocked)
        }
    }

    private fun applyText(current: ChatUi, key: String, value: String): ChatUi = when (key) {
        XSettings.KEY_GROUP_ACTIVITY -> current.copy(groupActivity = value)
        XSettings.KEY_ANTI_REVOKE_NOTICE_TEXT -> current.copy(noticeText = value)
        XSettings.KEY_ANTI_REVOKE_TIME_FORMAT -> current.copy(noticeTimeFormat = value)
        XSettings.KEY_TIME_POSITION -> current.copy(timePosition = value)
        XSettings.KEY_MESSAGE_TIME_PATTERN -> current.copy(messageTimePattern = value)
        XSettings.KEY_MESSAGE_TIME_TEXT_COLOR -> current.copy(messageTimeTextColor = value)
        XSettings.KEY_MESSAGE_TIME_TEXT_COLOR_DARK -> current.copy(messageTimeTextColorDark = value)
        XSettings.KEY_MESSAGE_TIME_TEXT_SIZE -> current.copy(messageTimeTextSize = value)
        XSettings.KEY_MESSAGE_TIME_MARGIN_H -> current.copy(messageTimeMarginH = value)
        XSettings.KEY_MESSAGE_TIME_MARGIN_V -> current.copy(messageTimeMarginV = value)
        XSettings.KEY_FAKE_VOICE_DURATION_MS -> current.copy(fakeVoiceDurationMs = value)
        XSettings.KEY_REAL_NAME_MASK_REPLACEMENT -> current.copy(realNameMaskReplacement = value)
        else -> current
    }

    private fun applyMomentsText(current: MomentsUi, key: String, value: String): MomentsUi =
            when (key) {
                XSettings.KEY_MOMENTS_SOURCE_LABEL -> current.copy(sourceLabel = value)
                XSettings.KEY_MESSAGE_TAIL_SOURCE_LABEL -> current.copy(messageTailSourceLabel = value)
                XSettings.KEY_MOMENTS_DETAIL_TEXT_FORMAT -> current.copy(textFormat = value)
                XSettings.KEY_MOMENTS_DETAIL_TIME_FORMAT -> current.copy(timeFormat = value)
                XSettings.KEY_MOMENTS_DETAIL_DELETED_MARK -> current.copy(deletedMark = value)
                XSettings.KEY_SNS_COMMENT_DELETED_MARK -> current.copy(commentDeletedMark = value)
                else -> current
            }

    private fun applyToolsText(current: ToolsUi, key: String, value: String): ToolsUi =
            when (key) {
                XSettings.KEY_FAKE_LOCATION_LAT -> current.copy(latitude = value)
                XSettings.KEY_FAKE_LOCATION_LNG -> current.copy(longitude = value)
                XSettings.KEY_FAKE_LOCATION_NAME -> current.copy(locationName = value)
                XSettings.KEY_GAME_EMOJI_DICE -> current.copy(dice = value)
                XSettings.KEY_GAME_EMOJI_RPS -> current.copy(rps = value)
                XSettings.KEY_GAME_EMOJI_MODE -> current.copy(gameEmojiMode = value)
                XSettings.KEY_FAKE_BALANCE_AMOUNT -> current.copy(balanceAmount = value)
                XSettings.KEY_FAKE_BALANCE_MODE -> current.copy(balanceMode = value)
                XSettings.KEY_RED_PACKET_FILTER_MODE -> current.copy(redPacketFilterMode = value)
                XSettings.KEY_RED_PACKET_WHITELIST -> current.copy(redPacketWhitelist = value)
                XSettings.KEY_RED_PACKET_BLACKLIST -> current.copy(redPacketBlacklist = value)
                XSettings.KEY_RED_PACKET_DELAY_MS -> current.copy(redPacketDelayMs = value)
                XSettings.KEY_TRANSFER_FILTER_MODE -> current.copy(transferFilterMode = value)
                XSettings.KEY_TRANSFER_WHITELIST -> current.copy(transferWhitelist = value)
                XSettings.KEY_TRANSFER_BLACKLIST -> current.copy(transferBlacklist = value)
                XSettings.KEY_TRANSFER_DELAY_MS -> current.copy(transferDelayMs = value)
                XSettings.KEY_WECHAT_STEP_AUTO_STEP -> current.copy(stepAutoStep = value)
                XSettings.KEY_WECHAT_STEP_AUTO_STOP -> current.copy(stepAutoStop = value)
                XSettings.KEY_WECHAT_STEP_QUIET_START -> current.copy(stepQuietStart = value)
                XSettings.KEY_WECHAT_STEP_QUIET_END -> current.copy(stepQuietEnd = value)
                else -> current
            }

    @Suppress("DEPRECATION")
    private fun exportConfig() {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/json"
            putExtra(Intent.EXTRA_TITLE, "x_config_$stamp.json")
            addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
        if (!HostResultBridge.prepare(activity, CONFIG_EXPORT_REQUEST) { result ->
                    result?.data?.let { exportTo(it) }
                }) {
            toast("宿主尚未准备好，请稍后再导出")
            return
        }
        try {
            activity.startActivityForResult(intent, CONFIG_EXPORT_REQUEST)
        } catch (t: Throwable) {
            HostResultBridge.cancel(CONFIG_EXPORT_REQUEST)
            toast("打开文件选择器失败：" + t.message.orEmpty())
        }
    }

    private fun exportTo(uri: Uri) {
        runClean("导出配置") {
            val ai = if (data.qq) null else AiStore(activity).exportConfig()
            val api = if (data.qq) null else ApiStore(activity).exportConfig()
            val aiCount = (ai?.get("providers") as? JsonArray)?.size ?: 0
            val apiCount = (api?.get("profiles") as? JsonArray)?.size ?: 0
            val count = XConfigTransfer.export(
                    activity.contentResolver, preferences, uri, hostId,
                    ai.takeIf { aiCount > 0 }, api.takeIf { apiCount > 0 }
            )
            XLog.i("X-Menu", "导出配置：模块设置=$count AI=$aiCount 通用接口=$apiCount")
            buildString {
                append("已导出${count}项模块设置")
                if (aiCount > 0) append("、${aiCount}个 AI 接口")
                if (apiCount > 0) append("、${apiCount}个通用接口")
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun importConfig() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        if (!HostResultBridge.prepare(activity, CONFIG_IMPORT_REQUEST) { result ->
                    result?.data?.let { importFrom(it) }
                }) {
            toast("宿主尚未准备好，请稍后再导入")
            return
        }
        try {
            activity.startActivityForResult(intent, CONFIG_IMPORT_REQUEST)
        } catch (t: Throwable) {
            HostResultBridge.cancel(CONFIG_IMPORT_REQUEST)
            toast("打开文件选择器失败：" + t.message.orEmpty())
        }
    }

    private fun importFrom(uri: Uri) {
        var before: Map<String, *> = emptyMap<String, Any>()
        var servicesChanged = false
        runClean("导入配置", onSuccess = { message ->
            if (servicesChanged) {
                com.x.ai.AiRuntime.cancelAll()
                AiUiConfigChanges.changed()
            }
            val after = preferences.all
            val toggles = FeatureRegistry.of(hostId).filter { it.toggleable && !it.locked }
            val changedKeys = after.keys.filter { before[it] != after[it] }.toMutableSet()
            for (spec in toggles) {
                if (!changedKeys.remove(spec.configKey)) continue
                val enabled = after[spec.configKey] as? Boolean ?: spec.defaultEnabled
                if (enabled == (before[spec.configKey] ?: spec.defaultEnabled)) continue
                notifyToggle(spec.id, enabled)
            }
            changedKeys.mapNotNull(::appearanceFeature).distinct().forEach(FeatureRuntime::onAppearanceChanged)
            refresh()
            PendingRestartState.updateSettings(after)
            if (SettingsRestartPolicy.changed(before, after) &&
                    pendingRestart.reasons.keys.any(SettingsRestartPolicy::requiresRestart)) {
                notice = SettingsNotice(message, pendingRestart.summary, true)
            } else {
                toast(message)
            }
        }) {
            before = preferences.all
            var aiCount = 0
            var apiCount = 0
            val count = XConfigTransfer.importFrom(activity.contentResolver, preferences, uri, hostId) { ai, api, save ->
                if (ai == null && api == null) save() else {
                    servicesChanged = true
                    val database = XDataStore.databasePreferences(activity, XConfig.AI_DATA_NAMESPACE)
                    val editor = database.edit()
                    ai?.let { aiCount = AiStore(activity).stageImport(it, editor) }
                    api?.let { apiCount = ApiStore(activity).stageImport(it, editor) }
                    database.transaction {
                        check(editor.commit()) { "接口配置导入失败" }
                        save()
                    }
                }
            }
            XLog.i("X-Menu", "导入配置：模块设置=$count AI=$aiCount 通用接口=$apiCount")
            if (count == 0 && aiCount == 0 && apiCount == 0) "未导入任何配置"
            else buildString {
                append("已导入${count}项模块设置")
                if (aiCount > 0) append("、${aiCount}个 AI 接口")
                if (apiCount > 0) append("、${apiCount}个通用接口")
                if (aiCount > 0) append("。请重新选择模型并配置能力路由")
            }
        }
    }

    private fun handlePickedLocation(data: Intent?) {
        if (data == null) return
        val picked = extractLocation(data) ?: run {
            toast("没有读到所选位置的坐标")
            return
        }
        preferences.edit {
            putString(XSettings.KEY_FAKE_LOCATION_LAT, formatCoordinate(picked.first))
            putString(XSettings.KEY_FAKE_LOCATION_LNG, formatCoordinate(picked.second))
            putString(XSettings.KEY_FAKE_LOCATION_NAME, picked.third)
        }
        refreshTools()
        toast("已保存位置：" + picked.third.ifBlank { "所选坐标" })
    }

    @Suppress("DEPRECATION")
    private fun extractLocation(data: Intent): Triple<Double, Double, String>? {
        var name = firstNonBlank(
                data.getStringExtra("Kwebmap_locaion"),
                data.getStringExtra("kwebmap_locaion"),
                data.getStringExtra("Kwebmap_name")
        )
        val latitude = data.getDoubleExtra("kwebmap_slat", Double.NaN)
        val longitude = data.getDoubleExtra("kwebmap_lng", Double.NaN)
        if (isValidCoordinate(latitude, longitude)) {
            return Triple(latitude, longitude, name)
        }
        val parcelable: Parcelable? =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    data.getParcelableExtra("KLocationIntent", Parcelable::class.java)
                } else {
                    data.getParcelableExtra("KLocationIntent")
                }
        if (parcelable != null) {
            name = firstNonBlank(
                    name, readStringField(parcelable, "g"), readStringField(parcelable, "h")
            )
            val pickedLatitude = readDoubleField(parcelable, "d")
            val pickedLongitude = readDoubleField(parcelable, "e")
            if (pickedLatitude != null && pickedLongitude != null &&
                    isValidCoordinate(pickedLatitude, pickedLongitude)) {
                return Triple(pickedLatitude, pickedLongitude, name)
            }
            val doubles = parcelable.javaClass.declaredFields
                    .filter { it.type == Double::class.javaPrimitiveType }
                    .mapNotNull { field ->
                        runCatching {
                            field.isAccessible = true
                            field.getDouble(parcelable)
                        }.getOrNull()
                    }
            if (doubles.size >= 2 && isValidCoordinate(doubles[0], doubles[1])) {
                return Triple(doubles[0], doubles[1], name)
            }
        }
        return null
    }

    private fun readDoubleField(target: Any, name: String): Double? = runCatching {
        val field = target.javaClass.getDeclaredField(name)
        field.isAccessible = true
        field.getDouble(target)
    }.getOrNull()

    private fun readStringField(target: Any, name: String): String = runCatching {
        val field = target.javaClass.getDeclaredField(name)
        field.isAccessible = true
        (field.get(target) as? String).orEmpty()
    }.getOrDefault("")

    private fun isValidCoordinate(latitude: Double, longitude: Double): Boolean =
            latitude.isFinite() && longitude.isFinite() &&
                    latitude in -90.0..90.0 && longitude in -180.0..180.0

    private fun formatCoordinate(value: Double): String =
            String.format(Locale.US, "%.6f", value)

    private fun firstNonBlank(vararg values: String?): String =
            values.firstOrNull { !it.isNullOrBlank() }.orEmpty()

    private fun toast(message: String) {
        com.x.core.XToast.show(activity, message)
    }

    private fun refresh() {
        themeMode = ThemeMode.from(preferences.getString(XSettings.KEY_THEME, null))
        logLevel = XLog.Level.fromId(preferences.getString(XSettings.KEY_LOG_LEVEL, null))
        XLog.setLevel(logLevel)
        XLog.setVerbose(logLevel.minPriority <= XLog.Level.DEBUG.minPriority)
        navPrefs = readNavPrefs()
        featureStates = FeatureRegistry.of(hostId).filter { it.toggleable }.associate { spec ->
            spec.id to preferences.getBoolean(spec.configKey, spec.defaultEnabled)
        }
        refreshChat()
        refreshMoments()
        refreshTools()
        refreshDiagnostics()
        refreshData()
    }

    /** 当前宿主的防撤回功能。 */
    private fun antiRevokeSpec(): FeatureSpec? =
            FeatureRegistry.of(hostId).firstOrNull { it.configKey == XConfig.KEY_ANTI_REVOKE }

    /** 当前宿主的消息时间功能。 */
    private fun messageTimeSpec(): FeatureSpec? =
            FeatureRegistry.of(hostId).firstOrNull { it.configKey == XConfig.KEY_MESSAGE_TIME }

    private fun refreshChat() {
        chat = ChatUi(
                antiRevokeEnabled = antiRevokeSpec()?.let { spec ->
                    featureStates[spec.id] ?: spec.defaultEnabled
                } ?: false,
                groupActivity = rawOrBlank(XSettings.KEY_GROUP_ACTIVITY),
                swipeQuote = preferences.getBoolean(XSettings.KEY_SWIPE_QUOTE, false),
                swipeRepeat = preferences.getBoolean(XSettings.KEY_SWIPE_REPEAT, false),
                chatVoiceForwardEnabled = preferences.getBoolean(
                        XSettings.KEY_CHAT_VOICE_FORWARD, true
                ),
                chatVoiceSaveEnabled = preferences.getBoolean(
                        XSettings.KEY_CHAT_VOICE_SAVE, true
                ),
                favoriteVoiceForwardEnabled = preferences.getBoolean(
                        XSettings.KEY_FAVORITE_VOICE_FORWARD, true
                ),
                favoriteVoiceSaveEnabled = preferences.getBoolean(
                        XSettings.KEY_FAVORITE_VOICE_SAVE, true
                ),
                noticeEnabled = preferences.getBoolean(
                        XSettings.KEY_ANTI_REVOKE_NOTICE, XConfig.DEFAULT_ANTI_REVOKE_NOTICE
                ),
                selfCustomNoticeEnabled = preferences.getBoolean(
                        XSettings.KEY_ANTI_REVOKE_SELF_CUSTOM_NOTICE, false
                ),
                showNativeNoticeEnabled = preferences.getBoolean(
                        XSettings.KEY_ANTI_REVOKE_SHOW_NATIVE_NOTICE, true
                ),
                noticeText = rawOrBlank(XSettings.KEY_ANTI_REVOKE_NOTICE_TEXT),
                noticeTimeFormat = rawOrBlank(XSettings.KEY_ANTI_REVOKE_TIME_FORMAT),
                messageTimeEnabled = messageTimeSpec()?.let { spec ->
                    featureStates[spec.id] ?: spec.defaultEnabled
                } ?: false,
                timePosition = rawOrBlank(XSettings.KEY_TIME_POSITION),
                messageTimePattern = rawOrBlank(XSettings.KEY_MESSAGE_TIME_PATTERN),
                messageTimeTextColor = rawOrBlank(XSettings.KEY_MESSAGE_TIME_TEXT_COLOR),
                messageTimeTextColorDark = rawOrBlank(XSettings.KEY_MESSAGE_TIME_TEXT_COLOR_DARK),
                messageTimeTextSize = rawOrBlank(XSettings.KEY_MESSAGE_TIME_TEXT_SIZE),
                messageTimeMarginH = rawOrBlank(XSettings.KEY_MESSAGE_TIME_MARGIN_H),
                messageTimeMarginV = rawOrBlank(XSettings.KEY_MESSAGE_TIME_MARGIN_V),
                fakeVoiceDurationMs = rawOrBlank(XSettings.KEY_FAKE_VOICE_DURATION_MS),
                fakeVoiceDurationApplyForward = preferences.getBoolean(
                        XSettings.KEY_FAKE_VOICE_DURATION_APPLY_FORWARD, false
                ),
                editMessageTimeEnabled = preferences.getBoolean(
                        XConfig.KEY_EDIT_MESSAGE_TIME, XConfig.DEFAULT_EDIT_MESSAGE_TIME
                ),
                autoOriginalSend = preferences.getBoolean(
                        XSettings.KEY_AUTO_ORIGINAL_SEND, XSettings.DEFAULT_AUTO_ORIGINAL_SEND
                ),
                autoOriginalLive = preferences.getBoolean(
                        XSettings.KEY_AUTO_ORIGINAL_LIVE, XSettings.DEFAULT_AUTO_ORIGINAL_LIVE
                ),
                autoOriginalView = preferences.getBoolean(
                        XSettings.KEY_AUTO_ORIGINAL_VIEW, XSettings.DEFAULT_AUTO_ORIGINAL_VIEW
                ),
                realNameGroupNickname = preferences.getBoolean(
                        XSettings.KEY_REAL_NAME_GROUP_NICKNAME, XSettings.DEFAULT_REAL_NAME_GROUP_NICKNAME
                ),
                realNameMaskReplacement = preferences.getString(
                        XSettings.KEY_REAL_NAME_MASK_REPLACEMENT, ""
                ) ?: "",
                secMsgSendEnabled = preferences.getBoolean(
                        XSettings.KEY_SEC_MSG_SEND, XSettings.DEFAULT_SEC_MSG_SEND
                ),
                secMsgAntiEnabled = preferences.getBoolean(
                        XSettings.KEY_SEC_MSG_ANTI, XSettings.DEFAULT_SEC_MSG_ANTI
                )
        )
    }

    private fun refreshMoments() {
        moments = MomentsUi(
                sourceLabel = rawOrBlank(XSettings.KEY_MOMENTS_SOURCE_LABEL),
                sourceRandom = preferences.getBoolean(XSettings.KEY_MOMENTS_SOURCE_RANDOM, false),
                messageTailSourceLabel = rawOrBlank(XSettings.KEY_MESSAGE_TAIL_SOURCE_LABEL),
                messageTailSourceRandom = preferences.getBoolean(
                        XSettings.KEY_MESSAGE_TAIL_SOURCE_RANDOM, false
                ),
                bottomDetailEnabled = featureStates[WeChatFeatures.MOMENTS_BOTTOM_DETAIL.id]
                        ?: WeChatFeatures.MOMENTS_BOTTOM_DETAIL.defaultEnabled,
                textFormat = rawOrBlank(XSettings.KEY_MOMENTS_DETAIL_TEXT_FORMAT),
                timeFormat = rawOrBlank(XSettings.KEY_MOMENTS_DETAIL_TIME_FORMAT),
                hideGroupIcon = preferences.getBoolean(
                        XSettings.KEY_MOMENTS_DETAIL_HIDE_GROUP, false
                ),
                deletedMark = rawOrBlank(XSettings.KEY_MOMENTS_DETAIL_DELETED_MARK),
                antiRecallEnabled = featureStates[WeChatFeatures.SNS_ANTI_RECALL.id]
                        ?: WeChatFeatures.SNS_ANTI_RECALL.defaultEnabled,
                commentAntiRecallEnabled = preferences.getBoolean(
                        XSettings.KEY_SNS_COMMENT_ANTI_RECALL, XSettings.DEFAULT_SNS_COMMENT_ANTI_RECALL
                ),
                commentDeletedMark = rawOrBlank(XSettings.KEY_SNS_COMMENT_DELETED_MARK)
        )
    }

    private fun refreshTools() {
        tools = ToolsUi(
                latitude = rawOrBlank(XSettings.KEY_FAKE_LOCATION_LAT),
                longitude = rawOrBlank(XSettings.KEY_FAKE_LOCATION_LNG),
                locationName = rawOrBlank(XSettings.KEY_FAKE_LOCATION_NAME),
                appletEnabled = preferences.getBoolean(XSettings.KEY_FAKE_LOCATION_APPLET, true),
                dice = rawOrBlank(XSettings.KEY_GAME_EMOJI_DICE),
                rps = rawOrBlank(XSettings.KEY_GAME_EMOJI_RPS),
                gameEmojiMode = rawOrBlank(XSettings.KEY_GAME_EMOJI_MODE),
                balanceAmount = rawOrBlank(XSettings.KEY_FAKE_BALANCE_AMOUNT),
                balanceMode = rawOrBlank(XSettings.KEY_FAKE_BALANCE_MODE),
                extSyncRecent = preferences.getBoolean(XSettings.KEY_EXT_LOGIN_SYNC_RECENT, true),
                extAutoDevice = preferences.getBoolean(XSettings.KEY_EXT_LOGIN_AUTO_DEVICE, true),
                redPacketFilterMode = rawOrBlank(XSettings.KEY_RED_PACKET_FILTER_MODE).ifBlank { "0" },
                redPacketWhitelist = rawOrBlank(XSettings.KEY_RED_PACKET_WHITELIST),
                redPacketBlacklist = rawOrBlank(XSettings.KEY_RED_PACKET_BLACKLIST),
                redPacketDelayMs = rawOrBlank(XSettings.KEY_RED_PACKET_DELAY_MS).ifBlank { "0" },
                redPacketGrabSelf = preferences.getBoolean(
                        XSettings.KEY_RED_PACKET_GRAB_SELF, XSettings.DEFAULT_RED_PACKET_GRAB_SELF
                ),
                transferFilterMode = rawOrBlank(XSettings.KEY_TRANSFER_FILTER_MODE).ifBlank { "0" },
                transferWhitelist = rawOrBlank(XSettings.KEY_TRANSFER_WHITELIST),
                transferBlacklist = rawOrBlank(XSettings.KEY_TRANSFER_BLACKLIST),
                transferDelayMs = rawOrBlank(XSettings.KEY_TRANSFER_DELAY_MS).ifBlank { "0" },
                stepAutoStep = rawOrBlank(XSettings.KEY_WECHAT_STEP_AUTO_STEP),
                stepAutoStop = rawOrBlank(XSettings.KEY_WECHAT_STEP_AUTO_STOP),
                stepQuietStart = rawOrBlank(XSettings.KEY_WECHAT_STEP_QUIET_START),
                stepQuietEnd = rawOrBlank(XSettings.KEY_WECHAT_STEP_QUIET_END)
        )
    }

    private fun rawOrBlank(key: String): String = preferences.getString(key, "") ?: ""

    private companion object {
        val diagnosticsWorker = Executors.newSingleThreadExecutor { task ->
            Thread(task, "X-Diagnostics").apply { isDaemon = true }
        }
    }

}

/** 读取宿主版本信息，读取失败返回 null。 */
@SuppressLint("NewApi")
internal fun readHostVersion(context: Context): HostVersion? = try {
    val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        context.packageManager.getPackageInfo(
                context.packageName, PackageManager.PackageInfoFlags.of(0)
        )
    } else {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(context.packageName, 0)
    }
    val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        info.longVersionCode
    } else {
        @Suppress("DEPRECATION")
        info.versionCode.toLong()
    }
    HostVersion(
            versionCode,
            info.versionName ?: "?",
            info.applicationInfo?.sourceDir ?: "",
            com.x.host.HostRegistry.find(context.packageName)?.label ?: "宿主"
    )
} catch (t: Throwable) {
    XLog.w("X", "读取宿主版本失败：${XLog.errorType(t)}")
    null
}
