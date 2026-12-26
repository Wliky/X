package com.x.feature.wechat

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.text.Spanned
import android.text.SpannedString
import android.view.View
import android.widget.TextView
import com.x.config.ConfigSource
import com.x.config.XConfig
import com.x.core.Reflect
import com.x.data.MessageTimeOverride
import com.x.data.XDataStore
import com.x.feature.FeatureContext
import com.x.host.SelfAccount
import com.x.ui.MessageEditOverlay
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** 修改消息功能里的时间显示子项：只改聊天界面原生时间条，不写消息数据库。 */
internal class MessageTimeSurface(private val binding: ChatBinding) {

    private val lastTarget = MenuSnapshot<Target>()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private var appContext: Context? = null
    private val accountState = MessageTimeAccountState()
    private val account get() = accountState.account
    private val accountGeneration get() = accountState.generation
    private var stopObserving: (() -> Unit)? = null
    private var config: ConfigSource? = null
    private var masterKey = XConfig.KEY_EDIT_MESSAGE
    private var masterDefault = false
    private var nativeFormat: MessageTimeNativeFormat? = null

    @Volatile private var active = false
    @Volatile private var enabled = false

    /** 覆盖记录与消息行状态在主线程访问，逐行绑定只查内存。 */
    private val overrides = HashMap<String, MessageTimeOverride>()
    private val messageOverrides = HashMap<String, MessageTimeOverride>()
    private val roots = WeakHashMap<View, Long>()
    private val boundTimes = WeakHashMap<TextView, BoundTime>()
    private val nativeTimes = WeakHashMap<TextView, MessageTimeNativeSnapshot<MessageTimeNativeFormat.Binding>>()
    private val timeFields = HashMap<Class<*>, Field?>()
    private val refreshGate = MessageTimeRefreshGate()
    private val refreshAttached = Runnable {
        refreshGate.finish()
        if (active && enabled) {
            roots.keys.toList().filter { it.isAttachedToWindow }.forEach(::applyBound)
        }
    }
    private val reapplyAfterClick = Runnable {
        if (active && enabled) {
            roots.keys.toList().filter { it.isAttachedToWindow }.forEach(::applyBound)
        }
    }

