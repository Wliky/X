package com.x.feature.wechat

import android.app.Activity
import android.content.Context
import android.os.SystemClock
import android.view.ViewGroup
import android.widget.TextView
import com.x.config.ConfigSource
import com.x.config.XConfig
import com.x.config.XSettings
import com.x.core.XLog
import com.x.data.SnsMarkStore
import com.x.data.XDataStore
import com.x.diagnostics.FeatureCapability
import com.x.diagnostics.XDiagnostics
import com.x.feature.Feature
import com.x.feature.FeatureContext
import com.x.feature.FeatureRegistry
import com.x.feature.FeatureSpec
import com.x.host.SelfAccount
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.util.ArrayDeque
import java.util.WeakHashMap

private const val TAG = "X/MomentsBottom"
private const val TAG_ORIGINAL_TEXT = 0x7F0EFF11
private const val TAG_ORIGINAL_TIME = 0x7F0EFF12
private const val TAG_SECONDARY_TEXT = 0x7F0EFF13
private const val PROFILE_RECENT_ITEM_LIMIT = 32

/** 详情页时间随动态新旧变化：当天只有 `HH:mm`，今年补月日，往年补年份。 */
private val DETAIL_TIME_PATTERNS = listOf(
        "HH:mm",
        "M月d日 HH:mm",
        "yyyy年M月d日 HH:mm",
        "M月d日",
        "yyyy年M月d日",
        "yyyy-MM-dd HH:mm",
        "yyyy/MM/dd HH:mm"
)

/** 详情页相对时间的兜底形态。 */
private val DETAIL_RELATIVE = Regex(
        "^\\d+分钟前$|^\\d+小时前$|^\\d+天前$|^刚刚$|^昨天$"
)

/** 详情页改写延后多久执行：绑定方法返回时时间文本还没写进控件。 */
private const val DETAIL_POST_DELAY_MS = 0L

/** 详情页找不到控件时的重试间隔。 */
private const val DETAIL_RETRY_MS = 100L

/** 详情页最多尝试几轮，覆盖绑定较晚的页面。 */
private const val DETAIL_ATTEMPTS = 10

/** 同一页面两次写入的最小间隔，绑定方法会被多次调用。 */
private const val DETAIL_THROTTLE_MS = 500L

/** 写入后守护多少轮：宿主刷新数据时会把这行文本绑回原生形态。 */
private const val DETAIL_GUARD_ROUNDS = 8

/** 守护轮询间隔。 */
private const val DETAIL_GUARD_MS = 400L

/** 朋友圈底部详情：底部时间换成完整时间。 */
class MomentsBottomDetailFeature : Feature {

    /** 功能元数据。 */
    override val spec: FeatureSpec = FeatureRegistry.find("moments_bottom_detail")!!

    /** 个人主页条目缓存，按适配器隔离。 */
    private val profileItems = ThreadLocal.withInitial {
        WeakHashMap<Any, LinkedHashMap<Long, Any>>()
    }

    /** 宿主上下文，用来读当前登录账号。 */
    private var appContext: Context? = null

    /** 详情页最近一次写入时间，按页面节流。 */
    private val detailAt = WeakHashMap<Any, Long>()

    /** 正在尝试写入的页面，同一页面只跑一条重试链。 */
    private val detailBusy = WeakHashMap<Any, Boolean>()

    /** 详情页当前展示的动态，按页面缓存。 */
    private val detailInfo = WeakHashMap<Any, Any>()

    /** 详情页时间控件缓存，避免每次绑定都遍历视图树。 */
    private val detailView = WeakHashMap<Any, WeakReference<TextView>>()

    /** 已写入的文本，用来确认缓存控件仍是那行时间。 */
    private val detailWritten = WeakHashMap<TextView, String>()

    /** 详情页原始时间文本。 */
    private val detailOriginal = WeakHashMap<TextView, String>()

