package com.x.host

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import com.x.core.XLog
import com.x.diagnostics.FeatureCapability
import com.x.hook.HookManager
import com.x.ui.ModuleIconDrawable
import com.x.ui.SettingsOverlay
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.util.Locale

/** 宿主设置页右上角入口。 */
object SettingsEntryInjector {

    private const val TAG = "X-SettingsEntry"
    private const val BUTTON_TAG = "x_settings_entry_button"

    /** 微信设置页类。 */
    val WECHAT_SETTINGS_UI = arrayOf(
            "com.tencent.mm.plugin.setting.ui.setting_new.MainSettingsUI",
            "com.tencent.mm.plugin.setting.ui.setting.SettingsUI"
    )

    /**
     * QQ 设置相关页面类。
     *
     * `GeneralSettingActivity` 在 9.3.80 上其实是「通用」子页，和设置主页共用一个类族，
     * 只能靠页面标题区分，见 [isSettingsPage]。
     */
    val QQ_SETTINGS_UI = arrayOf(
            "com.tencent.mobileqq.activity.GeneralSettingActivity",
            "com.tencent.mobileqq.activity.QQSettingMeActivity"
    )

    /**
     * QQ 9.3.80 起设置页由 Fragment 承载，页面挂在公共容器 Activity 里。
     *
     * `MainSettingFragment` 是「设置」主页，`GeneralSettingFragment` 是它下面的「通用」子页。
     */
    val QQ_SETTINGS_FRAGMENTS = arrayOf(
            "com.tencent.mobileqq.setting.main.MainSettingFragment"
    )

    private val settingsScope = SettingsEntryScope<Activity>()

    /** 微信主界面：它在 `super.dispatchKeyEvent` 之前处理返回键，需要单独接管。 */
    const val WECHAT_LAUNCHER = "com.tencent.mm.ui.LauncherUI"

    @Volatile
    private var settingsUiClasses: Array<String> = WECHAT_SETTINGS_UI

    @Volatile
    private var settingsFragmentClasses: Array<String> = emptyArray()

    @Volatile
    private var discoverySuffix: String = "SettingsUI"

    /** 自动探测命中的设置页类名，供 [isSettingsUi] 判定。 */
    @Volatile
    private var discoveredSettingsUi: String? = null

    /** 模块页盖在设置页上时暂停入口，避免图标叠在新页面右上角。 */
    @Volatile
    private var suspended: java.lang.ref.WeakReference<Activity>? = null

    /** 已注册布局监听的 decor，避免反复挂载时重复注册。 */
    private class LayoutWatch(val owner: HookManager, val listener: View.OnLayoutChangeListener)
    private val watchedDecors = java.util.WeakHashMap<ViewGroup, LayoutWatch>()

    /** 已经挂过入口钩子的钩子管理器，同一代重复调用直接跳过。 */
    @Volatile
    private var installedFor: HookManager? = null

