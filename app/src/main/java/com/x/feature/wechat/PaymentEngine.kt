package com.x.feature.wechat

import android.os.SystemClock
import com.x.core.XLog
import com.x.data.PaymentLedger
import com.x.diagnostics.XDiagnostics
import com.x.feature.FeatureContext
import com.x.feature.FeatureSpec
import com.x.host.SelfAccount
import io.github.libxposed.api.XposedInterface
import org.json.JSONObject
import java.lang.reflect.Method
import java.util.IdentityHashMap
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.ScheduledFuture

/** 支付请求的账号、消息时间与生命周期。 */
internal data class PaymentTask(val owner: String, val id: String, val talker: String, val sender: String,
                                val arrived: Long, val arrivalLag: Long?, val epoch: Long, val isSend: Int)

/** 钱包分组共用的延迟、队列等待、回调关联与统计。 */
internal class PaymentEngine(private val context: FeatureContext, private val spec: FeatureSpec, private val kind: PaymentKind) {
    private val app = requireNotNull(context.appContext)
    private val ledger = PaymentLedger(app)
    private val worker = ScheduledThreadPoolExecutor(1) { Thread(it, "X-Payment-${kind.name}").apply { isDaemon = true } }
            .apply { removeOnCancelPolicy = true }
    private val epoch = AtomicLong()
    private val active = HashMap<String, PaymentTask>()
    private val delayed = HashMap<PaymentTask, ScheduledFuture<*>>()
    private var statusWrite: ScheduledFuture<*>? = null
    private val account = AtomicReference(SelfAccount.wxid(app))
    private class Pending(val task: PaymentTask, val stage: String, val started: Long,
                          val done: (Int, JSONObject?) -> Unit) {
        @Volatile var timeout: ScheduledFuture<*>? = null
    }
    private val pending = IdentityHashMap<Any, Pending>()

    init {
        check(WeChatNetQueue.install(context)) { "微信网络队列未就绪" }
        val stop = SelfAccount.observe(app) {
            val owner = SelfAccount.wxid(app)
            if (account.getAndSet(owner) != owner) {
                cancelWaiting()
                worker.execute {
                    active.entries.removeAll { it.value.owner != owner }
                    synchronized(pending) {
                        pending.entries.removeAll {
                            (it.value.task.owner != owner).also { stale -> if (stale) it.value.timeout?.cancel(false) }
                        }
                    }
                }
            }
        }
        context.hooks.onRollback { stop(); worker.shutdownNow(); synchronized(pending) { pending.clear() } }
    }

    fun observe(onMessage: (ChatBinding.MessageInfo) -> Unit) {
        MessageInsertObserver.subscribe(context, spec.id) { info ->
            if (PaymentPolicy.acceptsCard(info.type, info.isSend, kind, PaymentPolicy.grabSelf(context.config)) &&
                    FeatureSwitch.on(context.config, spec.configKey, false)) onMessage(info)
        }
    }

    fun enqueue(id: String, message: ChatBinding.MessageInfo, sender: String, owner: String = SelfAccount.wxid(app), action: (PaymentTask) -> Unit) {
        val task = PaymentTask(owner, id, message.talker.orEmpty(), sender, SystemClock.elapsedRealtime(),
                message.createTimeMillis.takeIf { it > 0 }?.let { (System.currentTimeMillis() - it).coerceAtLeast(0) }, epoch.get(), message.isSend)
        worker.execute {
            if (task.owner.isBlank() || !allowed(task) || active.containsKey(key(task))) return@execute
            if (runCatching { ledger.contains(task.owner, kind, task.id) }.getOrElse {
                        XLog.w("X/Payment", "收款统计暂不可用，未发送自动领取请求"); return@execute
                    }) return@execute
            active[key(task)] = task
            val delay = PaymentPolicy.delay(context.config.getString(kind.delay, "0"))
            report(task, "消息已入库；自定义延迟 ${delay}ms")
            val remaining = PaymentPolicy.remainingDelay(delay, SystemClock.elapsedRealtime() - task.arrived)
            if (remaining == 0L) guarded(task) { action(task) }
            else delayed[task] = worker.schedule({ delayed.remove(task); guarded(task) { action(task) } }, remaining, TimeUnit.MILLISECONDS)
        }
    }

    fun hook(method: Method, id: String, required: Boolean = true): Boolean {
        check(RedPacketSignature.isNetEnd(method)) { "支付回调签名不匹配" }
        val hooker = XposedInterface.Hooker { chain ->
            val request = chain.getThisObject()
            val result = chain.proceed()
            val callback = synchronized(pending) { pending.remove(request) }
            if (callback != null) {
                callback.timeout?.cancel(false)
                val args = chain.getArgs()
                val code = (args.getOrNull(0) as? Number)?.toInt() ?: -1
                val json = (args.getOrNull(2) as? JSONObject)?.let { runCatching { JSONObject(it.toString()) }.getOrNull() }
                worker.execute {
                    if (current(callback.task)) {
                        report(callback.task, "${callback.stage}回调 ${SystemClock.elapsedRealtime() - callback.started}ms，错误码 $code")
                        try { callback.done(code, json) }
                        catch (error: Exception) { fail(callback.task, "回调处理失败：${XLog.errorType(error)}") }
                    } else active.remove(key(callback.task), callback.task)
                }
            }
            result
        }
        return (if (required) context.hooks.hook(method, hooker, id) else context.hooks.optionalHook(method, hooker, id)) != null
    }