    /** 安装时间线、可见范围与个人主页钩子。 */
    override fun install(context: FeatureContext) {
        val config = context.config
        appContext = context.appContext
        SnsSupport.attach(context.appContext)
        val diagnostics = context.diagnostics
        val id = spec.id
        var installed = 0
        val time = context.target("moments_detail_time")
        if (time != null && SnsSupport.hasSnsFields(time.declaringClass)) {
            val handle = context.hooks.hook(
                    time,
                    XposedInterface.Hooker { chain ->
                        val result = chain.proceed()
                        if (result !is String || !enabled(config)) {
                            result
                        } else {
                            val rendered = render(config, chain.getThisObject(), result)
                            if (rendered != result) XDiagnostics.hit(diagnostics, id)
                            rendered
                        }
                    },
                    "x.moments_detail.time"
            )
            if (handle != null) installed++
        } else if (time != null) {
            XLog.w(TAG, "时间方法不是 SnsInfo 声明类，跳过时间线底部详情")
        }
        val group = context.target("moments_detail_group")
        if (group != null && time != null &&
                group.declaringClass.isAssignableFrom(time.declaringClass)) {
            val handle = context.hooks.hook(
                    group,
                    XposedInterface.Hooker { chain ->
                        val result = chain.proceed()
                        if (enabled(config) &&
                                config.getBoolean(XSettings.KEY_MOMENTS_DETAIL_HIDE_GROUP, false)) {
                            XDiagnostics.hit(diagnostics, id)
                            false
                        } else {
                            result
                        }
                    },
                    "x.moments_detail.group"
            )
            if (handle != null) installed++
        }
        installed += installProfile(context, config, diagnostics, id)
        installed += installDetailPage(context, config, diagnostics, id)
        installed += installBindPage(context, config, diagnostics, id)
        if (installed == 0) {
            FeatureCapability.runtimeFailure(spec.id, "朋友圈详情锚点未命中", required = true)
        } else {
            FeatureCapability.clearRuntime(spec.id, "朋友圈详情")
        }
        XLog.i(TAG, "底部详情接管：数量=$installed 时间=${time != null} group=${group != null}")
    }

    /** 详情页：单条动态的时间由页面自己拼，只能按视图树回写。 */
    private fun installDetailPage(
            context: FeatureContext,
            config: ConfigSource,
            diagnostics: android.content.SharedPreferences?,
            id: String
    ): Int {
        val page = context.target("moments_detail_page") ?: run {
            XLog.w(TAG, "详情页锚点缺失")
            return 0
        }
        val handle = context.hooks.hook(
                page,
                XposedInterface.Hooker { chain ->
                    val result = chain.proceed()
                    try {
                        if (result != null && enabled(config) &&
                                SnsSupport.hasSnsFields(result.javaClass)) {
                            val owner = chain.getThisObject()
                            rememberDetailInfo(owner, result)
                            decorateDetail(config, diagnostics, id, owner, result)
                        }
                    } catch (t: Throwable) {
                        XLog.w(TAG, "改写详情页时间失败：" + t.message)
                    }
                    result
                },
                "x.moments_detail.page"
        )
        if (handle != null) {
            XLog.i(TAG, "详情页锚点：" + page.declaringClass.simpleName + "#" + page.name)
            return 1
        }
        return 0
    }

    /** 详情页绑定方法：宿主在这一步把时间文本写进控件，返回处同帧覆盖。 */
    private fun installBindPage(
            context: FeatureContext,
            config: ConfigSource,
            diagnostics: android.content.SharedPreferences?,
            id: String
    ): Int {
        val binds = context.targetList("moments_detail_bind")
        if (binds.isEmpty()) {
            XLog.w(TAG, "详情页绑定锚点缺失")
            return 0
        }
        var installed = 0
        for (method in binds) {
            val handle = context.hooks.hook(
                    method,
                    XposedInterface.Hooker { chain ->
                        val result = chain.proceed()
                        try {
                            if (enabled(config) && android.os.Looper.myLooper() ==
                                    android.os.Looper.getMainLooper()) {
                                writeBoundDetail(config, diagnostics, id, chain.getThisObject())
                            }
                        } catch (t: Throwable) {
                            XLog.w(TAG, "详情页同步改写失败：" + t.message)
                        }
                        result
                    },
                    "x.moments_detail.bind." + method.name
            )
            if (handle != null) installed++
        }
        XLog.i(TAG, "详情页绑定接管 $installed/${binds.size} 个：" +
                binds.joinToString(",") { it.name })
        return installed
    }

