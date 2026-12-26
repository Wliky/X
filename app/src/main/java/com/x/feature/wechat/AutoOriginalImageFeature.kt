package com.x.feature.wechat

import android.app.Activity
import android.content.Intent
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.view.View
import com.x.config.ConfigSource
import com.x.config.XConfig
import com.x.config.XSettings
import com.x.core.Reflect
import com.x.core.XLog
import com.x.diagnostics.FeatureCapability
import com.x.diagnostics.XDiagnostics
import com.x.feature.Feature
import com.x.feature.FeatureContext
import com.x.feature.FeatureRegistry
import com.x.feature.FeatureSpec
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.WeakHashMap

private const val TAG = "X/AutoOriginal"

/** 自动原图：发图自动勾选原图，查看大图自动点「查看原图」。 */
class AutoOriginalImageFeature : Feature {

    /** 功能元数据。 */
    override val spec: FeatureSpec = FeatureRegistry.find("auto_original_image")!!

    private val main = Handler(Looper.getMainLooper())

    /** 已经处理过大图页，避免同一张图反复点击。 */
    private val handled = Collections.newSetFromMap(WeakHashMap<Activity, Boolean>())

    /** 待执行的大图点击任务。 */
    private val pending = WeakHashMap<Activity, Runnable>()

    /** 已经挂过的翻页回调。 */
    private val hookedPages = Collections.newSetFromMap(WeakHashMap<Method, Boolean>())

    /** 安装发送页、选图入口与原图查看钩子。 */
    override fun install(context: FeatureContext) {
        val sendPages = listOfNotNull(
                context.target("gallery_send_page"),
                context.target("gallery_send_page_alt")
        )
        if (sendPages.isNotEmpty()) hookSendPages(context, sendPages)
        val galleryEntry = context.target("chat_gallery_send")
        if (galleryEntry != null) hookGalleryEntry(context, galleryEntry)
        hookGallery(context)
        val galleryResume = context.target("chat_gallery_resume") != null
        if (sendPages.isEmpty() && galleryEntry == null && !galleryResume) {
            FeatureCapability.runtimeFailure(spec.id, "自动原图锚点未命中", required = true)
        } else {
            FeatureCapability.clearRuntime(spec.id, "自动原图")
        }
        XLog.d(TAG, "自动原图已接管：发送页=${sendPages.size}，" +
                "选图入口=${galleryEntry != null}，" +
                "大图页=$galleryResume")
    }

    /** 发送页：按会话来源给 Intent 带上「原图」标记。 */
    private fun hookSendPages(context: FeatureContext, methods: List<Method>) {
        val config = context.config
        val diagnostics = context.diagnostics
        val id = spec.id
        for ((index, method) in methods.withIndex()) {
            context.hooks.hook(
                    method,
                    XposedInterface.Hooker { chain ->
                        if (enabled(config, XSettings.KEY_AUTO_ORIGINAL_SEND,
                                        XSettings.DEFAULT_AUTO_ORIGINAL_SEND)) {
                            val activity = chain.thisObject as? Activity
                            if (activity != null && isChatImageSend(activity.intent)) {
                                markRawImage(activity.intent)
                                XDiagnostics.hit(diagnostics, id)
                            }
                        }
                        chain.proceed()
                    },
                    "x.auto_original.send.$index"
            )
        }
    }

    /** 聊天选图入口：按子开关给相册 Intent 带上原图与实况自动勾选标记。 */
    private fun hookGalleryEntry(context: FeatureContext, method: Method) {
        val config = context.config
        val diagnostics = context.diagnostics
        val id = spec.id
        context.hooks.hook(
                method,
                XposedInterface.Hooker { chain ->
                    val intent = chain.args.getOrNull(GALLERY_INTENT_ARG) as? Intent
                    if (intent != null) {
                        var marked = false
                        if (enabled(config, XSettings.KEY_AUTO_ORIGINAL_SEND,
                                        XSettings.DEFAULT_AUTO_ORIGINAL_SEND)) {
                            markRawImage(intent)
                            marked = true
                        }
                        if (enabled(config, XSettings.KEY_AUTO_ORIGINAL_LIVE,
                                        XSettings.DEFAULT_AUTO_ORIGINAL_LIVE)) {
                            intent.putExtra(EXTRA_LIVE_PHOTO_QUERY, true)
                            intent.putExtra(EXTRA_LIVE_PHOTO_AUTO_ENABLE, true)
                            marked = true
                        }
                        if (marked) XDiagnostics.hit(diagnostics, id)
                    }
                    chain.proceed()
                },
                "x.auto_original.gallery"
        )
    }