    fun install(context: FeatureContext, masterKey: String, masterDefault: Boolean) {
        config = context.config
        this.masterKey = masterKey
        this.masterDefault = masterDefault
        appContext = context.appContext
        nativeFormat = MessageTimeNativeFormat.resolve(context)
        context.target("chat_time_detail_click")?.let { method ->
            context.hooks.optionalHook(method, XposedInterface.Hooker { chain ->
                if (active && enabled) {
                    restoreLiveAll()
                    nativeTimes.clear()
                }
                val result = chain.proceed()
                if (active && enabled) {
                    mainHandler.postDelayed(reapplyAfterClick, CLICK_REAPPLY_DELAY_MS)
                }
                result
            }, "x.message_time.detail_click")
        }
        accountState.change(SelfAccount.wxid(context.appContext))
        XDataStore.messageTimeOverrides().forEach(::indexOverride)
        active = true
        enabled = timeEnabled()
        current = this
        onMain { if (active && current === this) notifyChanged() }
        stopObserving = context.appContext?.let { hostContext ->
            SelfAccount.observe(hostContext) {
                val current = SelfAccount.wxid(hostContext)
                onMain { if (active) changeAccount(current) }
            }
        }
        accountState.change(SelfAccount.wxid(context.appContext))
        ChatMenuHost.onBeforeBind(context) { view, _ ->
            if (view != null) locate(view)?.second?.let(::restoreLive)
            nativeFormat?.beginCapture()
        }
        ChatMenuHost.onBind(context) { view, _ ->
            val tv = locate(view)?.second
            val info = view?.let { binding.read(binding.boundMessage(it)) }
            val captured = nativeFormat?.endCapture(info?.createTimeMillis ?: 0L, tv?.text ?: "")
            if (view == null) return@onBind
            changeAccount(SelfAccount.wxid(appContext))
            roots[view] = accountGeneration
            if (tv != null) {
                val identity = info?.let { MessageTimeRowIdentity.of(account, accountGeneration, it) }
                val text = tv.text ?: ""
                val binding = captured?.binding
                        ?: nativeFormat?.let { nativeBinding(it, info?.createTimeMillis ?: 0L, text) }
                MessageTimeNativeSnapshot.afterBind(nativeTimes.remove(tv), identity, text,
                        binding, captured?.canReusePrevious == true)?.let { nativeTimes[tv] = it }
            }
            if (enabled) applyBound(view)
            if (overrides.isNotEmpty() && info != null && overrideForMessage(
                            account, info.msgId, info.talker, info.createTimeSeconds) != null
            ) notifyChanged()
        }
        ChatMenuHost.register(context, ChatMenuAction(
                id = MENU_TIME_ITEM_ID, title = MENU_TIME_TITLE, key = XConfig.KEY_EDIT_MESSAGE_TIME,
                diagId = EditMessageFeature.FEATURE_ID, iconNames = MenuIcons.names(MenuIcons.ICON_EDIT),
                iconKind = MenuIconKind.EDIT, moveAfter = "复读", fallbackToFront = true,
                prepare = { view, message, info ->
                    changeAccount(SelfAccount.wxid(appContext))
                    val located = locate(view)
                    val tv = located?.second
                    val fresh = info ?: binding.read(message)
                    val row = rowOf(view)
                    val formatter = nativeFormat
                    val formatBinding = if (tv != null && fresh != null) {
                        rowFormatBinding(tv, fresh, tv.text ?: "")
                    } else null
                    val nativeVisible = tv != null && MessageTimeEditLogic.hasNativeTime(tv.visibility, tv.text)
                    val unavailableReason = when {
                        formatter == null -> "当前微信版本暂未适配原生时间格式"
                        formatBinding == null -> "尚未捕获该时间条的微信格式，请刷新消息后重试"
                        else -> null
                    }
                    val target = if (enabled && account.isNotBlank() && fresh != null &&
                            row != null && roots[row] == accountGeneration && MessageTimeEditLogic.accepts(fresh) &&
                            nativeVisible) {
                        Target(fresh, account, accountGeneration, tv.text?.toString().orEmpty(), formatBinding,
                                unavailableReason, UiSupport.activityOf(view))
                    } else null
                    lastTarget.capture(target)
                    target != null
                },
                proceedBeforeRun = true,
                run = { view, _, _ ->
                    val target = lastTarget.current()
                    val hasOverride = target != null && overrideForMessage(
                            target.account, target.info.msgId, target.info.talker,
                            target.info.createTimeSeconds) != null
                    if (target == null || !currentTarget(target)) {
                        EditMessageFeature.toast(UiSupport.activityOf(view), "账号或消息已变化，请重新打开菜单")
                    } else if (!MessageTimeEditLogic.canOpenEditor(
                                    target.unavailableReason, hasOverride)) {
                        EditMessageFeature.toast(target.activity, target.unavailableReason.orEmpty())
                    } else showEditor(target)
                    target != null
                }
        ))
    }

    /** 主功能开关或时间子开关变化后，重画或还原已绑定的时间条。 */
    fun refresh() {
        enabled = timeEnabled()
        onMain {
            if (!active) return@onMain
            changeAccount(SelfAccount.wxid(appContext))
            if (!enabled) {
                cancelRefresh()
                restoreLiveAll()
            } else if (refreshGate.request()) mainHandler.post(refreshAttached)
            notifyChanged()
        }
    }

    /** 设置页恢复全部消息时间显示。 */
    fun restoreAll(): Int {
        val removed = XDataStore.clearMessageTimeOverrides()
        onMain {
            cancelRefresh()
            overrides.clear()
            messageOverrides.clear()
            restoreLiveAll()
            notifyChanged()
        }
        return removed
    }

