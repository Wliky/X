package com.x.feature.wechat

import android.content.SharedPreferences
import com.x.adapt.wechat.WeChatSymbols
import com.x.config.ConfigSource
import com.x.config.XConfig
import com.x.core.Reflect
import com.x.core.XLog
import com.x.diagnostics.FeatureCapability
import com.x.feature.Feature
import com.x.feature.FeatureContext
import com.x.feature.FeatureRuntime
import com.x.host.SelfAccount
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

private const val TAG = "X/WeChatStep"

/** 微信运动的本机计步、单次增加与自动增加。 */
class WeChatStepFeature : Feature {
    override val spec = WeChatFeatures.WECHAT_STEP
    private lateinit var runtime: WeChatStepRuntime

    internal companion object {
        fun current(): WeChatStepRuntime? =
                (FeatureRuntime.find(WeChatFeatures.WECHAT_STEP.id) as? WeChatStepFeature)?.runtime
    }

    override fun onConfigChanged(featureId: String, enabled: Boolean) = runtime.settingsChanged()

    override fun onAppearanceChanged(featureId: String) = runtime.settingsChanged()

    override fun install(context: FeatureContext) {
        val upload = requireNotNull(context.target("wechat_step_upload")?.takeIf {
            it.parameterTypes.contentEquals(arrayOf(java.lang.Long.TYPE)) &&
                    it.returnType == java.lang.Boolean.TYPE && !Modifier.isStatic(it.modifiers)
        }) { "步数上传接口不可用" }
        val today = context.target("wechat_step_today")?.takeIf {
            it.parameterCount == 0 && it.returnType == java.lang.Long.TYPE && !Modifier.isStatic(it.modifiers)
        }
        val service = context.targetClass("wechat_step_service")
        val reader = if (today == null || service == null) null else runCatching {
            WeChatStepReader(service, today) { WeChatSymbols.pluginService(context.loader, service) }
        }.getOrNull()
        if (reader == null) {
            XLog.w(TAG, "主动读取手机步数的接口暂不可用")
            FeatureCapability.runtimeFailure(spec.id, "步数读取接口不可用")
        } else {
            FeatureCapability.clearRuntime(spec.id, "步数读取接口")
        }
        val scene = context.targetClass("wechat_step_scene")?.let {
            Reflect.ctorOrNull(it, String::class.java, String::class.java, Integer.TYPE,
                    Integer.TYPE, Integer.TYPE, String::class.java, Integer.TYPE)
        }?.takeIf { runCatching { WeChatNetQueue.install(context) }.getOrDefault(false) }
        if (scene == null) {
            XLog.w(TAG, "步数即时提交接口暂不可用")
            FeatureCapability.runtimeFailure(spec.id, "步数提交接口不可用")
        } else {
            FeatureCapability.clearRuntime(spec.id, "步数提交接口")
        }
        val steps = WeChatStepRuntime(context.config, today,
                account = { SelfAccount.wxid(context.appContext) },
                store = { owner -> checkNotNull(context.dataPreferences("wechat_step:$owner")) },
                submit = { value, now -> scene != null && submit(scene, value, now) },
                resolveReader = { reader?.instance() })
        runtime = steps
        context.hooks.onRollback(steps::close)
        context.appContext?.let { app ->
            context.hooks.onRollback(SelfAccount.observe(app, steps::accountChanged))
        }
        context.hooks.hook(upload, XposedInterface.Hooker { chain ->
            val real = chain.getArg(0) as? Long ?: return@Hooker chain.proceed()
            val target = steps.prepare(chain.getThisObject(), real) ?: return@Hooker chain.proceed()
            val result = if (target.total == real) chain.proceed() else chain.proceed(arrayOf<Any?>(target.total))
            if (result == true) steps.submitted(target)
            result
        }, "x.wechat_step.upload")
        if (today != null) {
            context.hooks.optionalHook(today, XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                if (result is Long) steps.observe(chain.getThisObject(), result)
                result
            }, "x.wechat_step.today")
        }
    }

    private fun submit(scene: Constructor<*>, total: Long, now: Long): Boolean {
        if (!WeChatNetQueue.ready()) return false
        val zone = ZoneId.systemDefault()
        val start = Instant.ofEpochMilli(now).atZone(zone).toLocalDate().atStartOfDay(zone)
        val request = scene.newInstance("", "gh_43f2581f6fd6", start.toEpochSecond().toInt(),
                (now / 1000L).toInt(), total.toInt(), "", 1)
        return WeChatNetQueue.send(request)
    }
}

/** 通过微信运动服务取得当前账号的计步管理器。 */
internal class WeChatStepReader(
        serviceType: Class<*>, today: Method, private val service: () -> Any?
) {
    private val accessor = requireNotNull(serviceType.declaredMethods.singleOrNull {
        it.returnType == today.declaringClass && it.parameterCount == 0 &&
                !Modifier.isStatic(it.modifiers) && !it.isBridge && !it.isSynthetic
    }) { "计步管理器入口缺失或不唯一" }

    fun instance(): Any? {
        val current = service() ?: return null
        return Reflect.invoke(current, accessor)
    }
}

