package com.x.host

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.view.View
import android.view.ViewTreeObserver
import com.x.core.XLog
import com.x.hook.HookManager
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.util.concurrent.CopyOnWriteArrayList

/** 取当前存活的宿主 Activity。 */
object XActivity {

    /** 最近一次 onResume 的宿主 Activity。 */
    @Volatile
    private var resumed: WeakReference<Activity>? = null
    @Volatile private var lifecycleObserved = false

    private class Listener(
            val hooks: HookManager,
            val onCreated: (Activity) -> Unit,
            val onResumed: (Activity) -> Unit
    )
    private val listeners = CopyOnWriteArrayList<Listener>()

    private data class ActivityRecord(
            val activity: WeakReference<Activity>,
            val taskId: Int,
            var started: Boolean = false,
            var focusObserver: ViewTreeObserver? = null,
            var focusListener: ViewTreeObserver.OnWindowFocusChangeListener? = null
    )

    private val activities = ArrayList<ActivityRecord>()
    @Volatile private var backOwner: WeakReference<Activity>? = null
    @Volatile private var onFocusedActivityChanged: ((Activity?) -> Unit)? = null

    /**
     * 宿主第一个页面进入前台的时刻（[SystemClock.elapsedRealtime]），0 表示还没出现。
     *
     * <p>它是「钩子是不是装晚了」的判据：钩子装完晚于这个时刻，本次会话就赶不上启动期调用。</p>
     */
    @Volatile
    var firstResumeAt = 0L
        private set

    /** 已注册生命周期回调的 Application。 */
    @Volatile
    private var attached: Application? = null

    /**
     * 注册 Activity 生命周期回调。
     *
     * <p>目标解析发生在功能装好之前，那时还没有 onResume 钩子，反射也取不到前台页面；
     * 没有这层回调，解析阶段就没有可用页面可以挂进度窗。</p>
     *
     * @param onPaused 页面暂停回调，用于判断闪屏页是否离场
     */
    fun attach(application: Application, onPaused: ((Activity) -> Unit)? = null) {
        if (attached === application) return
        try {
            application.registerActivityLifecycleCallbacks(
                    object : Application.ActivityLifecycleCallbacks {
                        override fun onActivityCreated(activity: Activity, state: Bundle?) {
                            record(activity)
                            notifyListeners(activity, created = true)
                        }

                        override fun onActivityStarted(activity: Activity) {
                            val record = record(activity)
                            record.started = true
                            observeFocus(record)
                            notifyBackTarget()
                        }

                        override fun onActivityResumed(activity: Activity) = noteResumed(activity)

                        override fun onActivityPaused(activity: Activity) {
                            notePaused(activity)
                            onPaused?.invoke(activity)
                            notifyBackTarget()
                        }

                        override fun onActivityStopped(activity: Activity) {
                            findRecord(activity)?.let {
                                it.started = false
                                removeFocusObserver(it)
                            }
                            notifyBackTarget()
                        }

                        override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit

                        override fun onActivityDestroyed(activity: Activity) {
                            noteDestroyed(activity)
                        }
                    }
            )
            attached = application
            XLog.d("X/Activity", "已注册 Activity 生命周期回调")
        } catch (t: Throwable) {
            XLog.w("X/Activity", "注册 Activity 生命周期回调失败：${t.message}")
        }
    }

    /** 记录恢复前台的页面并通知订阅者。 */
    fun noteResumed(activity: Activity?) {
        if (activity == null) return
        lifecycleObserved = true
        val prior = resumed?.get()
        val changed = prior == null || prior.javaClass != activity.javaClass
        resumed = WeakReference(activity)
        if (firstResumeAt == 0L) {
            firstResumeAt = SystemClock.elapsedRealtime()
            // firstResumeAt 是开机以来的时刻，直接当耗时打会得出几天的数字；这里换成进程内耗时。
            val cost = firstResumeAt - Process.getStartElapsedRealtime()
            XLog.i("X/Activity", "宿主首帧页面出现，进程已运行 ${cost}ms")
        }
        if (changed) {
            XLog.i("X/Activity", "前台 Activity 已记录：${activity.javaClass.name}")
        }
        val record = record(activity)
        record.started = true
        observeFocus(record)
        notifyBackTarget()
        notifyListeners(activity, created = false)
    }

    /** 清除已暂停页面的前台身份。 */
    fun notePaused(activity: Activity) {
        lifecycleObserved = true
        if (resumed?.get() === activity) resumed = null
    }

    /** 移除已销毁页面及其焦点监听。 */
    fun noteDestroyed(activity: Activity) {
        notePaused(activity)
        removeRecord(activity)
        notifyBackTarget()
    }

    /** 订阅共享生命周期，安装回滚时移除。 */
    fun observe(
            hooks: HookManager,
            onCreated: (Activity) -> Unit = {},
            onResumed: (Activity) -> Unit = {}
    ) {
        if (attached == null) {
            hooks.shared("host.activity") { shared ->
                for (name in listOf("onCreate", "onResume", "onPause", "onDestroy")) {
                    val params = if (name == "onCreate") arrayOf(Bundle::class.java) else emptyArray()
                    val method = Activity::class.java.getDeclaredMethod(name, *params)
                    shared.hook(method, XposedInterface.Hooker { chain ->
                        val result = chain.proceed()
                        val activity = chain.thisObject as? Activity
                        if (activity != null && attached == null) {
                            when (name) {
                                "onCreate" -> notifyListeners(activity, created = true)
                                "onResume" -> noteResumed(activity)
                                "onPause" -> {
                                    notePaused(activity)
                                    com.x.diagnostics.AdaptationCheck.notePaused(activity)
                                }
                                "onDestroy" -> noteDestroyed(activity)
                            }
                        }
                        result
                    }, "x.activity.$name")
                }
            }
        }
        val listener = Listener(hooks, onCreated, onResumed)
        listeners.add(listener)
        hooks.onRollback { listeners.remove(listener) }
    }