    /**
     * 安装入口与返回键接管。
     *
     * [settingsClasses] 为宿主的设置页类名，[suffix] 为自动探测后缀；
     * [launcherClass] 是需要额外接管返回键的主界面类，宿主没有这类页面时传 null；
     * [settingsFragments] 为用 Fragment 承载设置页的类名，非空时装 Fragment 生命周期钩子；
     * [featureId] 用于记录宿主接口缺失的运行期原因，为 null 时只记日志。
     */
    fun install(
            hooks: HookManager,
            loader: ClassLoader,
            apkPath: String?,
            settingsClasses: Array<String> = WECHAT_SETTINGS_UI,
            suffix: String = "SettingsUI",
            launcherClass: String? = WECHAT_LAUNCHER,
            settingsFragments: Array<String> = emptyArray(),
            featureId: String? = null
    ) {
        if (installedFor === hooks) {
            XLog.i(TAG, "设置页入口已在当前钩子上，跳过重复安装")
            return
        }
        installedFor = hooks
        settingsScope.clear()
        hooks.onRollback {
            if (installedFor === hooks) {
                installedFor = null
                settingsScope.clear()
            }
            Handler(Looper.getMainLooper()).post {
                synchronized(watchedDecors) {
                    val iterator = watchedDecors.entries.iterator()
                    while (iterator.hasNext()) {
                        val (decor, watch) = iterator.next()
                        if (watch.owner !== hooks) continue
                        decor.removeOnLayoutChangeListener(watch.listener)
                        decor.findViewWithTag<View>(BUTTON_TAG)?.let(decor::removeView)
                        iterator.remove()
                    }
                }
            }
        }
        settingsUiClasses = settingsClasses
        settingsFragmentClasses = settingsFragments
        discoverySuffix = suffix
        XLog.i(
                TAG,
                "入口图标: 内置矢量图标（与加号菜单同款）模块=${apkPath?.substringAfterLast('/') ?: "-"}"
        )
        val settingsUi = loadSettingsUi(loader)
        if (featureId != null) {
            if (settingsUi == null) {
                XLog.w(TAG, "设置页类未找到，入口不可用")
                FeatureCapability.runtimeFailure(featureId, "设置页类未找到", required = true)
            } else {
                FeatureCapability.clearRuntime(featureId, "设置页类")
            }
        }
        XLog.i(TAG, "设置页类：${settingsUi?.name ?: "自动探测"}")

        val sync: (Activity) -> Unit = { activity ->
            if (isSettingsUi(activity.javaClass)) {
                activity.window?.decorView?.post {
                    if (hooks.isActive && installedFor === hooks) syncEntry(activity)
                }
            }
        }
        XActivity.observe(hooks, onCreated = sync, onResumed = sync)

        installBackKeyHook(hooks)
        if (launcherClass != null) installLauncherBackKeyHook(hooks, loader, launcherClass, featureId)
        if (settingsFragments.isNotEmpty()) installFragmentHooks(hooks, loader, featureId)
        // 安装晚于页面打开时，onCreate/onResume 都已经过去，不补一次就要等用户退出再进来。
        val current = XActivity.current()
        if (current != null) {
            Handler(Looper.getMainLooper()).post {
                if (hooks.isActive && installedFor === hooks && isSettingsUi(current.javaClass)) {
                    syncEntry(current)
                }
            }
        }
    }

    /** Fragment 承载的设置页：进入时挂入口，离开时摘掉，避免入口留在同容器的其他页面上。 */
    private fun installFragmentHooks(hooks: HookManager, loader: ClassLoader, featureId: String?) {
        val fragment = try {
            Class.forName("androidx.fragment.app.Fragment", false, loader)
        } catch (t: Throwable) {
            XLog.w(TAG, "找不到 Fragment 基类：${t.message}")
            if (featureId != null) FeatureCapability.runtimeFailure(featureId, "设置页 Fragment 钩子未安装", required = true)
            return
        }
        val getActivity = try {
            fragment.getMethod("getActivity")
        } catch (t: Throwable) {
            XLog.w(TAG, "找不到 Fragment#getActivity: ${t.message}")
            if (featureId != null) FeatureCapability.runtimeFailure(featureId, "设置页 Fragment 钩子未安装", required = true)
            return
        }
        val isHidden: Method
        val isResumed: Method
        try {
            isHidden = fragment.getMethod("isHidden")
            isResumed = fragment.getMethod("isResumed")
        } catch (t: Throwable) {
            XLog.w(TAG, "找不到 Fragment#isHidden 或 isResumed: ${t.message}")
            if (featureId != null) FeatureCapability.runtimeFailure(featureId, "设置页 Fragment 钩子未安装", required = true)
            return
        }
        fun activityOf(instance: Any): Activity? = getActivity.invoke(instance) as? Activity
        fun resync(activity: Activity) {
            activity.window?.decorView?.post {
                if (hooks.isActive && installedFor === hooks) syncEntry(activity)
            }
        }
        fun leave(instance: Any) {
            val activity = settingsScope.pause(instance) ?: activityOf(instance) ?: return
            detach(activity)
            resync(activity)
        }
        try {
            val onResume = fragment.getDeclaredMethod("onResume")
            hooks.hook(onResume, XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                val self = chain.getThisObject()
                if (self != null && isSettingsFragment(self.javaClass)) {
                    val activity = activityOf(self)
                    if (activity != null && isHidden.invoke(self) != true) {
                        settingsScope.resume(self, activity)
                        resync(activity)
                    }
                }
                result
            }, "x.settings_entry.fragment.resume")

            val onPause = fragment.getDeclaredMethod("onPause")
            hooks.hook(onPause, XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                val self = chain.getThisObject()
                if (self != null && isSettingsFragment(self.javaClass)) leave(self)
                result
            }, "x.settings_entry.fragment.pause")

            val onDestroyView = fragment.getDeclaredMethod("onDestroyView")
            hooks.hook(onDestroyView, XposedInterface.Hooker { chain ->
                val self = chain.getThisObject()
                if (self != null && isSettingsFragment(self.javaClass)) leave(self)
                chain.proceed()
            }, "x.settings_entry.fragment.destroy_view")

