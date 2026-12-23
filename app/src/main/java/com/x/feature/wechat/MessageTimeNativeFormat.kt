package com.x.feature.wechat

import android.content.Context
import com.x.feature.FeatureContext
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.ArrayDeque
import java.util.LinkedHashMap

/** 微信聊天时间条的原生调用与样式参数。 */
internal class MessageTimeNativeFormat private constructor(private val methods: List<Method>) {

    internal class Binding private constructor(
            val profile: MessageTimeFormatProfile?,
            val detail: MessageTimeDetailFormat?,
            context: Context,
            val formatKey: String
    ) {
        constructor(profile: MessageTimeFormatProfile, context: Context) : this(
                profile, null, context, formatKeyOf(profile))

        internal constructor(detail: MessageTimeDetailFormat, context: Context) : this(
                null, detail, context, DETAIL_FORMAT_KEY)

        private val owner = WeakReference(context)
        val context: Context? get() = owner.get()

        fun sameFormat(other: Binding): Boolean {
            val owner = context ?: return false
            return profile == other.profile && detail == other.detail && owner === other.context
        }

        companion object {
            const val DETAIL_FORMAT_KEY = "detail"

            fun formatKeyOf(profile: MessageTimeFormatProfile): String =
                    "p${profile.entry}:" + profile.flags.joinToString("") { if (it) "1" else "0" }
        }
    }

    internal data class CaptureResult(val binding: Binding?, val canReusePrevious: Boolean)

    private val periodMethod: Method? by lazy { findPeriodMethod(Long::class.javaPrimitiveType!!) }
    private val periodHourMethod: Method? by lazy { findPeriodMethod(Int::class.javaPrimitiveType!!) }