    /** 写入发送原图标记。 */
    private fun markRawImage(intent: Intent) {
        intent.putExtra(EXTRA_RAW_IMAGE, true)
        intent.putExtra(EXTRA_SEND_RAW_IMAGE, true)
    }

    /** 聊天大图页：进入或翻页后点一次「查看原图」。 */
    private fun hookGallery(context: FeatureContext) {
        val config = context.config
        val diagnostics = context.diagnostics
        val id = spec.id
        val resume = context.target("chat_gallery_resume")
        val destroy = context.target("chat_gallery_destroy")
        if (resume != null) {
            context.hooks.hook(
                    resume,
                    XposedInterface.Hooker { chain ->
                        val result = chain.proceed()
                        val activity = chain.thisObject as? Activity
                        if (activity != null && enabled(config, XSettings.KEY_AUTO_ORIGINAL_VIEW,
                                        XSettings.DEFAULT_AUTO_ORIGINAL_VIEW)) {
                            bindPageCallback(context, activity)
                            schedule(activity, config, diagnostics, id, 0L)
                        }
                        result
                    },
                    "x.auto_original.resume"
            )
        }
        if (destroy != null) {
            context.hooks.hook(
                    destroy,
                    XposedInterface.Hooker { chain ->
                        val activity = chain.thisObject as? Activity
                        if (activity != null) {
                            handled.remove(activity)
                            pending.remove(activity)?.let(main::removeCallbacks)
                        }
                        chain.proceed()
                    },
                    "x.auto_original.destroy"
            )
        }
    }

    /** 翻页后重新点一次，保证翻到的下一张也走原图。 */
    private fun bindPageCallback(context: FeatureContext, activity: Activity) {
        val listener = fieldByType(activity, PAGE_LISTENER) ?: return
        val callback = Reflect.methodOrNull(listener.javaClass, "onPageSelected", Integer.TYPE)
                ?: return
        if (!hookedPages.add(callback)) return
        val config = context.config
        val diagnostics = context.diagnostics
        val id = spec.id
        val host = activity.javaClass
        try {
            context.hooks.hook(
                    callback,
                    XposedInterface.Hooker { chain ->
                        val result = chain.proceed()
                        val owner = fieldByType(chain.thisObject, host.name) as? Activity
                        if (owner != null && enabled(config, XSettings.KEY_AUTO_ORIGINAL_VIEW,
                                        XSettings.DEFAULT_AUTO_ORIGINAL_VIEW)) {
                            handled.remove(owner)
                            schedule(owner, config, diagnostics, id, PAGE_DELAY_MS)
                        }
                        result
                    },
                    "x.auto_original.page"
            )
        } catch (t: Throwable) {
            hookedPages.remove(callback)
            XLog.w(TAG, "翻页回调安装失败：${t.javaClass.simpleName}")
        }
    }

    /** 延迟点击原图按钮，失败按梯度重试。 */
    private fun schedule(
            activity: Activity,
            config: ConfigSource,
            diagnostics: SharedPreferences?,
            id: String,
            delayMs: Long
    ) {
        if (!handled.add(activity)) return
        pending.remove(activity)?.let(main::removeCallbacks)
        val task = object : Runnable {
            private var index = 0

            override fun run() {
                if (activity.isFinishing || activity.isDestroyed ||
                        !enabled(config, XSettings.KEY_AUTO_ORIGINAL_VIEW,
                                XSettings.DEFAULT_AUTO_ORIGINAL_VIEW)) {
                    handled.remove(activity)
                    pending.remove(activity)
                    return
                }
                if (clickOriginal(activity)) {
                    pending.remove(activity)
                    XDiagnostics.hit(diagnostics, id)
                    return
                }
                if (index < RETRY_DELAYS.size) {
                    main.postDelayed(this, RETRY_DELAYS[index++])
                } else {
                    handled.remove(activity)
                    pending.remove(activity)
                }
            }
        }
        pending[activity] = task
        main.postDelayed(task, delayMs)
    }