    private fun notifyListeners(activity: Activity, created: Boolean) {
        for (listener in listeners) {
            if (!listener.hooks.isActive) continue
            try {
                if (created) listener.onCreated(activity) else listener.onResumed(activity)
            } catch (error: Throwable) {
                XLog.e("X/Activity", "生命周期回调失败", error)
            }
        }
    }

    fun setOverlayBackTarget(owner: Activity, onFocusedActivityChanged: (Activity?) -> Unit) {
        clearOverlayBackTarget()
        backOwner = WeakReference(owner)
        this.onFocusedActivityChanged = onFocusedActivityChanged
        synchronized(activities) { activities.toList().forEach(::observeFocus) }
        notifyBackTarget()
    }

    fun clearOverlayBackTarget(owner: Activity? = null) {
        if (owner != null && backOwner?.get() !== owner) return
        backOwner = null
        onFocusedActivityChanged = null
        synchronized(activities) { activities.forEach(::removeFocusObserver) }
    }

    fun canRouteBackFrom(activity: Activity): Boolean {
        val owner = backOwner?.get() ?: return false
        if (!alive(owner) || !visible(owner) || findRecord(owner)?.started != true) return false
        if (activity === owner) return true
        return activity.taskId == owner.taskId && activity.hasWindowFocus() && visible(activity) &&
                findRecord(activity)?.started == true
    }

    private fun visible(activity: Activity): Boolean {
        val decor = activity.window?.decorView ?: return false
        return alive(activity) && decor.isAttachedToWindow && decor.visibility == View.VISIBLE && decor.isShown
    }

    private fun record(activity: Activity): ActivityRecord = synchronized(activities) {
        activities.firstOrNull { it.activity.get() === activity } ?: ActivityRecord(
                WeakReference(activity), activity.taskId
        ).also(activities::add)
    }

    private fun findRecord(activity: Activity): ActivityRecord? = synchronized(activities) {
        activities.firstOrNull { it.activity.get() === activity }
    }

    private fun removeRecord(activity: Activity) = synchronized(activities) {
        activities.firstOrNull { it.activity.get() === activity }?.let {
            removeFocusObserver(it)
            activities.remove(it)
        }
    }

    private fun observeFocus(record: ActivityRecord) {
        val owner = backOwner?.get() ?: return
        if (record.taskId != owner.taskId) {
            removeFocusObserver(record)
            return
        }
        if (record.focusListener != null) return
        val activity = record.activity.get() ?: return
        val observer = activity.window?.decorView?.viewTreeObserver ?: return
        val listener = ViewTreeObserver.OnWindowFocusChangeListener { notifyBackTarget() }
        observer.addOnWindowFocusChangeListener(listener)
        record.focusObserver = observer
        record.focusListener = listener
    }

    private fun removeFocusObserver(record: ActivityRecord) {
        val observer = record.focusObserver
        val listener = record.focusListener
        if (observer?.isAlive == true && listener != null) observer.removeOnWindowFocusChangeListener(listener)
        record.focusObserver = null
        record.focusListener = null
    }

    private fun notifyBackTarget() {
        val owner = backOwner?.get() ?: return
        val focused = synchronized(activities) {
            activities.firstOrNull { record ->
                val activity = record.activity.get()
                record.started && activity != null && record.taskId == owner.taskId &&
                        activity.hasWindowFocus() && visible(activity)
            }?.activity?.get()
        }
        onFocusedActivityChanged?.invoke(focused ?: owner)
    }

    /** 当前前台 Activity，取不到返回 null。 */
    fun current(): Activity? {
        val tracked = resumed?.get()
        if (alive(tracked)) return tracked
        if (lifecycleObserved) return null
        return fromActivityThread()
    }

    /**
     * 已暂停但未销毁的页面，供后台收消息时发起会话内动作。
     *
     * <p>微信退到后台后 [current] 会返回 null，但页面通常还在，`startActivity` 仍可调用；
     * Android 10 起后台启动 Activity 可能被系统拦截，调用方要自己记日志分辨。</p>
     */
    fun anyAlive(): Activity? {
        synchronized(activities) {
            activities.asReversed().forEach { record ->
                val activity = record.activity.get()
                if (alive(activity)) return activity!!
            }
        }
        return fromActivityThread()
    }

    private fun alive(activity: Activity?): Boolean =
            activity != null && !activity.isFinishing && !activity.isDestroyed

    private fun fromActivityThread(): Activity? = try {
        val activityThreadClass = Class.forName("android.app.ActivityThread")
        val thread = activityThreadClass.getMethod("currentActivityThread").invoke(null)
        if (thread == null) {
            null
        } else {
            val activities = activityThreadClass.getMethod("getActivities").invoke(thread)
            if (activities !is Map<*, *>) {
                null
            } else {
                for (record in activities.values) {
                    val value = readField(record, "activity")
                    if (value !is Activity || !alive(value)) continue
                    if (readField(record, "paused") == false || readField(value, "mResumed") == true) return value
                }
                null
            }
        }
    } catch (_: Throwable) {
        null
    }

    private fun readField(target: Any?, name: String): Any? {
        if (target == null) return null
        return try {
            val field: Field = target.javaClass.getDeclaredField(name)
            field.isAccessible = true
            field.get(target)
        } catch (_: Throwable) {
            null
        }
    }
}