    /** 记录页面当前展示的动态。 */
    private fun rememberDetailInfo(page: Any?, info: Any) {
        val activity = page as? Activity ?: return
        synchronized(detailInfo) { detailInfo[activity] = info }
    }

    /** 绑定方法返回后立刻写入，控件只渲染最终文本。 */
    private fun writeBoundDetail(
            config: ConfigSource,
            diagnostics: android.content.SharedPreferences?,
            id: String,
            page: Any?
    ) {
        val activity = page as? Activity ?: return
        val info = synchronized(detailInfo) { detailInfo[activity] } ?: return
        val createTime = SnsSupport.readLong(info, "field_createTime") ?: return
        val target = locateDetailTime(activity, createTime) ?: return
        val original = originalDetailText(target)
        val rendered = render(config, info, original, detail = true)
        if (rendered.isEmpty() || rendered == target.text?.toString()) return
        applyDetailText(target, rendered)
        XDiagnostics.hit(diagnostics, id)
        endDetail(activity, true)
    }

    private fun decorateDetail(
            config: ConfigSource,
            diagnostics: android.content.SharedPreferences?,
            id: String,
            page: Any?,
            info: Any
    ) {
        val activity = page as? Activity ?: return
        val createTime = SnsSupport.readLong(info, "field_createTime") ?: return
        val root = activity.window?.decorView as? ViewGroup ?: return
        if (!beginDetail(activity)) return
        writeDetail(config, diagnostics, id, activity, root, info, createTime, 0)
    }

    /** 写详情页时间，控件还没绑定就按同一间隔再试。 */
    private fun writeDetail(
            config: ConfigSource,
            diagnostics: android.content.SharedPreferences?,
            id: String,
            activity: Activity,
            root: ViewGroup,
            info: Any,
            createTime: Long,
            attempt: Int
    ) {
        val delay = if (attempt == 0) DETAIL_POST_DELAY_MS else DETAIL_RETRY_MS
        root.postDelayed({
            if (!isDetailBusy(activity)) return@postDelayed
            try {
                if (!enabled(config) || activity.isFinishing) {
                    endDetail(activity, false)
                    return@postDelayed
                }
                val target = locateDetailTime(activity, createTime)
                if (target == null) {
                    if (attempt + 1 < DETAIL_ATTEMPTS) {
                        writeDetail(
                                config,
                                diagnostics,
                                id,
                                activity,
                                root,
                                info,
                                createTime,
                                attempt + 1
                        )
                        return@postDelayed
                    }
                    XLog.i(TAG, "详情页未找到时间控件：" + activity.javaClass.simpleName)
                    endDetail(activity, false)
                    return@postDelayed
                }
                val original = originalDetailText(target)
                val rendered = render(config, info, original, detail = true)
                if (rendered.isEmpty() || rendered == target.text?.toString()) {
                    endDetail(activity, true)
                    return@postDelayed
                }
                applyDetailText(target, rendered)
                XDiagnostics.hit(diagnostics, id)
                XLog.i(TAG, "详情页时间写入：" + original + "：" + rendered)
                guardDetail(config, activity, target, info, 0)
            } catch (t: Throwable) {
                XLog.w(TAG, "详情页时间写入失败：" + t.message)
                endDetail(activity, false)
            }
        }, delay)
    }