    /** 卸载时还原已覆盖的时间条并清空缓存。 */
    fun dispose() {
        active = false
        enabled = false
        stopObserving?.invoke()
        stopObserving = null
        onMain {
            cancelRefresh()
            lastTarget.capture(null)
            restoreLiveAll()
            roots.clear()
            nativeTimes.clear()
            overrides.clear()
            messageOverrides.clear()
            if (current === this) current = null
            notifyChanged()
        }
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post { block() }
    }

    private fun cancelRefresh() {
        mainHandler.removeCallbacks(refreshAttached)
        mainHandler.removeCallbacks(reapplyAfterClick)
        refreshGate.finish()
    }

    private fun changeAccount(current: String) {
        if (!accountState.change(current)) return
        cancelRefresh()
        restoreLiveAll()
        roots.clear()
        nativeTimes.clear()
        lastTarget.capture(null)
        notifyChanged()
    }

    private fun currentTarget(target: Target): Boolean {
        changeAccount(SelfAccount.wxid(appContext))
        return active && enabled && timeEnabled() && accountState.matches(target.account, target.generation)
    }

    private fun timeEnabled(): Boolean {
        val source = config ?: return false
        return FeatureSwitch.on(source, masterKey, masterDefault) &&
                FeatureSwitch.on(source, XConfig.KEY_EDIT_MESSAGE_TIME, XConfig.DEFAULT_EDIT_MESSAGE_TIME)
    }

    private fun overrideForMessage(account: String, msgId: Long, talker: String?,
                                   createTimeSeconds: Long): MessageTimeOverride? {
        if (account.isBlank() || msgId <= 0L) return null
        val indexed = messageOverrides[messageKey(account, msgId)]
        if (indexed != null && indexed.matches(account, msgId, talker, createTimeSeconds)) return indexed
        return overrides.values.firstOrNull { it.matches(account, msgId, talker, createTimeSeconds) }
    }

    private fun messageKey(account: String, msgId: Long): String = "$account:$msgId"

    private fun indexOverride(entry: MessageTimeOverride) {
        overrides[entry.key] = entry
        if (!entry.valid) return
        val key = messageKey(entry.account, entry.msgId)
        val current = messageOverrides[key]
        if (current == null || current.key == entry.key ||
                (entry.format == MessageTimeNativeFormat.Binding.DETAIL_FORMAT_KEY &&
                        current.format != MessageTimeNativeFormat.Binding.DETAIL_FORMAT_KEY)) {
            messageOverrides[key] = entry
        }
    }

    private fun removeOverride(entry: MessageTimeOverride) {
        overrides.remove(entry.key)
        val key = messageKey(entry.account, entry.msgId)
        if (messageOverrides[key]?.key != entry.key) return
        messageOverrides.remove(key)
        overrides.values.firstOrNull { it.account == entry.account && it.msgId == entry.msgId }
                ?.let { indexOverride(it) }
    }

    private fun effectiveTimeSeconds(root: View, info: ChatBinding.TimeInfo): Long = MessageTimeEditLogic.effectiveSeconds(
            info, account,
            if (roots[root] == accountGeneration) {
                overrideForMessage(account, info.msgId, info.talker, info.createTimeSeconds)
            } else null,
            active && enabled && timeEnabled())

    private fun applyBound(root: View) {
        val tv = locate(root)?.second ?: return
        val info = if (roots[root] == accountGeneration && account.isNotBlank() && overrides.isNotEmpty()) {
            binding.read(binding.boundMessage(root))
        } else null
        val text = tv.text ?: ""
        val formatBinding = info?.let { time -> rowFormatBinding(tv, time, text) }
        val entry = if (info != null && formatBinding != null) {
            overrides[MessageTimeOverride.keyOf(account, info.msgId, formatBinding.formatKey)]
                    ?.takeIf { it.matches(account, info.msgId, info.talker, info.createTimeSeconds) }
        } else null
        if (entry == null || formatBinding == null) restoreLive(tv)
        else applyOverride(tv, entry, formatBinding)
    }