    private val capture = MessageTimeCaptureStack()
    private val replaying = ThreadLocal<Boolean>()
    private val callDepth = ThreadLocal<Int>()
    private val cacheLock = Any()
    private val recentCalls = object : LinkedHashMap<Long, ArrayDeque<CachedCall>>(MAX_RECENT_MILLIS, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ArrayDeque<CachedCall>>?): Boolean =
                size > MAX_RECENT_MILLIS
    }
    private val defaultProfile: MessageTimeFormatProfile? by lazy {
        val index = methods.indexOfFirst { method ->
            val types = method.parameterTypes
            types.size == 4 && types[0] == Context::class.java &&
                    types[1] == Long::class.javaPrimitiveType &&
                    types[2] == Boolean::class.javaPrimitiveType &&
                    types[3] == Boolean::class.javaPrimitiveType
        }
        if (index >= 0) MessageTimeFormatProfile(index, listOf(false, false)) else null
    }

    fun beginCapture(): () -> Unit = capture.begin()

    fun endCapture(originalMillis: Long, nativeText: CharSequence): CaptureResult {
        val current = capture.end() ?: return CaptureResult(null, false)
        if (current.overflow) return CaptureResult(null, false)
        val canReusePrevious = !current.hadCalls
        val call = MessageTimeEditLogic.capturedCall(originalMillis, nativeText, current.calls)
        if (call == null) return CaptureResult(cachedBinding(originalMillis, nativeText), canReusePrevious)
        val context = current.contexts.getOrNull(call.contextIndex) ?: return CaptureResult(null, false)
        return CaptureResult(Binding(call.profile, context), false)
    }

    /** 绑定前预计算或其它线程产生的原生时间文本，也按毫秒和文本供后续绑定复用。 */
    internal fun rememberCall(millis: Long, text: CharSequence, profile: MessageTimeFormatProfile,
                              depth: Int, context: Context) {
        synchronized(cacheLock) {
            val calls = recentCalls.getOrPut(millis) { ArrayDeque() }
            calls.addLast(CachedCall(text.toString(), profile, depth, context))
            while (calls.size > MAX_CALLS_PER_MILLIS) calls.removeFirst()
        }
    }

    /** 未捕获到具体调用时，用聊天时间条的默认原生格式回放。 */
    fun defaultBinding(context: Context?): Binding? {
        val profile = defaultProfile ?: return null
        val owner = context ?: return null
        return Binding(profile, owner)
    }

    /** 原生时间条处于详情态时的格式绑定。 */
    fun detailBinding(context: Context?): Binding? {
        val owner = context ?: return null
        return Binding(MessageTimeDetailFormat, owner)
    }

    private fun cachedBinding(millis: Long, text: CharSequence): Binding? {
        val target = text.toString()
        val candidates = synchronized(cacheLock) {
            recentCalls[millis]?.mapNotNull { call ->
                val owner = call.context ?: return@mapNotNull null
                if (call.text == target) call to owner else null
            }?.toList()
        } ?: return null
        val depth = candidates.minOfOrNull { it.first.depth } ?: return null
        val unique = ArrayList<Pair<MessageTimeFormatProfile, Context>>(2)
        for (candidate in candidates) {
            if (candidate.first.depth != depth) continue
            val profile = candidate.first.profile
            val owner = candidate.second
            if (unique.none { it.first == profile && it.second === owner }) unique.add(profile to owner)
        }
        val chosen = unique.singleOrNull() ?: return null
        return Binding(chosen.first, chosen.second)
    }

    fun format(millis: Long, binding: Binding): CharSequence? {
        val context = binding.context ?: return null
        if (binding.detail != null) {
            return MessageTimeDetailFormatter.format(millis, context) { owner, hour ->
                periodText(owner, hour)
            }
        }
        val profile = binding.profile ?: return null
        return MessageTimeEditLogic.format(millis, profile) native@ { time, mode ->
            val method = methods.getOrNull(mode.entry) ?: return@native null
            val wasReplaying = replaying.get()
            replaying.set(true)
            try {
                method.invoke(null, context, time, *mode.flags.toTypedArray()) as? CharSequence
            } finally {
                if (wasReplaying == null) replaying.remove() else replaying.set(wasReplaying)
            }
        }
    }

    private fun findPeriodMethod(paramType: Class<*>): Method? {
        val owner = methods.firstOrNull()?.declaringClass ?: return null
        return owner.declaredMethods.firstOrNull { method ->
            val types = method.parameterTypes
            Modifier.isStatic(method.modifiers) &&
                    method.returnType == CharSequence::class.java &&
                    types.size == 2 && types[0] == Context::class.java && types[1] == paramType
        }?.also { it.isAccessible = true }
    }

    private fun periodText(context: Context, hour: Int): String {
        val longMethod = periodMethod
        val method = longMethod ?: periodHourMethod ?: return ""
        val arg: Any = if (method === longMethod) hour * ONE_HOUR_MILLIS else hour
        return runCatching { method.invoke(null, context, arg)?.toString().orEmpty() }
                .getOrDefault("")
    }

    private fun install(context: FeatureContext): Boolean {
        var installed = false
        methods.forEachIndexed { index, method ->
            val handle = context.hooks.optionalHook(method, XposedInterface.Hooker { chain ->
                if (replaying.get() == true) return@Hooker chain.proceed()
                val depth = callDepth.get() ?: 0
                callDepth.set(depth + 1)
                try {
                    val current = capture.current
                    val active = current != null && !current.overflow
                    var captureDepth = 0
                    if (active) {
                        current.hadCalls = true
                        captureDepth = current.depth++
                    }
                    try {
                        val args = chain.getArgs()
                        val result = chain.proceed()
                        val owner = args.getOrNull(0) as? Context
                        val millis = args.getOrNull(1) as? Long
                        val text = result as? CharSequence
                        if (owner != null && millis != null && text != null) {
                            val profile = MessageTimeFormatProfile(index, args.drop(2).map { it as Boolean })
                            if (active) {
                                if (current.calls.size >= 64) current.overflow = true
                                else {
                                    var contextIndex = current.contexts.indexOfFirst { it === owner }
                                    if (contextIndex < 0) {
                                        contextIndex = current.contexts.size
                                        current.contexts.add(owner)
                                    }
                                    current.calls.add(MessageTimeFormatCall(millis, text.toString(),
                                            profile, captureDepth, contextIndex))
                                }
                            }
                            rememberCall(millis, text, profile, depth, owner)
                        }
                        result
                    } finally {
                        if (active) current.depth--
                    }
                } finally {
                    if (depth == 0) callDepth.remove() else callDepth.set(depth)
                }
            }, "x.message_time.native.$index")
            if (handle != null) installed = true
        }
        return installed
    }

    companion object {
        private const val MAX_RECENT_MILLIS = 256
        private const val MAX_CALLS_PER_MILLIS = 8
        private const val ONE_HOUR_MILLIS = 3_600_000L

        class CachedCall(val text: String, val profile: MessageTimeFormatProfile, val depth: Int, context: Context) {
            private val owner = WeakReference(context)
            val context: Context? get() = owner.get()
        }

        fun resolve(context: FeatureContext): MessageTimeNativeFormat? {
            val entry = context.target("chat_time_format") ?: return null
            if (!accepts(entry) || entry.parameterCount != 4) return null
            return runCatching {
                val methods = (listOf(entry) + entry.declaringClass.declaredMethods.filter(::accepts))
                        .distinct().onEach { it.isAccessible = true }
                MessageTimeNativeFormat(methods).takeIf { it.install(context) }
            }.getOrNull()
        }

        private fun accepts(method: Method): Boolean {
            val args = method.parameterTypes
            return Modifier.isStatic(method.modifiers) &&
                    CharSequence::class.java.isAssignableFrom(method.returnType) && args.size in 2..4 &&
                    args[0] == Context::class.java && args[1] == Long::class.javaPrimitiveType &&
                    args.drop(2).all { it == Boolean::class.javaPrimitiveType }
        }
    }
}

/** 消息绑定的逐线程捕获栈与配对清理。 */
internal class MessageTimeCaptureStack {
    class Capture {
        var depth = 0
        var overflow = false
        var hadCalls = false
        val contexts = ArrayList<Context>()
        val calls = ArrayList<MessageTimeFormatCall>()
    }

    private val captures = ThreadLocal<ArrayDeque<Capture>>()

    val current: Capture? get() = captures.get()?.peekLast()

    fun begin(): () -> Unit {
        val frame = Capture()
        val stack = captures.get() ?: ArrayDeque<Capture>().also { captures.set(it) }
        stack.addLast(frame)
        return {
            stack.remove(frame)
            if (stack.isEmpty() && captures.get() === stack) captures.remove()
        }
    }

    fun end(): Capture? {
        val stack = captures.get() ?: return null
        val frame = stack.pollLast()
        if (stack.isEmpty()) captures.remove()
        return frame
    }
}

/** 原生格式化入口与原样保留的布尔参数。 */
internal data class MessageTimeFormatProfile(val entry: Int, val flags: List<Boolean>)

/** 本次宿主消息行绑定中的原生时间格式调用。 */
internal data class MessageTimeFormatCall(
        val originalMillis: Long,
        val nativeText: String,
        val profile: MessageTimeFormatProfile,
        val depth: Int = 0,
        val contextIndex: Int = 0
)
