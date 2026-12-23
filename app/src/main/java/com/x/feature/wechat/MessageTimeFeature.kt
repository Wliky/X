package com.x.feature.wechat

import com.x.feature.AvatarTime
import com.x.feature.MessageTimeStyle
import android.view.ViewGroup
import com.x.config.ConfigSource
import com.x.config.XConfig
import com.x.config.XSettings
import com.x.core.XLog
import com.x.diagnostics.XDiagnostics
import com.x.feature.Feature
import com.x.feature.FeatureContext
import com.x.feature.FeatureRegistry
import com.x.feature.FeatureSpec
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.WeakHashMap

private const val TAG = "X/MessageTime"
private const val TAG_REMEMBERED = 0x7F0EFF05

class MessageTimeFeature : Feature {

    /** 功能元数据。 */
    override val spec: FeatureSpec = FeatureRegistry.find("message_time")!!

    @Volatile
    private var settings: ConfigSource? = null

    /** 外观参数快照，绑定新行时直接复用。 */
    @Volatile
    private var style: MessageTimeStyle? = null

    /** 已渲染的消息行，关开关时清标签。 */
    private val roots = Collections.newSetFromMap(WeakHashMap<ViewGroup, Boolean>())

    /** 安装消息时间钩子。 */
    override fun install(context: FeatureContext) {
        val binding = ChatMenuHost.binding
        val config = context.config
        val diagnostics = context.diagnostics
        val id = spec.id
        settings = config
        style = MessageTimeStyle.read(config)
        val stopObserving = MessageTimeSurface.observeChanges { redraw() }
        context.hooks.onRollback {
            stopObserving()
            snapshot().forEach {
                clearLabel(it)
                it.setTag(TAG_REMEMBERED, null)
            }
            synchronized(roots) { roots.clear() }
            settings = null
            style = null
        }
        ChatMenuHost.onBind(context) { view, _ ->
            val root = view as? ViewGroup ?: return@onBind
            remember(root)
            if (FeatureSwitch.on(config, XConfig.KEY_MESSAGE_TIME, XConfig.DEFAULT_MESSAGE_TIME) &&
                    decorate(root, binding, config)) {
                XDiagnostics.hit(diagnostics, id)
            }
        }
        ChatMenuHost.install(context)
        XLog.i(TAG, "消息时间已接管")
    }

    /** 开关切换后立即生效：关掉清标签，打开按当前配置把已渲染的行补上。 */
    override fun onConfigChanged(featureId: String, enabled: Boolean) {
        if (featureId != spec.id) return
        if (!enabled) {
            // 行本身留在集合里，重新打开时才能把已经在屏幕上的消息当场补画出来。
            for (root in snapshot()) clearLabel(root)
            return
        }
        redraw()
    }

    /** 外观配置改动后按新配置重画。 */
    override fun onAppearanceChanged(featureId: String) {
        if (featureId != spec.id) return
        redraw()
    }

    /** 按当前配置重画已渲染过的行。 */
    private fun redraw() {
        val config = settings ?: return
        if (!FeatureSwitch.on(config, XConfig.KEY_MESSAGE_TIME, XConfig.DEFAULT_MESSAGE_TIME)) return
        style = MessageTimeStyle.read(config)
        val binding = ChatMenuHost.binding
        val alive = snapshot()
        for (root in alive) {
            decorate(root, binding, config)
        }
    }

    /** 每条行只登记一次，行对象被回收后由弱引用自负其责。 */
    private fun remember(root: ViewGroup) {
        if (root.getTag(TAG_REMEMBERED) != null) return
        synchronized(roots) { roots.add(root) }
        root.setTag(TAG_REMEMBERED, true)
    }

    private fun snapshot(): List<ViewGroup> = synchronized(roots) { roots.toList() }

    private fun clearLabel(root: ViewGroup) = AvatarTime.clear(root)

    private fun decorate(root: ViewGroup, binding: ChatBinding, config: ConfigSource): Boolean {
        val info = binding.timeOf(binding.boundMessage(root))
        if (info == null || !MessageTimeLogic.accepts(info.createTimeSeconds, info.type, info.talker)) {
            clearLabel(root)
            return false
        }
        val current = style ?: MessageTimeStyle.read(config).also { style = it }
        return AvatarTime.bind(root, MessageTimeSurface.effectiveSeconds(root, info), current, false)
    }
}

object MessageTimeLogic {

    private val OFFICIAL_TALKERS = arrayOf(
            "qqmail", "notifymessage", "mphelper", "brandsessionholder",
            "tmessage", "newsapp", "officialaccounts",
            "weixin", "qqsync", "fmessage", "floatbottle"
    )

    /** 是否为需要显示时间的普通消息；公众号与服务号会话整段都是推送，不挂时间。 */
    fun accepts(createTimeSeconds: Long, type: Int, talker: String?): Boolean {
        if (createTimeSeconds <= 0 || (type and 0xFFFF) >= 10000) return false
        if (talker == null) return true
        if (talker.startsWith("gh_")) return false
        return OFFICIAL_TALKERS.none { it == talker }
    }

    /** 按配置取有效时间格式。 */
    fun pattern(config: ConfigSource): String {
        val raw = config.getString(
                XSettings.KEY_MESSAGE_TIME_PATTERN,
                XSettings.DEFAULT_MESSAGE_TIME_PATTERN
        )
        return raw.trim().ifEmpty { XSettings.DEFAULT_MESSAGE_TIME_PATTERN }
    }

    /** 按配置格式化时间。 */
    fun format(seconds: Long, config: ConfigSource): String =
            format(seconds, pattern(config), Locale.getDefault(), TimeZone.getDefault())

    internal fun format(seconds: Long, pattern: String, locale: Locale, timeZone: TimeZone): String =
            formatter(pattern, locale, timeZone).format(Date(seconds * 1000L))

    /** 按格式、语言和时区取本线程的格式化器。 */
    private fun formatter(pattern: String, locale: Locale, timeZone: TimeZone): SimpleDateFormat {
        val holder = FORMATTERS.get() ?: FormatterHolder().also { FORMATTERS.set(it) }
        val cached = holder.formatter
        val cachedZone = holder.timeZone
        if (cached != null && holder.pattern == pattern && holder.locale == locale &&
                cachedZone != null && cachedZone.id == timeZone.id && cachedZone.hasSameRules(timeZone)) {
            return cached
        }
        val created = try {
            SimpleDateFormat(pattern, locale)
        } catch (_: Throwable) {
            SimpleDateFormat(XSettings.DEFAULT_MESSAGE_TIME_PATTERN, locale)
        }
        created.timeZone = timeZone.clone() as TimeZone
        holder.pattern = pattern
        holder.locale = locale
        holder.timeZone = timeZone.clone() as TimeZone
        holder.formatter = created
        return created
    }

    /** SimpleDateFormat 不是线程安全的，每个线程各持一份。 */
    private val FORMATTERS = ThreadLocal<FormatterHolder>()

    private class FormatterHolder {
        var pattern: String? = null
        var locale: Locale? = null
        var timeZone: TimeZone? = null
        var formatter: SimpleDateFormat? = null
    }

    /** 按深浅色取文字颜色。 */
    fun color(config: ConfigSource, night: Boolean): Int {
        val key = if (night) {
            XSettings.KEY_MESSAGE_TIME_TEXT_COLOR_DARK
        } else {
            XSettings.KEY_MESSAGE_TIME_TEXT_COLOR
        }
        val raw = config.getString(key, XSettings.DEFAULT_MESSAGE_TIME_TEXT_COLOR)
        return XSettings.parseColor(raw, 0xFF888888.toInt())
    }
}