    private fun nativeTime(tv: TextView, info: ChatBinding.MessageInfo) = nativeTimes[tv]?.takeIf {
        it.matches(MessageTimeRowIdentity.of(account, accountGeneration, info), tv.text ?: "")
    }

    private fun applyOverride(tv: TextView, entry: MessageTimeOverride,
                              resolvedBinding: MessageTimeNativeFormat.Binding) {
        if (tv.visibility != View.VISIBLE || tv.text.isNullOrBlank()) {
            restoreLive(tv)
            return
        }
        var previous = boundTimes[tv]
        if (previous != null && (!previous.state.owns(tv.text ?: "") || previous.entry.key != entry.key ||
                        previous.entry.talker != entry.talker ||
                        previous.entry.createTimeSeconds != entry.createTimeSeconds)) {
            restoreLive(tv)
            previous = null
        }
        val formatBinding = previous?.formatBinding ?: resolvedBinding
        if (formatBinding.formatKey != entry.format) {
            restoreLive(tv)
            return
        }
        val text = nativeFormat?.format(entry.overrideMillis, formatBinding) ?: run {
            restoreLive(tv)
            return
        }
        val state = previous?.state ?: MessageTimeRenderState(
                if (tv.text is Spanned) SpannedString(tv.text) else tv.text?.toString().orEmpty(), tv.visibility)
        state.render(text, View.VISIBLE)
        tv.text = text
        boundTimes[tv] = BoundTime(entry, state, formatBinding)
    }

    private fun restoreLive(tv: TextView) {
        val bound = boundTimes.remove(tv) ?: return
        val restored = bound.state.restore(tv.text ?: "", tv.visibility)
        if (tv.visibility != restored.visibility) tv.visibility = restored.visibility
        if (tv.text !== restored.text) tv.text = restored.text
    }

    private fun restoreLiveByKey(key: String) {
        boundTimes.entries.filter { it.value.entry.key == key }.map { it.key }.forEach(::restoreLive)
    }

    private fun restoreLiveAll() = boundTimes.keys.toList().forEach(::restoreLive)

    private fun showEditor(target: Target) {
        val activity = target.activity ?: return
        if (activity.isFinishing || activity.isDestroyed) return
        val existing = overrideForTarget(target, target.formatBinding)
        val currentMs = existing?.overrideMillis ?: target.info.createTimeMillis
        val value = LocalDateTime.ofInstant(Instant.ofEpochMilli(currentMs), ZoneId.systemDefault())
        MessageEditOverlay.showTime(activity, "修改消息时间",
                "当前显示：" + target.displayText, value, existing != null,
                object : MessageEditOverlay.TimeCallbacks {
                    private var error = ""
                    override fun onSave(time: LocalDateTime): Boolean = save(target, time) { error = it }
                    override fun onRestore(): Boolean = restore(target) { error = it }
                    override fun errorMessage(): String = error
                }, unavailableReason = target.unavailableReason)
    }