    /** 守护已写入的文本：宿主刷新时被绑回原生形态就补写，跑完轮数再放开页面。 */
    private fun guardDetail(
            config: ConfigSource,
            activity: Activity,
            target: TextView,
            info: Any,
            round: Int
    ) {
        target.postDelayed({
            if (!enabled(config) || activity.isFinishing || !target.isAttachedToWindow) {
                endDetail(activity, true)
                return@postDelayed
            }
            val currentInfo = synchronized(detailInfo) { detailInfo[activity] } ?: info
            val rendered = render(config, currentInfo, originalDetailText(target), detail = true)
            if (rendered.isNotEmpty() && target.text?.toString() != rendered) {
                applyDetailText(target, rendered)
                XLog.d(TAG, "详情页时间被宿主覆盖，已补写：轮次 " + round)
            }
            if (round + 1 < DETAIL_GUARD_ROUNDS) {
                guardDetail(config, activity, target, currentInfo, round + 1)
            } else {
                endDetail(activity, true)
            }
        }, DETAIL_GUARD_MS)
    }

    /** 同一页面同一时刻只跑一条重试链，写完 DETAIL_THROTTLE_MS 内不再重复。 */
    private fun beginDetail(page: Any): Boolean = synchronized(detailAt) {
        if (detailBusy.containsKey(page)) return false
        val now = SystemClock.elapsedRealtime()
        val last = detailAt[page] ?: 0L
        if (now - last < DETAIL_THROTTLE_MS) return false
        detailBusy[page] = true
        return true
    }

    /** 该页面是否还有在跑的重试链。 */
    private fun isDetailBusy(page: Any): Boolean = synchronized(detailAt) {
        detailBusy.containsKey(page)
    }

    /** 结束重试链；写入成功才刷新节流时间，没找到控件留给后续绑定再试。 */
    private fun endDetail(page: Any, written: Boolean) = synchronized(detailAt) {
        detailBusy.remove(page)
        if (written) detailAt[page] = SystemClock.elapsedRealtime()
    }

    /** 取详情页时间控件：优先复用缓存，失效才按层序遍历视图树。 */
    private fun locateDetailTime(activity: Activity, createTime: Long): TextView? {
        val seconds = if (createTime > 100_000_000_000L) createTime / 1000L else createTime
        val cached = synchronized(detailView) { detailView[activity]?.get() }
        if (cached != null && cached.isAttachedToWindow) {
            val text = cached.text?.toString()?.trim().orEmpty()
            val written = synchronized(detailWritten) { detailWritten[cached] }
            if (text.isNotEmpty() && text == written) return cached
            if (text.isNotEmpty() && isDetailTime(cached, detailTexts(seconds))) return cached
        }
        val root = activity.window?.decorView as? ViewGroup ?: return null
        val found = findDetailTimeView(root, detailTexts(seconds)) ?: return null
        synchronized(detailView) { detailView[activity] = WeakReference(found) }
        return found
    }

