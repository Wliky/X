package com.x.feature.wechat

import com.x.config.XConfig
import com.x.core.MethodDescriptor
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "X/CallMedia"

/** 解除通话限制：通话时也能发语音、看视频。 */
class CallMediaLimitFeature : Feature {

    /** 功能元数据。 */
    override val spec: FeatureSpec = FeatureRegistry.find("call_media_limit")!!

    /** 安装通话占用、状态缓存清理与语音播放窗口钩子。 */
    override fun install(context: FeatureContext) {
        val occupyMethods = (context.targetList("call_media_voice_occupied") +
                context.targetList("call_media_multitalk_occupied") +
                context.targetList("call_media_appbrand_occupied"))
                .filter(CallMediaLogic::isOccupyMethod).distinct() +
                context.targetList("call_media_phone_occupied").filter(CallMediaLogic::isPhoneMethod)
        val guards = listOf("call_media_voice_guard", "call_media_record_guard", "call_media_video_guard")
                .flatMap(context::targetList).distinct()
        if (occupyMethods.isEmpty() && guards.isEmpty()) {
            XLog.w(TAG, "通话限制锚点未命中，功能不可用")
            FeatureCapability.runtimeFailure(spec.id, "通话限制锚点未命中", required = true)
            return
        }
        val config = context.config
        val diagnostics = context.diagnostics
        val id = spec.id
        var installed = 0
        if (occupyMethods.isNotEmpty()) {
            var index = 0
            for (method in occupyMethods) {
                val handle = context.hooks.hook(
                        method,
                        XposedInterface.Hooker { chain ->
                            val enabled = FeatureSwitch.on(
                                    config,
                                    XConfig.KEY_CALL_MEDIA_LIMIT,
                                    XConfig.DEFAULT_CALL_MEDIA_LIMIT
                            )
                            CallMediaLogic.reportJudgement(method, enabled)
                            if (CallMediaLogic.shouldBypass(enabled)) {
                                CallMediaLogic.reportOnce(diagnostics, id)
                                false
                            } else {
                                chain.proceed()
                            }
                        },
                        "x.call_media.occupy." + index++
                )
                if (handle != null) installed++
            }
        }
        val voipInstalled = CallMediaLogic.installVoipEventHook(context)
        var guardInstalled = 0
        for (guard in guards) {
            val handle = context.hooks.hook(
                    guard,
                    XposedInterface.Hooker { chain ->
                        if (!FeatureSwitch.on(
                                        config,
                                        XConfig.KEY_CALL_MEDIA_LIMIT,
                                        XConfig.DEFAULT_CALL_MEDIA_LIMIT
                                )) {
                            chain.proceed()
                        } else {
                            CallMediaLogic.reportGuard(guard)
                            CallMediaLogic.withVoiceWindow { chain.proceed() }
                        }
                    },
                    "x.call_media.guard." + MethodDescriptor.of(guard)
            )
            if (handle != null) guardInstalled++
        }
        if (installed + guardInstalled > 0) FeatureCapability.clearRuntime(spec.id, "通话限制")
        else FeatureCapability.runtimeFailure(spec.id, "通话限制钩子未安装", required = true)
        if (voipInstalled) FeatureCapability.clearRuntime(spec.id, "通话状态事件")
        else if (CallMediaLogic.voipEventAvailable(context)) {
            FeatureCapability.runtimeFailure(spec.id, "通话状态事件未接管")
        }
        XLog.i(
                TAG,
                "通话限制接管: 判定=" + installed +
                        " 缓存清理=" + (if (voipInstalled) "已装" else "未装") +
                        " 语音窗口=" + guardInstalled +
                        " 定位判定=" + occupyMethods.size
        )
    }
}

/** 通话占用状态处理。 */
object CallMediaLogic {

    private const val VOIP_EVENT_CLASS =
            "com.tencent.mm.autogen.events.VoipCheckIsDeviceUsingEvent"

    /** 语音播放窗口深度，只有窗口内才清理事件缓存，不影响真通话状态。 */
    private val VOICE_WINDOW = ThreadLocal.withInitial { 0 }

    private val VOIP_RESULT_FIELDS = ConcurrentHashMap<Class<*>, List<Field>>()

    private val REPORTED = AtomicBoolean()

    /** 开关打开就放行所有占用判定：通话中发语音、播放、语音转文字都不再被拦。 */
    fun shouldBypass(enabled: Boolean): Boolean = enabled