    private fun save(target: Target, time: LocalDateTime, onError: (String) -> Unit): Boolean {
        if (!currentTarget(target)) {
            onError("功能已关闭或账号已变化，请重新打开菜单")
            return false
        }
        target.unavailableReason?.let {
            onError(it)
            return false
        }
        val millis = runCatching { time.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() }
                .getOrNull()
        if (millis == null || millis <= 0L) {
            onError("时间无效，请重新选择")
            return false
        }
        val formatBinding = target.formatBinding
        if (formatBinding == null || !hasEditableRow(target, formatBinding)) {
            onError("原生时间条已隐藏或消息已重绑，请重新打开菜单")
            return false
        }
        if (nativeFormat?.format(millis, formatBinding) == null) {
            onError("暂时无法按微信格式显示该时间，请重新选择")
            return false
        }
        val entry = MessageTimeOverride(target.account, target.info.msgId, formatBinding.formatKey,
                target.info.talker.orEmpty(), target.info.createTimeSeconds, millis)
        if (!XDataStore.saveMessageTimeOverride(entry)) {
            onError("保存失败，请检查存储后重试")
            return false
        }
        indexOverride(entry)
        for (root in roots.keys.toList()) {
            if (root.isAttachedToWindow && matchesRoot(root, target)) applyBound(root)
        }
        notifyChanged()
        EditMessageFeature.toast(target.activity, "已修改显示时间")
        return true
    }

    private fun restore(target: Target, onError: (String) -> Unit): Boolean {
        if (!currentTarget(target)) {
            onError("功能已关闭或账号已变化，请重新打开菜单")
            return false
        }
        val existing = overrideForTarget(target, target.formatBinding)
        if (!MessageTimeEditLogic.matches(existing, target.account, target.info)) {
            onError("没有可恢复的时间显示")
            return false
        }
        val key = existing!!.key
        if (!XDataStore.deleteMessageTimeOverride(target.account, target.info.msgId, existing.format,
                        target.info.talker.orEmpty(), target.info.createTimeSeconds)) {
            onError("恢复失败，显示记录已保留，请重试")
            return false
        }
        removeOverride(existing)
        restoreLiveByKey(key)
        notifyChanged()
        EditMessageFeature.toast(target.activity, "已恢复原始时间")
        return true
    }

    private fun overrideForTarget(target: Target,
                                  formatBinding: MessageTimeNativeFormat.Binding?): MessageTimeOverride? {
        if (formatBinding != null) {
            return overrides[MessageTimeOverride.keyOf(
                    target.account, target.info.msgId, formatBinding.formatKey)]
                    ?.takeIf { MessageTimeEditLogic.matches(it, target.account, target.info) }
        }
        return overrideForMessage(target.account, target.info.msgId, target.info.talker,
                target.info.createTimeSeconds)
    }

    private fun rowFormatBinding(tv: TextView, info: ChatBinding.MessageInfo,
                                 text: CharSequence): MessageTimeNativeFormat.Binding? =
            boundTimes[tv]?.takeIf {
                MessageTimeEditLogic.matches(it.entry, account, info) && it.state.owns(text)
            }?.formatBinding ?: nativeTime(tv, info)?.formatBinding
                    ?: nativeFormat?.let { nativeBinding(it, info.createTimeMillis, text) }

    private fun hasEditableRow(target: Target, expected: MessageTimeNativeFormat.Binding): Boolean =
            roots.keys.toList().any { root ->
                if (!root.isAttachedToWindow || !matchesRoot(root, target)) return@any false
                val tv = locate(root)?.second ?: return@any false
                if (tv.visibility != View.VISIBLE || tv.text.isNullOrBlank()) return@any false
                val current = rowFormatBinding(tv, target.info, tv.text ?: "")
                current != null && current.sameFormat(expected)
            }

    private fun nativeBinding(format: MessageTimeNativeFormat, millis: Long,
                              text: CharSequence): MessageTimeNativeFormat.Binding? {
        val context = appContext
        val default = format.defaultBinding(context) ?: return format.detailBinding(context)
        if (text.isBlank() || millis <= 0L) return default
        val normal = format.format(millis, default)
        return if (normal != null && normal.toString() == text.toString()) {
            default
        } else {
            format.detailBinding(context) ?: default
        }
    }

    private fun matchesRoot(root: View, target: Target): Boolean {
        if (roots[root] != target.generation) return false
        val info = binding.read(binding.boundMessage(root)) ?: return false
        return info.msgId == target.info.msgId && info.talker == target.info.talker &&
                info.createTimeMillis == target.info.createTimeMillis
    }