    fun send(task: PaymentTask, request: Any, stage: String, done: (Int, JSONObject?) -> Unit) {
        val deadline = SystemClock.elapsedRealtime() + 30_000
        fun dispatch() {
            guarded(task) {
                if (!WeChatNetQueue.ready()) {
                    if (SystemClock.elapsedRealtime() >= deadline) fail(task, "$stage：网络队列未就绪", service = true)
                    else delayed[task] = worker.schedule({ delayed.remove(task); dispatch() }, 100, TimeUnit.MILLISECONDS)
                    return@guarded
                }
                val callback = Pending(task, stage, SystemClock.elapsedRealtime(), done)
                synchronized(pending) { pending[request] = callback }
                val submitted = try { VoiceHostSend.onHost { allowed(task) && WeChatNetQueue.send(request) } }
                catch (error: Exception) {
                    synchronized(pending) { pending.remove(request) }
                    throw error
                }
                if (!submitted) {
                    synchronized(pending) { pending.remove(request) }
                    fail(task, "$stage：请求未提交", confirmed = allowed(task), service = true)
                } else {
                    report(task, "${stage}已提交，模块耗时 ${SystemClock.elapsedRealtime() - task.arrived}ms")
                    synchronized(pending) {
                        if (pending[request] === callback) callback.timeout = worker.schedule({
                            val expired = synchronized(pending) { if (pending[request] === callback) pending.remove(request) else null }
                            if (expired != null) fail(task, "$stage：30秒未确认结果，请在微信核对", confirmed = false)
                        }, 30, TimeUnit.SECONDS)
                    }
                }
            }
        }
        dispatch()
    }

    fun success(task: PaymentTask, fen: Long) {
        if (!current(task)) return
        if (fen <= 0) { fail(task, "收款响应金额无效", service = true); return }
        try {
            if (ledger.record(task.owner, kind, task.id, fen)) XDiagnostics.hit(context.diagnostics, spec.id)
            report(task, "领取成功，模块总耗时 ${SystemClock.elapsedRealtime() - task.arrived}ms")
        } finally { active.remove(key(task), task) }
    }

    fun fail(task: PaymentTask, reason: String, confirmed: Boolean = true, service: Boolean = false) {
        if (active.remove(key(task), task)) {
            if (confirmed) {
                if (service) XDiagnostics.serviceFailure(spec.id) else XDiagnostics.fail(spec.id)
                runCatching { ledger.failure(task.owner, kind, task.id) }
                        .onFailure { XLog.w("X/Payment", "失败统计保存失败") }
            }
            report(task, reason)
        }
    }

    fun allowed(task: PaymentTask): Boolean = PaymentPolicy.mayComplete(
            task.owner, task.epoch, SelfAccount.wxid(app), epoch.get(),
            FeatureSwitch.on(context.config, spec.configKey, false),
            PaymentPolicy.allows(context.config, kind, task.talker, task.sender, task.isSend))

    fun cancelWaiting() {
        epoch.incrementAndGet()
        if (!worker.isShutdown) worker.execute {
            val stale = delayed.filterKeys { it.epoch != epoch.get() }
            stale.forEach { (task, future) -> future.cancel(false); active.remove(key(task), task); delayed.remove(task) }
        }
    }

    private fun current(task: PaymentTask): Boolean = active[key(task)] === task && task.owner == SelfAccount.wxid(app)
    private fun key(task: PaymentTask): String = "${task.owner}:${task.id}"
    private fun guarded(task: PaymentTask, action: () -> Unit) {
        if (!current(task)) { active.remove(key(task), task); return }
        if (!allowed(task)) { fail(task, "账号、开关或名单已变化", confirmed = false); return }
        try { action() } catch (error: Exception) { fail(task, "支付处理失败：${XLog.errorType(error)}") }
    }
    private fun report(task: PaymentTask, value: String) {
        val text = value + (task.arrivalLag?.let { "；消息到入库间隔 ${it}ms" } ?: "")
        XLog.i("X/Payment/${kind.name}", text)
        statusWrite?.cancel(false)
        statusWrite = worker.schedule({
            try { ledger.status(task.owner, kind, text) }
            catch (_: Exception) { XLog.w("X/Payment", "运行记录保存失败") }
        }, 150, TimeUnit.MILLISECONDS)
    }
}