    /** 调用点是否落在已定位的聊天媒体入口内，只用于日志定位。 */
    fun inVoiceWindow(): Boolean = (VOICE_WINDOW.get() ?: 0) > 0

    /** 每种判定方法在每种状态下只记一次，用来定位真正拦住录音的调用。 */
    private val JUDGED = ConcurrentHashMap.newKeySet<String>()

    /** 记录占用判定的调用点，附上是否落在语音入口内。 */
    fun reportJudgement(method: Method, enabled: Boolean) {
        val windowed = inVoiceWindow()
        val key = MethodDescriptor.of(method) + "|" + enabled + "|" + windowed
        if (JUDGED.add(key)) {
            XLog.i(TAG, "占用判定：开关=$enabled 窗口=$windowed 放行=$enabled " + MethodDescriptor.of(method))
        }
    }

    /** 记录语音窗口由哪个入口打开。 */
    fun reportGuard(method: Method) {
        val key = "guard|" + MethodDescriptor.of(method)
        if (JUDGED.add(key)) XLog.i(TAG, "语音窗口入口：" + MethodDescriptor.of(method))
    }

    /** 首次拦截上报。 */
    fun reportOnce(diagnostics: android.content.SharedPreferences?, id: String) {
        if (REPORTED.compareAndSet(false, true)) {
            XDiagnostics.hit(diagnostics, id)
            XLog.i(TAG, "首次拦截通话占用判定")
        }
    }

    /** 在语音播放窗口内执行，结束后恢复深度。 */
    fun <T> withVoiceWindow(block: () -> T): T {
        val depth = VOICE_WINDOW.get() ?: 0
        VOICE_WINDOW.set(depth + 1)
        try {
            return block()
        } finally {
            if (depth <= 0) VOICE_WINDOW.remove() else VOICE_WINDOW.set(depth)
        }
    }

    /** 通话状态事件类是否存在。 */
    fun voipEventAvailable(context: FeatureContext): Boolean =
            Reflect.classOf(VOIP_EVENT_CLASS, context.loader) != null

    /**
     * 通话状态事件里带着一份"设备是否被占用"的结果对象，微信后续读它而不再调用
     * 占用判定，所以派发结束后要把其中的布尔字段清掉。
     */
    fun installVoipEventHook(context: FeatureContext): Boolean {
        val eventClass = Reflect.classOf(VOIP_EVENT_CLASS, context.loader)
        if (eventClass == null) {
            XLog.w(TAG, "通话状态事件类缺失，跳过缓存清理")
            return false
        }
        val dispatch = eventDispatch(eventClass)
        if (dispatch == null) {
            XLog.w(TAG, "通话状态事件派发方法缺失，跳过缓存清理")
            return false
        }
        val resultField = eventResult(eventClass)
        if (resultField == null) {
            XLog.w(TAG, "通话状态事件结果字段缺失，跳过缓存清理")
            return false
        }
        val hooked = try {
            context.hooks.hook(
                    dispatch,
                    XposedInterface.Hooker { chain ->
                        val result = chain.proceed()
                        try {
                            if (eventClass.isInstance(chain.getThisObject()) && shouldBypass(FeatureSwitch.on(
                                            context.config, XConfig.KEY_CALL_MEDIA_LIMIT, XConfig.DEFAULT_CALL_MEDIA_LIMIT))) {
                                clearVoipResult(chain.getThisObject(), resultField)
                            }
                        } catch (t: Throwable) {
                            XLog.w(TAG, "清理通话状态结果失败：" + t.message)
                        }
                        result
                    },
                    "x.call_media.voip_event"
            ) != null
        } catch (t: Throwable) {
            XLog.w(TAG, "通话状态事件钩子安装失败：" + t.message)
            false
        }
        installEventOrigin(context, eventClass)
        return hooked
    }

    /** 记录是谁发起了「设备是否被占用」查询，用来找出转文字等还没覆盖的入口。 */
    private fun installEventOrigin(context: FeatureContext, eventClass: Class<*>) {
        val ctor = eventClass.declaredConstructors.firstOrNull { it.parameterTypes.isEmpty() } ?: return
        try {
            context.hooks.hook(
                    ctor,
                    XposedInterface.Hooker { chain ->
                        val result = chain.proceed()
                        reportEventOrigin()
                        result
                    },
                    "x.call_media.voip_event_origin"
            )
        } catch (t: Throwable) {
            XLog.w(TAG, "占用查询来源钩子安装失败：" + t.message)
        }
    }

