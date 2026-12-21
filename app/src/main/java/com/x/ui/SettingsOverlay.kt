package com.x.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Outline
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.PathInterpolator
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toArgb
import androidx.navigationevent.NavigationEvent
import androidx.navigationevent.NavigationEventHandler
import androidx.navigationevent.NavigationEventInfo
import com.x.core.XLog
import com.x.host.SettingsEntryInjector
import com.x.host.XActivity
import com.x.ui.components.XDialogActions
import com.x.ui.components.XDialogForm
import com.x.ui.components.XDialogHint
import com.x.ui.components.XDialogSingleAction
import com.x.ui.components.XProgressBar
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.window.WindowDialog

/** 设置在宿主进程内显示。 */
object SettingsOverlay {

    private const val TAG = "X-Menu"
    private const val PAGE_TAG = "x.settings.page"

    @SuppressLint("StaticFieldLeak")
    @Volatile
    private var current: Overlay? = null

    internal fun isShowing(): Boolean = current != null

    /** 加号菜单点击入口。 */
    @JvmStatic
    fun show(context: Context) = show(context, diagnostics = false)

    internal fun showDiagnostics(context: Context) = show(context, diagnostics = true)

    /** 从通知等入口直接打开指定功能页。 */
    @JvmStatic
    fun showFeature(context: Context, featureId: String) =
            show(context, diagnostics = false, featureId = featureId)

    private fun show(context: Context, diagnostics: Boolean, featureId: String? = null) {
        val activity = context.findActivity()
        if (activity == null) {
            XLog.e(TAG, "找不到宿主 Activity，无法显示设置页")
            return
        }
        if (activity.isFinishing || activity.isDestroyed) {
            XLog.w(TAG, "宿主 Activity 已结束，忽略本次打开")
            return
        }
        current?.let { previous ->
            if (previous.activity === activity) {
                if (featureId != null) previous.openFeature(featureId)
                if (diagnostics) previous.openDiagnostics()
                return
            }
            previous.close()
        }
        dismissStalePage(activity)
        val mount = OverlayMount.create(
                activity, backPressed = true, navigationOwner = true
        )
        if (mount == null) {
            XLog.e(TAG, "decorView 不可用，无法显示设置页")
            return
        }
        var overlay: Overlay? = null
        try {
            val created = Overlay(activity, mount, featureId)
            overlay = created
            current = created
            if (diagnostics) created.openDiagnostics()
            SettingsEntryInjector.suspendEntry(activity)
            created.show()
            XLog.i(TAG, "设置页已显示在 " + activity.javaClass.name)
        } catch (t: Throwable) {
            runCatching { overlay?.abortShow() }.onFailure(t::addSuppressed)
            if (current === overlay) current = null
            if (overlay == null) SettingsEntryInjector.resumeEntry(activity)
            XLog.e(TAG, "显示设置页失败", t)
        }
    }