            val onHiddenChanged = fragment.getDeclaredMethod("onHiddenChanged", Boolean::class.javaPrimitiveType)
            hooks.hook(onHiddenChanged, XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                val self = chain.getThisObject()
                if (self != null && isSettingsFragment(self.javaClass)) {
                    if (chain.args.firstOrNull() == true) leave(self)
                    else if (isResumed.invoke(self) == true) {
                        val activity = activityOf(self)
                        if (activity != null) {
                            settingsScope.resume(self, activity)
                            resync(activity)
                        }
                    }
                }
                result
            }, "x.settings_entry.fragment.hidden")
            if (featureId != null) FeatureCapability.clearRuntime(featureId, "设置页 Fragment")
        } catch (t: Throwable) {
            XLog.e(TAG, "安装 Fragment 生命周期钩子失败", t)
            if (featureId != null) FeatureCapability.runtimeFailure(featureId, "设置页 Fragment 钩子未安装", required = true)
        }
    }

    private fun installBackKeyHook(hooks: HookManager) {
        try {
            val dispatch = frameworkMethod("dispatchKeyEvent", KeyEvent::class.java)
            hooks.hook(dispatch, XposedInterface.Hooker { chain ->
                val self = chain.getThisObject()
                val event = chain.args.getOrNull(0)
                if (self is Activity && event is KeyEvent &&
                        SettingsOverlay.handleBackKey(self, event)) {
                    true
                } else {
                    chain.proceed()
                }
            }, "x.menu.back")
        } catch (t: Throwable) {
            XLog.e(TAG, "安装返回键钩子失败", t)
        }
    }

    private fun installLauncherBackKeyHook(hooks: HookManager, loader: ClassLoader, className: String, featureId: String?) {
        try {
            val launcher = Class.forName(className, false, loader)
            val dispatch = launcher.getDeclaredMethod("dispatchKeyEvent", KeyEvent::class.java)
            hooks.hook(dispatch, XposedInterface.Hooker { chain ->
                val self = chain.getThisObject()
                val event = chain.args.getOrNull(0)
                if (self is Activity && event is KeyEvent &&
                        SettingsOverlay.handleBackKey(self, event)) {
                    true
                } else {
                    chain.proceed()
                }
            }, "x.menu.back.launcher")
            val onBackPressed = launcher.getDeclaredMethod("onBackPressed")
            hooks.hook(onBackPressed, XposedInterface.Hooker { chain ->
                val self = chain.getThisObject()
                if (self is Activity && SettingsOverlay.handleHostBackPressed(self)) {
                    null
                } else {
                    chain.proceed()
                }
            }, "x.menu.back.launcher.pressed")
            if (featureId != null) FeatureCapability.clearRuntime(featureId, "主界面返回键")
        } catch (t: Throwable) {
            XLog.w(TAG, "安装 LauncherUI 返回键钩子失败：${t.message}")
            if (featureId != null) FeatureCapability.runtimeFailure(featureId, "主界面返回键钩子未安装")
        }
    }

    private fun frameworkMethod(name: String, vararg params: Class<*>): Method =
            Activity::class.java.getDeclaredMethod(name, *params)

    private fun isSettingsUi(candidate: Class<*>): Boolean {
        val classes = settingsUiClasses
        val discovered = discoveredSettingsUi
        var current: Class<*>? = candidate
        while (current != null && current != Any::class.java) {
            if (classes.contains(current.name) || current.name == discovered) return true
            current = current.superclass
        }
        return false
    }

    private fun isSettingsFragment(candidate: Class<*>): Boolean {
        val classes = settingsFragmentClasses
        if (classes.isEmpty()) return false
        var current: Class<*>? = candidate
        while (current != null && current != Any::class.java) {
            if (classes.contains(current.name)) return true
            current = current.superclass
        }
        return false
    }

    /** 摘掉入口，供页面离开时复用。 */
    private fun detach(activity: Activity?) {
        val decor = activity?.window?.decorView as? ViewGroup ?: return
        val button = decor.findViewWithTag<View>(BUTTON_TAG) ?: return
        decor.removeView(button)
        XLog.i(TAG, "入口已移除：${activity.javaClass.name}")
    }

    private fun loadSettingsUi(loader: ClassLoader): Class<*>? {
        for (name in settingsUiClasses) {
            try {
                return Class.forName(name, false, loader).also { discoveredSettingsUi = it.name }
            } catch (_: Throwable) {
            }
        }
        val discovered = discoverSettingsUi(loader) ?: return null
        discoveredSettingsUi = discovered.name
        return discovered
    }

    @Suppress("DEPRECATION")
    private fun discoverSettingsUi(loader: ClassLoader): Class<*>? {
        val context = currentApplication() ?: return null
        val discovered = ArrayList<String>()
        try {
            val info = context.packageManager.getPackageInfo(
                    context.packageName, PackageManager.GET_ACTIVITIES
            )
            info.activities?.forEach { activity ->
                val name = activity?.name
                if (name != null && isSettingsLike(name)) discovered.add(name)
            }
        } catch (t: Throwable) {
            XLog.w(TAG, "扫描包内 Activity 失败：${t.message}")
        }
        discovered.sortBy { it.length }
        for (name in discovered) {
            try {
                return Class.forName(name, false, loader)
            } catch (_: Throwable) {
            }
        }
        return null
    }

    private fun isSettingsLike(name: String): Boolean {
        val suffix = discoverySuffix
        if (suffix.isEmpty() || !name.endsWith(suffix)) return false
        val lower = name.lowercase(Locale.ROOT)
        return !lower.contains("qrcode") && !lower.contains("about") &&
                !lower.contains("debug") && !lower.contains("search")
    }

    private fun currentApplication(): Context? = try {
        val method = Class.forName("android.app.ActivityThread")
                .getDeclaredMethod("currentApplication")
        method.isAccessible = true
        method.invoke(null) as? Context
    } catch (_: Throwable) {
        null
    }

    /** 模块页盖上来时摘掉入口，返回设置页后由布局变化重新挂上。 */
    fun suspendEntry(activity: Activity) {
        suspended = java.lang.ref.WeakReference(activity)
        detach(activity)
    }

    /** 模块页关闭后按当前页面状态重挂入口。 */
    fun resumeEntry(activity: Activity) {
        if (suspended?.get() === activity) suspended = null
        syncEntry(activity)
    }

    /** 按当前页面决定挂载或摘掉入口：设置主页才显示，「通用」这类子页不显示。 */
    private fun syncEntry(activity: Activity) {
        if (installedFor?.isActive != true || activity.isFinishing || activity.isDestroyed) return
        try {
            val decor = activity.window?.decorView as? ViewGroup ?: return
            if (!isSettingsUi(activity.javaClass) && !settingsScope.contains(activity)) {
                detach(activity)
                unwatchLayout(decor)
                return
            }
            // 标题可能比 Fragment 晚渲染，先盯住布局，等标题出来再复核。
            watchLayout(activity, decor, dp(activity, 44))
            if (suspended?.get() === activity) {
                detach(activity)
                return
            }
            if (!isSettingsPage(activity, decor)) {
                detach(activity)
                return
            }
            attachButton(activity)
        } catch (t: Throwable) {
            XLog.e(TAG, "同步设置页入口失败", t)
        }
    }

    /** 设置页身份与当前标题共同限定入口。 */
    private fun isSettingsPage(activity: Activity, decor: ViewGroup): Boolean {
        val text = titleBarText(activity, decor)?.text?.toString()?.trim().orEmpty()
        return SettingsEntryPage.allows(isSettingsUi(activity.javaClass), settingsScope.contains(activity),
                settingsFragmentClasses.isNotEmpty(), text)
    }

    private fun attachButton(activity: Activity): Boolean {
        val decor = activity.window?.decorView as? ViewGroup ?: return false
        val existing = decor.findViewWithTag<View>(BUTTON_TAG)
        if (existing != null) {
            refreshEntryColor(activity, decor, existing)
            return false
        }
        // 触摸区固定 44dp，看得见的图标按标题文字大小缩放，两者分开互不影响。
        val touch = dp(activity, 44)
        val button = createButton(activity, decor, touch)
        val top = topMarginInDecor(activity, decor, touch)
        val params = FrameLayout.LayoutParams(touch, touch).apply {
            gravity = Gravity.TOP or Gravity.END
            rightMargin = dp(activity, 16)
            topMargin = top
        }
        decor.addView(button, params)
        XLog.i(
                TAG,
                "入口已就位: ${activity.javaClass.name} top=$top 尺寸=$touch " +
                        "标题色=#${Integer.toHexString(titleTextColor(activity, decor).defaultColor)}"
        )
        watchLayout(activity, decor, touch)
        return true
    }

    /** 每个 decor 只注册一次布局监听：标题变化时摘挂入口，位置变化时跟上标题栏。 */
    private fun watchLayout(activity: Activity, decor: ViewGroup, touch: Int) {
        val owner = installedFor?.takeIf { it.isActive } ?: return
        val weakActivity = java.lang.ref.WeakReference(activity)
        val listener = View.OnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
            if (!owner.isActive || installedFor !== owner) return@OnLayoutChangeListener
            val activity = weakActivity.get() ?: return@OnLayoutChangeListener
            val decor = view as? ViewGroup ?: return@OnLayoutChangeListener
            syncEntry(activity)
            val button = decor.findViewWithTag<View>(BUTTON_TAG) ?: return@OnLayoutChangeListener
            val layout = button.layoutParams as? FrameLayout.LayoutParams
            if (layout != null) {
                val top = topMarginInDecor(activity, decor, touch)
                if (layout.topMargin != top) {
                    layout.topMargin = top
                    button.layoutParams = layout
                }
            }
            refreshEntryColor(activity, decor, button)
        }
        synchronized(watchedDecors) {
            val previous = watchedDecors[decor]
            if (previous?.owner === owner) return
            if (previous != null) decor.removeOnLayoutChangeListener(previous.listener)
            watchedDecors[decor] = LayoutWatch(owner, listener)
        }
        decor.addOnLayoutChangeListener(listener)
    }

    private fun unwatchLayout(decor: ViewGroup) {
        val watch = synchronized(watchedDecors) { watchedDecors.remove(decor) } ?: return
        decor.removeOnLayoutChangeListener(watch.listener)
    }

    /** 生成右上角入口按钮：图标与加号菜单同款，尺寸对齐标题文字。 */
    private fun createButton(activity: Activity, decor: ViewGroup, touch: Int): View {
        val button = EntryIconView(activity).also { view ->
            view.onRefresh = { refreshEntryColor(activity, decor, view) }
        }
        val icon = iconSize(activity, decor)
        val padding = ((touch - icon) / 2).coerceAtLeast(0)
        button.setPadding(padding, padding, padding, padding)
        // 宿主内容带高程，入口要压在最上层。
        button.elevation = dp(activity, 12).toFloat()
        button.tag = BUTTON_TAG
        applyRipple(activity, decor, button)
        button.setOnClickListener { SettingsOverlay.show(activity) }
        refreshEntryColor(activity, decor, button)
        return button
    }

    /** 入口图标边长：跟设置页标题文字同高，深浅色下都跟着标题走。 */
    private fun iconSize(activity: Activity, decor: ViewGroup): Int {
        val title = titleBarText(activity, decor) ?: findTitleText(findActionBar(activity, decor))
        val textSize = title?.textSize?.takeIf { it > 0f } ?: dp(activity, 18).toFloat()
        return (textSize * 1.1f).toInt().coerceAtLeast(dp(activity, 16))
    }

    /** 按标题栏文字色刷新入口颜色。 */
    private fun refreshEntryColor(activity: Activity, decor: ViewGroup, button: View) {
        val color = titleTextColor(activity, decor).defaultColor
        when (button) {
            is EntryIconView -> button.setIconColor(color)
            is TextView -> button.setTextColor(color)
        }
    }

    private fun titleTextColor(activity: Activity, decor: ViewGroup): ColorStateList {
        val sample = titleBarText(activity, decor) ?: findTitleText(findActionBar(activity, decor))
        if (sample != null) return ColorStateList.valueOf(sample.currentTextColor)
        val themed = themeColorStateList(activity, android.R.attr.textColorPrimary)
        if (themed != null) return themed
        return ColorStateList.valueOf(if (isNight(activity)) 0xFFE6E6E6.toInt() else 0xFF111111.toInt())
    }

    /**
     * 标题栏里字号最大的文字。
     *
     * 设置页可能挂在公共容器 Activity 里，容器主题色和页面实际配色不一致，
     * 所以按屏幕位置取页面自己标题栏的文字，而不是读 Activity 标题或主题属性。
     */
    private fun titleBarText(activity: Activity, decor: ViewGroup): TextView? {
        val all = ArrayList<TextView>(16)
        collectTextViews(decor, all)
        val decorLoc = IntArray(2)
        decor.getLocationInWindow(decorLoc)
        val barTop = decorLoc[1]
        val barBottom = barTop + statusBarHeight(activity) + dp(activity, 56)
        var best: TextView? = null
        for (view in all) {
            if (!view.isShown || view.text.isEmpty()) continue
            if (view.width <= 0 || view.height <= 0) continue
            val loc = IntArray(2)
            view.getLocationInWindow(loc)
            val centerY = loc[1] + view.height / 2
            if (centerY < barTop || centerY > barBottom) continue
            val current = best
            if (current == null || view.textSize > current.textSize) best = view
        }
        return best
    }

    private fun collectTextViews(group: ViewGroup, out: MutableList<TextView>) {
        for (index in 0 until group.childCount) {
            val child = group.getChildAt(index)
            if (child is TextView) {
                out.add(child)
            } else if (child is ViewGroup) {
                collectTextViews(child, out)
            }
        }
    }

    private fun findTitleText(group: View?): TextView? {
        if (group !is ViewGroup) return null
        for (index in 0 until group.childCount) {
            val child = group.getChildAt(index)
            if (child is TextView && !child.text.isNullOrEmpty()) return child
            val nested = findTitleText(child)
            if (nested != null) return nested
        }
        return null
    }

    /** 自绘圆形水波纹：宿主主题里的点按背景在 QQ 上是黄色方块，跟图标和背景都不搭。 */
    private fun applyRipple(activity: Activity, decor: ViewGroup, button: View) {
        val color = titleTextColor(activity, decor).defaultColor
        val pressed = (color and 0x00FFFFFF) or 0x33000000
        val mask = GradientDrawable().apply { shape = GradientDrawable.OVAL }
        button.background = RippleDrawable(ColorStateList.valueOf(pressed), null, mask)
    }

    private fun themeColorStateList(activity: Activity, attribute: Int): ColorStateList? {
        val value = TypedValue()
        if (!activity.theme.resolveAttribute(attribute, value, true)) return null
        if (value.type >= TypedValue.TYPE_FIRST_COLOR_INT &&
                value.type <= TypedValue.TYPE_LAST_COLOR_INT) {
            return ColorStateList.valueOf(value.data)
        }
        if (value.resourceId == 0) return null
        return try {
            activity.resources.getColorStateList(value.resourceId, activity.theme)
        } catch (_: Throwable) {
            null
        }
    }

    private fun isNight(activity: Activity): Boolean =
            activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
                    Configuration.UI_MODE_NIGHT_YES

    private fun topMarginInDecor(activity: Activity, decor: ViewGroup, size: Int): Int {
        val actionBar = findActionBar(activity, decor)
        if (actionBar != null && actionBar.height > 0) {
            val barLoc = IntArray(2)
            val decorLoc = IntArray(2)
            actionBar.getLocationInWindow(barLoc)
            decor.getLocationInWindow(decorLoc)
            val centerY = barLoc[1] - decorLoc[1] + actionBar.height / 2
            return (centerY - size / 2).coerceAtLeast(0)
        }
        return statusBarHeight(activity) + dp(activity, 48) / 2 - size / 2
    }

    private fun findActionBar(activity: Activity, decor: ViewGroup): View? {
        val id = activity.resources.getIdentifier("action_bar", "id", activity.packageName)
        if (id != 0) {
            val view = decor.findViewById<View>(id)
            if (view != null) return view
        }
        val containerId = activity.resources.getIdentifier(
                "action_bar_container", "id", activity.packageName
        )
        return if (containerId == 0) null else decor.findViewById(containerId)
    }

    @SuppressLint("InternalInsetResource")
    private fun statusBarHeight(activity: Activity): Int {
        val id = activity.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id == 0) 0 else activity.resources.getDimensionPixelSize(id)
    }

    private fun dp(activity: Activity, value: Int): Int = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), activity.resources.displayMetrics
    ).toInt()

    /** 深浅色切换时重取入口图标颜色。 */
    private class EntryIconView(context: Activity) : ImageView(context) {
        private val icon = ModuleIconDrawable(context)
        private var lastColor: Int? = null
        var onRefresh: (() -> Unit)? = null

        init {
            scaleType = ScaleType.FIT_CENTER
            setImageDrawable(icon)
        }

        fun setIconColor(color: Int) {
            if (lastColor == color) return
            icon.setIconColor(color)
            lastColor = color
        }

        override fun onConfigurationChanged(newConfig: Configuration?) {
            super.onConfigurationChanged(newConfig)
            lastColor = null
            onRefresh?.invoke()
        }
    }
}