    private val ORIGINS = java.util.concurrent.atomic.AtomicInteger()

    /** 只记前 6 次来源，避免通话中刷屏。 */
    fun reportEventOrigin() {
        if (ORIGINS.incrementAndGet() > 6) return
        val frames = Thread.currentThread().stackTrace
                .filter { frame ->
                    val name = frame.className
                    !name.startsWith("com.x.") && !name.startsWith("io.github.libxposed") &&
                            !name.startsWith("de.robv") && !name.startsWith("java.lang.Thread") &&
                            !name.startsWith("dalvik.") && !name.startsWith("VMStack") &&
                            !(name.indexOf('.') < 0 && name.length <= 2)
                }
                .take(8)
                .joinToString(" <- ") { it.className.substringAfterLast('.') + "#" + it.methodName }
        XLog.i(TAG, "占用查询来源：$frames")
    }

    internal fun eventDispatch(type: Class<*>): Method? = declaredMethods(type).filter {
        !Modifier.isStatic(it.modifiers) && it.parameterTypes.isEmpty() && Reflect.isBoolean(it)
    }.distinctBy { it.name + it.parameterTypes.joinToString { p -> p.name } }.singleOrNull()

    internal fun eventResult(type: Class<*>): Field? = type.declaredFields.filter { field ->
        !Modifier.isStatic(field.modifiers) && !field.type.isPrimitive &&
                field.type.declaredFields.any { !Modifier.isStatic(it.modifiers) &&
                        (it.type == Boolean::class.javaPrimitiveType || it.type == Boolean::class.javaObjectType) }
    }.singleOrNull()

    private fun clearVoipResult(event: Any?, resultField: Field?) {
        if (event == null || resultField == null) return
        val result = Reflect.read(event, resultField) ?: return
        val fields = VOIP_RESULT_FIELDS.computeIfAbsent(result.javaClass) { type ->
            type.declaredFields.filter {
                !Modifier.isStatic(it.modifiers) &&
                        (it.type == Boolean::class.javaPrimitiveType ||
                                it.type == Boolean::class.javaObjectType)
            }
        }
        if (fields.isEmpty()) {
            XLog.w(TAG, "通话状态结果里没有布尔字段：" + result.javaClass.name)
            return
        }
        for (field in fields) {
            try {
                field.isAccessible = true
                field.set(result, false)
            } catch (t: Throwable) {
                XLog.w(TAG, "改写通话状态结果失败：" + field.name + " " + t.message)
            }
        }
    }

    /** 沿继承链收集去重后的方法。 */
    fun declaredMethods(owner: Class<*>): List<Method> {
        val result = linkedMapOf<String, Method>()
        var current: Class<*>? = owner
        while (current != null && current != Any::class.java) {
            for (method in current.declaredMethods) {
                result.putIfAbsent(method.toGenericString(), method)
            }
            current = current.superclass
        }
        return result.values.toList()
    }

    /** 沿继承链收集去重后的字段，子类优先。 */
    fun declaredFields(owner: Class<*>): List<Field> {
        val result = linkedMapOf<String, Field>()
        var current: Class<*>? = owner
        while (current != null && current != Any::class.java) {
            for (field in current.declaredFields) {
                result.putIfAbsent(field.name, field)
            }
            current = current.superclass
        }
        return result.values.toList()
    }

    /** 占用判定：静态方法接收一个 Android Context 并返回布尔值。 */
    fun isOccupyMethod(method: Method): Boolean {
        val returnType = method.returnType
        return Modifier.isStatic(method.modifiers) &&
                !Modifier.isAbstract(method.modifiers) &&
                (returnType == java.lang.Boolean.TYPE ||
                        returnType == Boolean::class.javaObjectType) &&
                method.parameterTypes.contentEquals(arrayOf(android.content.Context::class.java))
    }

    /** 已定位系统电话状态的无参静态布尔入口。 */
    fun isPhoneMethod(method: Method): Boolean = Modifier.isStatic(method.modifiers) &&
            !Modifier.isAbstract(method.modifiers) && Reflect.isBoolean(method) &&
            method.parameterTypes.isEmpty()
}