    /** 返回键先交给设置页处理。 */
    @JvmStatic
    fun handleBackKey(activity: Activity, event: KeyEvent): Boolean {
        if (event.keyCode != KeyEvent.KEYCODE_BACK) return false
        val overlay = current
        if (overlay != null && XActivity.canRouteBackFrom(activity)) {
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
                overlay.mount.onBackPressedDispatcher.onBackPressed()
            }
            return true
        }
        return false
    }

    @JvmStatic
    fun handleHostBackPressed(activity: Activity): Boolean {
        val overlay = current ?: return false
        if (!XActivity.canRouteBackFrom(activity)) return false
        overlay.mount.onBackPressedDispatcher.onBackPressed()
        return true
    }

    private fun dismissStalePage(activity: Activity): Boolean {
        val decor = activity.window?.decorView as? ViewGroup ?: return false
        val stale = decor.findViewWithTag<View>(PAGE_TAG) ?: return false
        (stale.parent as? ViewGroup)?.removeView(stale)
        stale.setTag(null)
        XLog.i(TAG, "清理残留的设置页")
        return true
    }

    private fun Context.findActivity(): Activity? {
        var context: Context? = this
        while (context is ContextWrapper) {
            if (context is Activity) return context
            context = context.baseContext
        }
        return null
    }

    private class Overlay(
            val activity: Activity,
            val mount: OverlayMount,
            initialFeatureId: String? = null
    ) {

        private val page = mount.container
        private val state = SettingsState(
                activity.getSharedPreferences(
                        com.x.config.XSettings.FILE_NAME,
                        Context.MODE_PRIVATE
                ),
                com.x.data.XDataStore.preferences(
                        activity, com.x.diagnostics.XDiagnostics.FILE_NAME
                ),
                activity
        )

        private val density = activity.resources.displayMetrics.density
        private val enterInterpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
        private val exitInterpolator = PathInterpolator(0.3f, 0f, 1f, 1f)

        private var closing = false
        private var detached = false
        private var stopObserving: (() -> Unit)? = null
        private var entered = false
        private var cornerRadius = 0f
        private var cornerAnimator: ValueAnimator? = null
        private var rootAtRoot = true
        private var diagnosticsRequest by mutableIntStateOf(0)
        private var requestedFeature by mutableStateOf(initialFeatureId)
        private var featureRequest by mutableIntStateOf(if (initialFeatureId != null) 1 else 0)
        private var rootBackAction: () -> Unit = { close() }
        private val rootBackHandler = object : NavigationEventHandler<NavigationEventInfo>(
                NavigationEventInfo.None, true
        ) {
            override fun onBackStarted(event: NavigationEvent) {
                if (rootAtRoot) renderBackProgress(0f)
            }

            override fun onBackProgressed(event: NavigationEvent) {
                if (rootAtRoot) renderBackProgress(event.progress)
            }

            override fun onBackCancelled() {
                if (rootAtRoot) resetBackProgress()
            }

            override fun onBackCompleted() {
                rootBackAction()
            }
        }

        fun openDiagnostics() {
            if (closing || detached) return
            state.dismissNotice()
            state.refreshDiagnostics()
            diagnosticsRequest++
        }

        fun openFeature(featureId: String) {
            if (closing || detached) return
            state.dismissNotice()
            requestedFeature = featureId
            featureRequest++
        }

        fun show() {
            stopObserving = com.x.diagnostics.AdaptationCheck.observe(state::refreshDiagnostics)
            page.isClickable = true
            page.setOnClickListener { }
            page.tag = PAGE_TAG
            page.alpha = 0f
            page.scaleX = 0.94f
            page.scaleY = 0.94f
            page.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(view: View) = Unit

                override fun onViewDetachedFromWindow(view: View) {
                    detach()
                }
            })

            mount.attach()
            mount.enableBackPipeline()
            mount.setPredictiveBackEnabled(supportsPredictiveBack)
            mount.navigationEventDispatcher.addHandler(rootBackHandler)
            XActivity.setOverlayBackTarget(activity) { focused ->
                mount.setPlatformBackActivity(focused)
            }

            page.viewTreeObserver.addOnPreDrawListener(
                    object : android.view.ViewTreeObserver.OnPreDrawListener {
                        override fun onPreDraw(): Boolean {
                            page.viewTreeObserver.removeOnPreDrawListener(this)
                            if (!closing && !entered) animateIn()
                            return true
                        }
                    }
            )

            mount.composeView.setContent {
                XTheme(state.themeMode) {
                    val features = remember(state.featureStates, state.diagnostics) {
                        state.featureModels()
                    }
                    val background = MiuixTheme.colorScheme.surface
                    LaunchedEffect(background) {
                        page.setBackgroundColor(background.toArgb())
                    }
                    val deviceModel by state.deviceModel.collectAsState()
                    XApp(
                            appVersion = state.appVersion,
                            deviceModel = deviceModel,
                            hostVersion = state.hostVersion,
                            hostAdapter = state.hostAdapter,
                            diagnostics = state.diagnostics,
                            adaptationDiagnostic = state.adaptationDiagnostic,
                            diagnosticsRequest = diagnosticsRequest,
                            openFeatureId = requestedFeature,
                            openFeatureRequest = featureRequest,
                            features = features,
                            themeMode = state.themeMode,
                            chat = state.chat,
                            moments = state.moments,
                            tools = state.tools,
                            data = state.data,
                            dataActions = remember(state) { state.dataActions() },
                            onToggleFeature = state::toggleFeature,
                            onUpdateTextSetting = state::updateText,
                            onUpdateFlagSetting = state::updateFlag,
                            onPickLocation = state::pickFakeLocation,
                            onThemeChange = state::changeTheme,
                            navPrefs = state.navPrefs,
                            onNavPrefsChange = state::changeNavPrefs,
                            logLevel = state.logLevel,
                            onLogLevelChange = state::changeLogLevel,
                            pendingRestart = state.pendingRestart,
                            onOpenRestart = state::showRestartNotice,
                            onRefreshDiagnostics = state::refreshDiagnostics,
                            onClose = ::close,
                            onBackState = ::updateRootBackState
                    )
                    var retainedNotice by remember { mutableStateOf(state.notice) }
                    LaunchedEffect(state.notice) { state.notice?.let { retainedNotice = it } }
                    val notice = state.notice ?: retainedNotice
                    WindowDialog(show = state.notice != null, title = notice?.title.orEmpty(), onDismissRequest = state::dismissNotice,
                            onDismissFinished = { if (state.notice == null) retainedNotice = null }) {
                        if (notice != null) {
                            XDialogForm(actions = {
                                if (notice.busy) {
                                    XDialogSingleAction("正在处理", enabled = false, onClick = {})
                                } else if (notice.needsRestart) {
                                    XDialogActions(
                                            primaryText = if (state.restarting) "正在重启" else "立即重启",
                                            onPrimary = state::restartHost,
                                            onClose = state::dismissNotice,
                                            closeText = "稍后重启",
                                            enabled = !state.restarting
                                    )
                                } else if (notice.result?.requiresAttention == true) {
                                    XDialogActions(
                                            primaryText = "查看诊断",
                                            onPrimary = ::openDiagnostics,
                                            onClose = state::dismissNotice,
                                            closeText = "我知道了"
                                    )
                                } else {
                                    XDialogSingleAction("完成", onClick = state::dismissNotice)
                                }
                            }) {
                                XDialogHint(notice.message)
                                if (notice.busy) XProgressBar(null)
                            }
                        }
                    }
                }
            }
            state.refreshDiagnostics()
        }

        private fun updateRootBackState(atRoot: Boolean, backAction: () -> Unit) {
            rootAtRoot = atRoot
            rootBackAction = backAction
            if (!atRoot) resetBackProgress()
        }

        private fun renderBackProgress(progress: Float) {
            if (!supportsPredictiveBack || closing || detached || !entered) return
            val value = progress.coerceIn(0f, 1f)
            page.animate().cancel()
            page.alpha = 1f - value * 0.1f
            page.scaleX = 1f - value * 0.04f
            page.scaleY = 1f - value * 0.04f
        }

        private fun resetBackProgress() {
            if (closing || detached || !entered) return
            page.animate().alpha(1f).scaleX(1f).scaleY(1f)
                    .setDuration(180L).setInterpolator(enterInterpolator).start()
        }

        private fun animateIn() {
            entered = true
            cornerRadius = 28f * density
            page.outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, cornerRadius)
                }
            }
            page.clipToOutline = true
            cornerAnimator = ValueAnimator.ofFloat(cornerRadius, 0f).apply {
                duration = 340L
                interpolator = enterInterpolator
                addUpdateListener {
                    cornerRadius = it.animatedValue as Float
                    page.invalidateOutline()
                }
                start()
            }
            page.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(340L)
                    .setInterpolator(enterInterpolator)
                    .withEndAction { page.clipToOutline = false }
                    .start()
        }

        fun abortShow() {
            if (detached) return
            closing = true
            detach()
        }

        fun close() {
            if (closing || detached || state.restarting) return
            closing = true
            XLog.i(TAG, "设置页关闭")
            cornerAnimator?.cancel()
            page.animate().cancel()
            if (page.parent == null) {
                detach()
                return
            }
            page.animate()
                    .alpha(0f)
                    .scaleX(0.96f)
                    .scaleY(0.96f)
                    .setDuration(200L)
                    .setInterpolator(exitInterpolator)
                    .withEndAction { detach() }
                    .start()
        }

        private fun detach() {
            if (detached) return
            detached = true
            stopObserving?.invoke()
            stopObserving = null
            rootBackHandler.remove()
            cornerAnimator?.cancel()
            cornerAnimator = null
            page.outlineProvider = null
            page.clipToOutline = false
            page.tag = null
            XActivity.clearOverlayBackTarget(activity)
            mount.detach()
            if (current === this) {
                current = null
            }
            SettingsEntryInjector.resumeEntry(activity)
            com.x.diagnostics.AdaptationCheck.retryPending()
            XLog.i(TAG, "设置页已关闭")
        }
    }
}