    private fun findDetailTimeView(root: ViewGroup, candidates: List<String>): TextView? {
        val queue = ArrayDeque<ViewGroup>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val group = queue.removeFirst()
            for (index in 0 until group.childCount) {
                val child = group.getChildAt(index) ?: continue
                if (child is TextView && isDetailTime(child, candidates)) return child
                if (child is ViewGroup) queue.add(child)
            }
        }
        return null
    }

    /** 写入时间文本，并记录写入值供缓存校验。 */
    private fun applyDetailText(target: TextView, rendered: String) {
        target.text = rendered
        synchronized(detailWritten) { detailWritten[target] = rendered }
    }

    /** 取详情页当前动态的原始时间文本。 */
    private fun originalDetailText(target: TextView): String {
        val text = target.text?.toString().orEmpty()
        val written = synchronized(detailWritten) { detailWritten[target] }
        return synchronized(detailOriginal) {
            if (text != written) detailOriginal[target] = text
            detailOriginal[target] ?: text
        }
    }

    /** 该动态在详情页可能出现的所有时间文案。 */
    private fun detailTexts(seconds: Long): List<String> =
            DETAIL_TIME_PATTERNS.map { SnsSupport.formatTime(seconds, it) }.filter { it.isNotEmpty() }

    private fun isDetailTime(view: TextView, candidates: List<String>): Boolean {
        val text = view.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return false
        if (candidates.contains(text)) return true
        return DETAIL_RELATIVE.matches(text)
    }

    private fun installProfile(
            context: FeatureContext,
            config: ConfigSource,
            diagnostics: android.content.SharedPreferences?,
            id: String
    ): Int {
        val item = context.target("moments_detail_item")
        val formatter = context.target("moments_detail_formatter")
        if (item == null || formatter == null) {
            XLog.w(TAG, "个人主页锚点缺失：条目=${item != null} formatter=${formatter != null}")
            return 0
        }
        var installed = 0
        val itemHandle = context.hooks.hook(
                item,
                XposedInterface.Hooker { chain ->
                    val result = chain.proceed()
                    try {
                        if (result != null && enabled(config) &&
                                SnsSupport.hasSnsFields(result.javaClass)) {
                            rememberProfileItem(chain.getThisObject(), result)
                        }
                    } catch (_: Throwable) {
                    }
                    result
                },
                "x.moments_detail.profile_item"
        )
        if (itemHandle != null) installed++
        val timeHandle = context.hooks.hook(
                formatter,
                XposedInterface.Hooker { chain ->
                    val result = chain.proceed()
                    try {
                        decorateProfile(
                                config, diagnostics, id, chain.getArgs(), chain.getThisObject())
                    } catch (t: Throwable) {
                        XLog.w(TAG, "改写个人主页时间失败：" + t.message)
                    }
                    result
                },
                "x.moments_detail.profile_time"
        )
        if (timeHandle != null) installed++
        return installed
    }

    private fun rememberProfileItem(adapter: Any?, info: Any) {
        if (adapter == null) return
        val createTime = SnsSupport.readLong(info, "field_createTime") ?: return
        val byAdapter = profileItems.get() ?: return
        val recent = byAdapter.getOrPut(adapter) { LinkedHashMap() }
        recent[createTime] = info
        while (recent.size > PROFILE_RECENT_ITEM_LIMIT) {
            recent.remove(recent.keys.first())
        }
    }

    private fun decorateProfile(
            config: ConfigSource,
            diagnostics: android.content.SharedPreferences?,
            id: String,
            args: List<Any?>,
            adapter: Any?
    ) {
        if (!enabled(config) || args.size < 3) return
        val primary = args[0] as? TextView ?: return
        val secondary = args[1] as? TextView ?: return
        val createTime = (args[2] as? Number)?.toLong() ?: return
        val info = profileItems.get()?.get(adapter)?.get(createTime) ?: return
        val original = originalText(primary, secondary, createTime)
        // 相册页左侧不写状态标记，只把判定结论记下来给详情页沿用。
        val text = render(config, info, original, withMark = false, profile = true)
        secondary.setTag(TAG_SECONDARY_TEXT, secondary.text)
        val apply = Runnable {
            val bound = secondary.getTag(TAG_ORIGINAL_TIME)
            if (bound !is Long || bound != createTime) return@Runnable
            val density = secondary.resources.displayMetrics.density
            val width = secondary.width
            if (width > 0 && width < 120 * density) {
                val saved = secondary.getTag(TAG_SECONDARY_TEXT)
                secondary.text = if (saved is CharSequence) saved else ""
                secondary.contentDescription = null
                return@Runnable
            }
            primary.text = ""
            secondary.text = text
            secondary.contentDescription = text
        }
        secondary.postDelayed(apply, 80)
        XDiagnostics.hit(diagnostics, id)
    }

    private fun originalText(primary: TextView, secondary: TextView, createTime: Long): String {
        val cachedTime = secondary.getTag(TAG_ORIGINAL_TIME)
        val cachedText = secondary.getTag(TAG_ORIGINAL_TEXT)
        if (cachedText is String && cachedTime is Long && cachedTime == createTime) {
            return cachedText
        }
        val description = secondary.contentDescription
        val original = if (description != null && description.isNotEmpty()) {
            description.toString()
        } else {
            primary.text.toString() + secondary.text.toString()
        }
        secondary.setTag(TAG_ORIGINAL_TIME, createTime)
        secondary.setTag(TAG_ORIGINAL_TEXT, original)
        return original
    }

    /**
     * 渲染底部详情文本；`withMark` 为 false 时不输出状态标记，
     * `profile` 表示这条来自个人主页列表，判定口径不同。
     */
    private fun render(
            config: ConfigSource,
            info: Any?,
            original: String,
            withMark: Boolean = true,
            profile: Boolean = false,
            detail: Boolean = false
    ): String {
        if (info == null) return original
        val snsId = SnsSupport.readLong(info, "field_snsId") ?: return original
        val createTime = SnsSupport.readLong(info, "field_createTime")
        val template = SnsSupport.normalizeTemplate(
                config.getString(
                        XSettings.KEY_MOMENTS_DETAIL_TEXT_FORMAT,
                        XSettings.DEFAULT_MOMENTS_DETAIL_TEXT_FORMAT
                ),
                XSettings.DEFAULT_MOMENTS_DETAIL_TEXT_FORMAT
        )
        val pattern = config.getString(
                XSettings.KEY_MOMENTS_DETAIL_TIME_FORMAT,
                XSettings.DEFAULT_MOMENTS_DETAIL_TIME_FORMAT
        )
        val timeText = formatTime(createTime, pattern, original)
        val mark = statusMark(config, info, snsId, profile, detail)
        return SnsSupport.template(
                template,
                mapOf(
                        "originalText" to original,
                        "time" to timeText,
                        "deleted" to if (withMark) mark else ""
                )
        )
    }

    /** 删除、隐藏与超出可见范围的动态统一使用删除标记。 */
    private fun statusMark(
            config: ConfigSource,
            info: Any?,
            snsId: Long,
            profile: Boolean,
            detail: Boolean
    ): String {
        val self = SelfAccount.wxid(appContext)
        SnsMarkStore.bindOwner(self)
        if (SnsSupport.isAd(info) || SnsSupport.isSelf(info, self)) {
            SnsMarkStore.remove(snsId)
            return ""
        }
        val mark = config.getString(
                XSettings.KEY_MOMENTS_DETAIL_DELETED_MARK,
                XSettings.DEFAULT_MOMENTS_DETAIL_DELETED_MARK
        )
        // 删除记录由防删除功能产生，开关关掉时残留记录也不再显示。
        if (XDataStore.isDeleted(snsId) && antiRecallOn(config)) {
            return mark
        }
        if (SnsSupport.isPartialVisible(info)) {
            SnsMarkStore.record(snsId, false)
            return ""
        }
        if (detail) {
            val cached = SnsMarkStore.markOf(snsId)
            if (cached != null) return if (cached) mark else ""
        }
        // 个人主页看来源位与本页的 snsId 下界，时间线看可见位与查询的时间下界。
        val outside = if (profile) {
            !SnsSupport.isProfileVisible(info) || SnsSupport.beyondProfileFloor(info)
        } else {
            !SnsSupport.isTimelineVisible(info) || SnsSupport.beyondTimelineFloor(info)
        }
        if (!detail) SnsMarkStore.record(snsId, outside)
        return if (outside) mark else ""
    }

    private fun formatTime(createTime: Long?, pattern: String, original: String): String {
        if (createTime == null || createTime <= 0L) return original
        val seconds = if (createTime > 100_000_000_000L) createTime / 1000L else createTime
        val formatted = SnsSupport.formatTime(seconds, pattern)
        return if (formatted.isEmpty()) original else formatted
    }

    private fun enabled(config: ConfigSource): Boolean =
            FeatureSwitch.on(
                    config,
                    XConfig.KEY_MOMENTS_BOTTOM_DETAIL,
                    XConfig.DEFAULT_MOMENTS_BOTTOM_DETAIL
            )

    private fun antiRecallOn(config: ConfigSource): Boolean =
            FeatureSwitch.on(
                    config,
                    XConfig.KEY_SNS_ANTI_RECALL,
                    XConfig.DEFAULT_SNS_ANTI_RECALL
            )

}