    /** 按资源名找「查看原图」按钮并点击。 */
    private fun clickOriginal(activity: Activity): Boolean {
        for (name in ORIGINAL_ACTION_IDS) {
            val viewId = activity.resources.getIdentifier(name, "id", activity.packageName)
            if (viewId == 0) continue
            val button = activity.findViewById<View>(viewId) ?: continue
            if (!button.isShown || !button.isEnabled || button.alpha <= 0f) continue
            if (button.width <= 0 || button.height <= 0) continue
            if (!button.hasOnClickListeners()) continue
            button.performClick()
            return true
        }
        return false
    }

    private fun isChatImageSend(intent: Intent?): Boolean {
        if (intent == null) return false
        if (intent.getIntExtra(EXTRA_SOURCE_TYPE, CHAT_SOURCE_TYPE) != CHAT_SOURCE_TYPE) return false
        return !intent.getStringExtra(EXTRA_TARGET_USER).isNullOrBlank()
    }

    private fun enabled(config: ConfigSource, key: String, default: Boolean): Boolean =
            FeatureSwitch.on(config, XConfig.KEY_AUTO_ORIGINAL_IMAGE,
                    XConfig.DEFAULT_AUTO_ORIGINAL_IMAGE) &&
                    config.getBoolean(key, default)

    /** 沿父类链找指定类型的实例字段。 */
    private fun fieldByType(owner: Any?, typeName: String): Any? {
        if (owner == null) return null
        var current: Class<*>? = owner.javaClass
        while (current != null && current != Any::class.java) {
            for (field in current.declaredFields) {
                if (Modifier.isStatic(field.modifiers)) continue
                if (!matchesType(field, typeName)) continue
                try {
                    field.isAccessible = true
                    field.get(owner)?.let { return it }
                } catch (_: Throwable) {
                }
            }
            current = current.superclass
        }
        return null
    }

    private fun matchesType(field: Field, typeName: String): Boolean {
        val type = field.type
        if (type.name == typeName) return true
        if (typeName == PAGE_LISTENER) return type.interfaces.any { it.name == PAGE_LISTENER }
        return false
    }

    companion object {
        private const val PAGE_LISTENER = "androidx.viewpager.widget.ViewPager\$OnPageChangeListener"

        /** 聊天发图的来源标记与目标会话。 */
        private const val EXTRA_SOURCE_TYPE = "query_source_type"
        private const val EXTRA_TARGET_USER = "GalleryUI_ToUser"
        private const val CHAT_SOURCE_TYPE = 3

        /** 发送原图标记，两个版本各认一个。 */
        private const val EXTRA_RAW_IMAGE = "key_send_raw_image"
        private const val EXTRA_SEND_RAW_IMAGE = "send_raw_img"

        /** 选图入口 Intent 参数下标与实况自动勾选标记。 */
        private const val GALLERY_INTENT_ARG = 7
        private const val EXTRA_LIVE_PHOTO_QUERY = "Gallery_LivePhoto_Need_Query"
        private const val EXTRA_LIVE_PHOTO_AUTO_ENABLE = "Gallery_LivePhoto_Auto_Enable"

        /** 图片与原视频的原图按钮资源名。 */
        private val ORIGINAL_ACTION_IDS = listOf("cnb", "p1o")

        private const val PAGE_DELAY_MS = 80L
        private val RETRY_DELAYS = longArrayOf(80L, 160L, 320L, 640L, 1000L)
    }
}
