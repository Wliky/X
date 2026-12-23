package com.x.feature.wechat

import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.SpannedString
import android.text.TextUtils
import android.text.style.AbsoluteSizeSpan
import android.text.style.RelativeSizeSpan
import android.widget.TextView
import com.x.core.Reflect
import com.x.core.XLog
import com.x.feature.FeatureContext
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

/** 群聊昵称后缀：在原昵称后追加脱敏实名。 */
internal class RealNameTailRenderer(
        private val cache: SharedPreferences?,
        private val selfWxid: () -> String,
        private val enabled: () -> Boolean,
        private val style: () -> RealNameTailLogic.NicknameStyle
) {

    private class Bound(
            val original: CharSequence,
            val sender: String,
            val applied: CharSequence,
            val displayed: CharSequence,
            val token: Any
    )

    private val main = Handler(Looper.getMainLooper())
    private val bound = Collections.synchronizedMap(WeakHashMap<TextView, Bound>())
    private val bindTokens = Collections.synchronizedMap(WeakHashMap<TextView, Any>())
    private val viewFields = ConcurrentHashMap<Class<*>, Field>()

    /** 安装群昵称绑定钩子；目标缺失时返回 false。 */
    fun install(context: FeatureContext): Boolean {
        val method = context.target("group_nickname_bind") ?: return false
        return context.hooks.optionalHook(
                method,
                XposedInterface.Hooker { chain ->
                    val binding = try {
                        beginBind(chain.args)
                    } catch (t: Throwable) {
                        XLog.w(TAG, "群昵称实名后缀清理失败：${XLog.errorType(t)}")
                        null
                    }
                    val result = chain.proceed()
                    try {
                        if (binding != null) handleBind(chain.args, binding.first, binding.second)
                    } catch (t: Throwable) {
                        XLog.w(TAG, "群昵称实名后缀处理失败：${XLog.errorType(t)}")
                    }
                    result
                },
                "x.real_name_tail.group_nickname"
        ) != null
    }

    private fun beginBind(args: List<Any?>): Pair<TextView, Any>? {
        val holder = args.firstOrNull() ?: return null
        val view = userTextView(holder) ?: return null
        val token = Any()
        bindTokens[view] = token
        runOnMain {
            if (bindTokens[view] === token) clear(view)
        }
        return view to token
    }

    /** 绑定完成后读取当前发送者的缓存，不发起查询。 */
    private fun handleBind(args: List<Any?>, view: TextView, token: Any) {
        if (!enabled()) return
        val message = messageOf(args)
        val isSend = message != null && intOf(Reflect.read(message, fieldOf(message, "field_isSend"))) == 1
        val content = message?.let { Reflect.read(it, fieldOf(it, "field_content")) as? String }
        val talker = message?.let { Reflect.read(it, fieldOf(it, "field_talker")) as? String }
        val prefix = ChatBinding.senderPrefix(content)
        val self = selfWxid()
        val sender = resolveSender(args, message, prefix, self)
        val inRoom = ChatBinding.isRoomTalker(talker) || prefix.isNotEmpty()
        runOnMain {
            if (bindTokens[view] !== token) return@runOnMain
            clear(view)
            if (!enabled() || isSend || !inRoom || sender.isEmpty() || sender == self) return@runOnMain
            val original = SpannedString.valueOf(view.text ?: "")
            if (original.isBlank()) return@runOnMain
            applyTail(view, original, sender, token)
        }
    }

    private fun resolveSender(
            args: List<Any?>,
            message: Any?,
            prefix: String,
            self: String
    ): String {
        if (prefix.isNotEmpty() && valid(prefix, self)) return prefix
        if (message != null) {
            for (name in SENDER_FIELDS) {
                val value = Reflect.read(message, fieldOf(message, name)) as? String
                if (!value.isNullOrBlank() && valid(value, self)) return value
            }
        }
        for (arg in args) {
            if (arg is String && valid(arg, self)) return arg
        }
        return ""
    }

    private fun valid(candidate: String, self: String): Boolean {
        if (candidate.isEmpty() || candidate == self) return false
        if (candidate.length > 80 || candidate.contains('@') || candidate.any { it.isWhitespace() }) return false
        if (candidate.endsWith("@chatroom") || candidate.endsWith("@im.chatroom")) return false
        if (candidate.all { it.isDigit() }) return false
        return true
    }

    private fun applyTail(view: TextView, original: CharSequence, sender: String, token: Any) {
        if (bindTokens[view] !== token) return
        if (!enabled()) {
            clear(view)
            return
        }
        val raw = try {
            cache?.getString(sender, null)
        } catch (_: Throwable) {
            null
        }
        val suffix = RealNameTailLogic.nicknameSuffix(original, raw, enabled(), style())
        val applied = if (suffix.isEmpty()) original else decorate(original, suffix)
        if (!enabled() || bindTokens[view] !== token) {
            clear(view)
            return
        }
        val needsSet = !TextUtils.equals(view.text, applied)
        if (needsSet) view.text = applied
        bound[view] = Bound(original, sender, applied, view.text, token)
    }

    private fun decorate(original: CharSequence, suffix: String): CharSequence {
        val builder = SpannableStringBuilder(original)
        val start = builder.length
        builder.append(suffix)
        if (original is Spanned) {
            for (span in original.getSpans(0, original.length, Any::class.java)) {
                val spanStart = original.getSpanStart(span)
                val spanEnd = original.getSpanEnd(span)
                if (spanStart != 0 || spanEnd != original.length) continue
                when (span) {
                    is AbsoluteSizeSpan -> builder.setSpan(
                            AbsoluteSizeSpan(span.size, span.dip), start, builder.length,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    is RelativeSizeSpan -> builder.setSpan(
                            RelativeSizeSpan(span.sizeChange), start, builder.length,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
            }
        }
        return SpannedString(builder)
    }

    private fun isDisplayed(view: TextView, entry: Bound): Boolean =
            RealNameTailLogic.ownsNicknameText(view.text, entry.displayed, entry.applied)

    private fun restore(view: TextView, entry: Bound) {
        if (entry.original.length != entry.applied.length && isDisplayed(view, entry)) {
            view.text = entry.original
        }
    }

    private fun clear(view: TextView) {
        val existing = bound.remove(view) ?: return
        restore(view, existing)
    }

    /** 缓存变化后只刷新仍绑定同一成员、同一文本实例的昵称。 */
    fun applyForSender(wxid: String) {
        runOnMain {
            if (!enabled()) {
                onDisabled()
                return@runOnMain
            }
            val snapshot = synchronized(bound) { bound.entries.map { it.key to it.value } }
            for ((view, entry) in snapshot) {
                if (entry.sender != wxid || bound[view] !== entry) continue
                if (bindTokens[view] !== entry.token) continue
                if (!isDisplayed(view, entry)) {
                    bound.remove(view)
                    continue
                }
                applyTail(view, entry.original, wxid, entry.token)
            }
        }
    }

    /** 装饰或替换配置变化后刷新所有仍绑定当前昵称的文本。 */
    fun refreshAll() {
        runOnMain {
            if (!enabled()) {
                onDisabled()
                return@runOnMain
            }
            val snapshot = synchronized(bound) { bound.entries.map { it.key to it.value } }
            for ((view, entry) in snapshot) {
                if (bound[view] !== entry || bindTokens[view] !== entry.token) continue
                if (!isDisplayed(view, entry)) {
                    bound.remove(view)
                    continue
                }
                applyTail(view, entry.original, entry.sender, entry.token)
            }
        }
    }

    /** 开关关闭：作废排队绑定并恢复本功能追加过的昵称。 */
    fun onDisabled() {
        bindTokens.clear()
        runOnMain {
            val snapshot = synchronized(bound) { bound.entries.map { it.key to it.value } }
            for ((view, entry) in snapshot) {
                if (bindTokens[view] === entry.token || bound[view] !== entry) continue
                clear(view)
            }
        }
    }

    private fun runOnMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action() else main.post { action() }
    }

    private fun userTextView(holder: Any): TextView? {
        val clazz = holder.javaClass
        viewFields[clazz]?.let { field ->
            val value = Reflect.read(holder, field)
            if (value is TextView) return value
        }
        var type: Class<*>? = clazz
        var fallback: Field? = null
        while (type != null && type != Any::class.java) {
            for (field in type.declaredFields) {
                if (field.type != TextView::class.java && !TextView::class.java.isAssignableFrom(field.type)) continue
                val lower = field.name.lowercase()
                if (field.name == "userTV" || field.name == "brc" ||
                        "user" in lower || "nick" in lower) {
                    field.isAccessible = true
                    val value = Reflect.read(holder, field)
                    if (value is TextView) {
                        viewFields[clazz] = field
                        return value
                    }
                    if (fallback == null) fallback = field
                }
            }
            type = type.superclass
        }
        val field = fallback ?: return null
        field.isAccessible = true
        viewFields[clazz] = field
        return Reflect.read(holder, field) as? TextView
    }

    private fun messageOf(args: List<Any?>): Any? {
        for (arg in args) {
            if (arg == null || arg is String || arg is Number || arg is Boolean) continue
            val clazz = arg.javaClass
            if (type(clazz, "field_talker") != null || type(clazz, "field_content") != null) return arg
        }
        val third = args.getOrNull(2)
        return if (third == null || third is String || third is Number || third is Boolean) null else third
    }

    private fun fieldOf(target: Any, name: String): Field? = type(target.javaClass, name)

    private fun type(clazz: Class<*>, name: String): Field? {
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            try {
                val field = current.getDeclaredField(name)
                field.isAccessible = true
                return field
            } catch (_: Throwable) {
                current = current.superclass
            }
        }
        return null
    }

    private fun intOf(value: Any?): Int = when (value) {
        is Number -> value.toInt()
        is Boolean -> if (value) 1 else 0
        else -> 0
    }

    private companion object {
        const val TAG = "X/RealNameTail"
        val SENDER_FIELDS = arrayOf("field_fromUsername", "field_sender", "field_from")
    }
}