    private fun rowOf(view: View): View? {
        var current: View? = view
        repeat(24) {
            val row = current ?: return null
            if (roots.containsKey(row)) return row
            current = row.parent as? View
        }
        return null
    }

    /** 沿视图向上找到带 timeTV 字段 tag 的消息行。 */
    private fun locate(view: View?): Pair<View, TextView>? {
        var current = view
        repeat(16) {
            val row = current ?: return null
            val tag = row.tag
            if (tag != null) {
                val tv = timeFieldOf(tag.javaClass)?.let { Reflect.read(tag, it) as? TextView }
                if (tv != null) return row to tv
            }
            current = row.parent as? View
        }
        return null
    }

    private fun timeFieldOf(clazz: Class<*>): Field? = synchronized(timeFields) {
        if (!timeFields.containsKey(clazz)) timeFields[clazz] = Reflect.field(clazz, "timeTV")
        timeFields[clazz]
    }

    private class BoundTime(val entry: MessageTimeOverride, val state: MessageTimeRenderState,
                            val formatBinding: MessageTimeNativeFormat.Binding)

    private class Target(
            val info: ChatBinding.MessageInfo,
            val account: String,
            val generation: Long,
            val displayText: String,
            val formatBinding: MessageTimeNativeFormat.Binding?,
            val unavailableReason: String?,
            activity: Activity?
    ) {
        private val owner = WeakReference(activity)
        val activity: Activity? get() = owner.get()
    }

    companion object {
        const val MENU_TIME_ITEM_ID = 0x584D4D54
        const val MENU_TIME_TITLE = "修改时间"
        private const val CLICK_REAPPLY_DELAY_MS = 80L
        private var current: MessageTimeSurface? = null
        private val listeners = LinkedHashSet<() -> Unit>()

        fun effectiveSeconds(root: View, info: ChatBinding.TimeInfo): Long =
                current?.effectiveTimeSeconds(root, info) ?: info.createTimeSeconds

        fun observeChanges(listener: () -> Unit): () -> Unit {
            synchronized(listeners) { listeners.add(listener) }
            return { synchronized(listeners) { listeners.remove(listener) } }
        }

        private fun notifyChanged() {
            val snapshot = synchronized(listeners) { listeners.toList() }
            for (listener in snapshot) {
                try {
                    listener()
                } catch (_: Throwable) {
                }
            }
        }
    }
}

/** 原生时间格式与账号、消息身份的绑定。 */
internal data class MessageTimeRowIdentity(
        val account: String,
        val generation: Long,
        val msgId: Long,
        val talker: String,
        val originalMillis: Long
) {
    companion object {
        fun of(account: String, generation: Long, info: ChatBinding.MessageInfo): MessageTimeRowIdentity? =
                if (account.isNotBlank() && MessageTimeEditLogic.accepts(info) &&
                        info.createTimeMillis > 0L && info.createTimeMillis / 1000L == info.createTimeSeconds)
                    MessageTimeRowIdentity(account, generation, info.msgId, info.talker.orEmpty(), info.createTimeMillis)
                else null
    }
}

/** 同消息重绑可复用的原生格式快照。 */
internal class MessageTimeNativeSnapshot<T>(
        val identity: MessageTimeRowIdentity,
        val nativeText: String,
        val formatBinding: T
) {
    fun matches(current: MessageTimeRowIdentity?, text: CharSequence): Boolean =
            identity == current && nativeText == text.toString()

    fun matches(entry: MessageTimeOverride, generation: Long, text: CharSequence): Boolean =
            identity.generation == generation && entry.matches(identity.account, identity.msgId,
                    identity.talker, identity.originalMillis / 1000L) && nativeText == text.toString()

    companion object {
        fun <T> afterBind(previous: MessageTimeNativeSnapshot<T>?, identity: MessageTimeRowIdentity?,
                          text: CharSequence, captured: T?, canReusePrevious: Boolean): MessageTimeNativeSnapshot<T>? =
                when {
                    identity == null -> null
                    captured != null -> MessageTimeNativeSnapshot(identity, text.toString(), captured)
                    canReusePrevious -> previous?.takeIf { it.matches(identity, text) }
                    else -> null
                }
    }
}