/** 每次确认只登记一次增量，微信同步和页面展示共用当日进度。 */
internal class WeChatStepRuntime(
        private val config: ConfigSource,
        private val today: Method?,
        private val account: () -> String,
        private val store: (String) -> SharedPreferences,
        private val submit: (Long, Long) -> Boolean,
        private val clock: () -> Long = System::currentTimeMillis,
        private val resolveReader: () -> Any? = { null }
) {
    data class Target(val owner: String, val day: Int, val total: Long)
    data class Snapshot(val owner: String = "", val progress: WeChatStepProgress = WeChatStepProgress(0),
                        val error: String = "")

    private val mutableSnapshot = MutableStateFlow(Snapshot())
    val snapshot = mutableSnapshot.asStateFlow()
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "X-Steps").apply { isDaemon = true } }
    private val reading = ThreadLocal<Boolean>()
    @Volatile private var reader: Pair<String, Any>? = null
    @Volatile private var closed = false

    private fun enabled() = !closed && FeatureSwitch.on(config, XConfig.KEY_WECHAT_STEP, XConfig.DEFAULT_WECHAT_STEP)

    private fun active(owner: String, day: Int) = !closed && owner.isNotBlank() &&
            owner == account() && WeChatStepMath.dayKey(clock()) == day

    @Synchronized
    fun accountChanged() {
        reader = null
        mutableSnapshot.value = Snapshot()
    }

    fun close() {
        closed = true
        worker.shutdownNow()
        accountChanged()
    }

    @Synchronized
    fun observe(instance: Any?, value: Long) {
        if (closed || reading.get() == true || value !in 0L..Int.MAX_VALUE) return
        val owner = account().ifBlank { return }
        if (instance != null && today?.declaringClass?.isInstance(instance) == true) reader = owner to instance
        val day = WeChatStepMath.dayKey(clock())
        val previous = mutableSnapshot.value
        val current = if (previous.owner == owner && previous.progress.day == day) previous.progress
                else WeChatStepProgress(day)
        mutableSnapshot.value = Snapshot(owner, current.observe(value))
    }

    private fun query(owner: String, day: Int): Long? {
        val method = today ?: return null
        if (!active(owner, day)) return null
        val receiver = runCatching { resolveReader() }.getOrNull()?.takeIf(method.declaringClass::isInstance)
                ?: reader?.takeIf { it.first == owner }?.second ?: return null
        if (!active(owner, day)) return null
        reading.set(true)
        return try {
            (Reflect.invoke(receiver, method) as? Long)?.takeIf { it in 0L..Int.MAX_VALUE }
        } finally {
            reading.remove()
        }
    }

    @Synchronized
    private fun update(owner: String, day: Int, transform: (WeChatStepProgress) -> WeChatStepProgress): WeChatStepProgress? {
        if (!active(owner, day)) return null
        val prefs = store(owner)
        val saved = WeChatStepProgress.read(prefs, day)
        val observed = snapshot.value.takeIf { it.owner == owner && it.progress.day == day }?.progress?.real
        val next = transform(saved.observe(observed))
        if (!active(owner, day)) return null
        if (next != saved) next.save(prefs)
        mutableSnapshot.value = Snapshot(owner, next)
        return next
    }

    fun refresh() {
        val owner = account()
        if (owner.isBlank()) return accountChanged()
        val day = WeChatStepMath.dayKey(clock())
        if (closed) return
        worker.execute {
            runCatching {
                val real = query(owner, day)
                update(owner, day) {
                    val current = it.observe(real)
                    if (enabled()) current.advance(WeChatStepMath.plan(config), clock()) else current
                }
            }.onFailure { failed(owner, day, it) }
        }
    }

    fun settingsChanged() {
        val owner = account()
        val now = clock()
        val day = WeChatStepMath.dayKey(now)
        if (closed || owner.isBlank()) return
        worker.execute {
            runCatching {
                val running = enabled() && WeChatStepMath.plan(config).increment > 0
                update(owner, day) { it.copy(cursor = if (running) now else 0L) }
            }.onFailure { failed(owner, day, it) }
        }
    }

    fun request(owner: String, day: Int, amount: Int) {
        if (amount > 0 && active(owner, day)) worker.execute { add(owner, day, amount) }
    }

    internal fun add(owner: String, day: Int, amount: Int) {
        if (amount !in 1..XConfig.MAX_WECHAT_STEP_BOOST || !enabled() || !active(owner, day)) return
        val real = query(owner, day)
        val now = clock()
        val progress = try {
            update(owner, day) {
                if (!enabled()) return@update it
                it.observe(real).advance(WeChatStepMath.plan(config), now).add(amount)
            }
        } catch (error: Exception) {
            return failed(owner, day, error)
        } ?: return
        val total = progress.total ?: return
        if (!enabled() || !active(owner, day)) return
        val accepted = runCatching { submit(total, now) }.onFailure {
            XLog.w(TAG, "步数提交失败：${XLog.errorType(it)}")
        }.getOrDefault(false)
        if (accepted) submitted(Target(owner, day, total))
    }

    fun prepare(instance: Any?, real: Long): Target? {
        if (real !in 0L..Int.MAX_VALUE) return null
        observe(instance, real)
        if (!enabled()) return null
        val owner = account()
        val now = clock()
        val day = WeChatStepMath.dayKey(now)
        return try {
            val progress = update(owner, day) { it.observe(real).advance(WeChatStepMath.plan(config), now) }
            progress?.total?.let { Target(owner, day, it) }
        } catch (error: Exception) {
            failed(owner, day, error)
            null
        }
    }

    fun submitted(target: Target) {
        runCatching {
            update(target.owner, target.day) { it.markSubmitted(target.total) }
        }.onFailure { failed(target.owner, target.day, it) }
    }

    @Synchronized
    private fun failed(owner: String, day: Int, error: Throwable) {
        XLog.w(TAG, "步数记录失败：${XLog.errorType(error)}")
        if (!active(owner, day)) return
        val current = snapshot.value.takeIf { it.owner == owner && it.progress.day == day }
        mutableSnapshot.value = Snapshot(owner, current?.progress ?: WeChatStepProgress(day), "步数读写失败，请重试")
    }
}