/** 同一轮设置变化只保留一次时间重画任务。 */
internal class MessageTimeRefreshGate {
    private val pending = AtomicBoolean(false)
    fun request(): Boolean = pending.compareAndSet(false, true)
    fun finish() { pending.set(false) }
}

/** 账号与菜单、消息行绑定的会话代数。 */
internal class MessageTimeAccountState {
    var account: String = ""
        private set
    var generation: Long = 0L
        private set

    fun change(current: String): Boolean {
        if (account == current) return false
        account = current
        generation++
        return true
    }

    fun matches(expectedAccount: String, expectedGeneration: Long): Boolean =
            account.isNotBlank() && account == expectedAccount && generation == expectedGeneration
}

/** 时间覆盖与原生文本、显隐的配对状态。 */
internal class MessageTimeRenderState(nativeText: CharSequence, nativeVisibility: Int) {
    data class Presentation(val text: CharSequence, val visibility: Int)
    private val native = Presentation(nativeText, nativeVisibility)
    private var rendered = native

    fun render(text: CharSequence, visibility: Int) {
        rendered = Presentation(text, visibility)
    }

    fun owns(text: CharSequence): Boolean = text.toString() == rendered.text.toString()

    fun restore(currentText: CharSequence, currentVisibility: Int): Presentation {
        if (!owns(currentText)) return Presentation(currentText, currentVisibility)
        return Presentation(native.text,
                if (currentVisibility == rendered.visibility) native.visibility else currentVisibility)
    }
}

/** 修改消息时间的资格与原生格式调用。 */
internal object MessageTimeEditLogic {
    fun canOpenEditor(unavailableReason: String?, hasOverride: Boolean): Boolean =
            unavailableReason == null || hasOverride

    fun hasNativeTime(visibility: Int, text: CharSequence?): Boolean =
            visibility == View.VISIBLE && !text.isNullOrBlank()

    fun accepts(info: ChatBinding.MessageInfo?): Boolean =
            info != null && info.msgId > 0L && info.createTimeSeconds > 0L && !info.talker.isNullOrBlank()

    fun matches(entry: MessageTimeOverride?, account: String, info: ChatBinding.MessageInfo?): Boolean =
            info != null && entry?.matches(account, info.msgId, info.talker, info.createTimeSeconds) == true

    fun effectiveSeconds(info: ChatBinding.TimeInfo, account: String, entry: MessageTimeOverride?, enabled: Boolean): Long =
            if (enabled && entry?.matches(account, info.msgId, info.talker, info.createTimeSeconds) == true)
                entry.overrideMillis / 1000L else info.createTimeSeconds

    fun capturedCall(originalMillis: Long, nativeText: CharSequence,
                     calls: List<MessageTimeFormatCall>): MessageTimeFormatCall? {
        if (originalMillis <= 0L || nativeText.isBlank()) return null
        val matching = calls.filter { it.originalMillis == originalMillis && it.nativeText == nativeText.toString() }
        val depth = matching.minOfOrNull { it.depth } ?: return null
        return matching.filter { it.depth == depth }.distinctBy { it.profile to it.contextIndex }.singleOrNull()
    }

    fun format(timeMillis: Long, profile: MessageTimeFormatProfile,
               native: (Long, MessageTimeFormatProfile) -> CharSequence?): CharSequence? {
        if (timeMillis <= 0L) return null
        return runCatching { native(timeMillis, profile)?.takeIf { it.isNotBlank() } }.getOrNull()
    }
}
