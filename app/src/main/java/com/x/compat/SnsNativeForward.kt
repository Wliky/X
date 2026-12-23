package com.x.compat

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import com.x.feature.FeatureContext
import io.github.libxposed.api.XposedInterface
import java.util.UUID

/** 微信原生会话选择及转发页的启动与关闭通知。 */
internal object SnsNativeForward {
    private const val UI = "com.tencent.mm.ui.transmit.MsgRetransmitUI"
    private const val TOKEN = "x_sns_native_forward"
    private val main = Handler(Looper.getMainLooper())
    private class Pending(
        val token: String,
        val direct: Boolean,
        val valid: () -> Boolean,
        val closed: (SnsNativeForwardOutcome) -> Unit
    ) {
        val result = SnsNativeForwardResult()
    }
    private var pending: Pending? = null
    private var ready = false

    fun install(context: FeatureContext) {
        ready = false
        val app = context.appContext?.applicationContext as? Application ?: return
        val done = runCatching { context.target("sns_forward_done")?.apply { isAccessible = true } }
            .getOrNull() ?: return
        val method = runCatching {
            Class.forName(UI, false, context.loader).getDeclaredMethod("onActivityResult",
                    Integer.TYPE, Integer.TYPE, Intent::class.java).apply { isAccessible = true }
        }.getOrNull() ?: return
        if (context.hooks.hook(method, XposedInterface.Hooker { chain ->
            val activity = chain.getThisObject() as? Activity
            val token = activity?.intent?.getStringExtra(TOKEN)
            if (token == null) return@Hooker chain.proceed()
            val current = pending?.takeIf { token == it.token }
            val requestCode = (chain.args.getOrNull(0) as? Number)?.toInt()
            val allowed = current != null && runCatching { current.valid() }.getOrDefault(false)
            if (!allowed) {
                current?.result?.cancel()
                activity.finish()
                return@Hooker null
            }
            if (!current.direct && requestCode == 0 && !current.result.acceptSelection(
                            requestCode,
                            (chain.args.getOrNull(1) as? Number)?.toInt(),
                            (chain.args.getOrNull(2) as? Intent)?.getStringExtra("Select_Conv_User")
                        )) {
                activity.finish()
                return@Hooker null
            }
            chain.proceed()
        }, "x.sns_forward.native_result") == null) return
        if (context.hooks.hook(done, XposedInterface.Hooker { chain ->
            val activity = chain.getThisObject() as? Activity
            val current = pending?.takeIf { activity?.intent?.getStringExtra(TOKEN) == it.token }
            val result = chain.proceed()
            current?.result?.recordHostExit()
            result
        }, "x.sns_forward.native_done") == null) return
        val lifecycle = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) {
                val current = pending ?: return
                if (activity.javaClass.name != UI || activity.isChangingConfigurations ||
                        activity.intent?.getStringExtra(TOKEN) != current.token) return
                main.post { complete(current) }
            }
        }
        app.registerActivityLifecycleCallbacks(lifecycle)
        ready = true
        context.hooks.onRollback {
            ready = false
            cancel()
            app.unregisterActivityLifecycleCallbacks(lifecycle)
        }
    }

    fun requireReady() {
        check(ready) { "微信原生转发页不可用，未发送任何内容" }
    }

    fun start(
        activity: Activity,
        extras: Map<String, Any>,
        valid: () -> Boolean,
        closed: (SnsNativeForwardOutcome) -> Unit
    ) {
        requireReady()
        check(extras["Retr_MsgQuickShare"] != true && "Select_Conv_User" !in extras) {
            "朋友圈转发必须由微信原生页面选人"
        }
        launch(activity, extras, false, valid, closed)
    }

    fun startDirect(
        activity: Activity,
        extras: Map<String, Any>,
        recipients: List<String>,
        valid: () -> Boolean,
        closed: (SnsNativeForwardOutcome) -> Unit
    ) {
        requireReady()
        val normalized = SnsNativeForwardResult.normalize(recipients)
        check(normalized.isNotEmpty() && normalized == recipients) { "接收人无效，未发送任何内容" }
        val target = recipients.joinToString(",")
        val directExtras = LinkedHashMap<String, Any>(extras).apply {
            put("Retr_MsgQuickShare", true)
            put("Select_Conv_User", target)
            put("custom_send_text", "")
        }
        launch(activity, directExtras, true, valid, closed) { current ->
            current.result.acceptSelection(0, Activity.RESULT_OK, target)
        }
    }

    private fun launch(
        activity: Activity,
        extras: Map<String, Any>,
        direct: Boolean,
        valid: () -> Boolean,
        closed: (SnsNativeForwardOutcome) -> Unit,
        prepare: ((Pending) -> Unit)? = null
    ) {
        check(Looper.myLooper() == Looper.getMainLooper())
        check(pending == null) { "正在使用微信转发页" }
        check(!activity.isFinishing && !activity.isDestroyed) { "朋友圈页面已关闭" }
        val intent = Intent().setClassName(activity.packageName, UI)
        for ((key, value) in extras) when (value) {
            is String -> intent.putExtra(key, value)
            is Int -> intent.putExtra(key, value)
            is Long -> intent.putExtra(key, value)
            is Boolean -> intent.putExtra(key, value)
            is List<*> -> intent.putStringArrayListExtra(key, ArrayList(value.map { it as String }))
            else -> error("微信转发参数类型不兼容")
        }
        check(valid()) { "朋友圈转发任务已失效，未发送任何内容" }
        val current = Pending(UUID.randomUUID().toString(), direct, valid, closed)
        prepare?.invoke(current)
        intent.putExtra(TOKEN, current.token)
        pending = current
        try {
            activity.startActivity(intent)
        } catch (error: Throwable) {
            cancel()
            throw error
        }
    }

    private fun complete(current: Pending) {
        if (pending !== current) return
        pending = null
        current.closed(SnsNativeForwardOutcome(current.result.confirmed,
                current.result.hostFlowFinished, current.result.selectionCanceled, current.result.recipients))
    }

    fun cancel() {
        pending?.result?.cancel()
        pending = null
    }
}

/** 微信原生选人确认与流程出口，不代表消息送达。 */
internal data class SnsNativeForwardOutcome(
    val confirmed: Boolean,
    val hostFlowFinished: Boolean,
    val selectionCanceled: Boolean,
    val recipients: List<String>
)

/** 微信原生选人单次消费及流程出口状态。 */
internal class SnsNativeForwardResult {
    var recipients = emptyList<String>()
        private set
    var confirmed = false
        private set
    var hostFlowFinished = false
        private set
    var selectionCanceled = false
        private set
    private var received = false

    fun acceptSelection(requestCode: Int?, resultCode: Int?, selected: String?): Boolean {
        if (received || requestCode != 0) return false
        received = true
        selectionCanceled = resultCode == Activity.RESULT_CANCELED
        recipients = if (resultCode == Activity.RESULT_OK) normalize(selected.orEmpty().split(',')) else emptyList()
        confirmed = recipients.isNotEmpty()
        return confirmed
    }

    fun recordHostExit() {
        if (confirmed) hostFlowFinished = true
    }

    fun cancel() {
        received = true
    }

    companion object {
        fun normalize(recipients: List<String>): List<String> = recipients.map(String::trim)
                .filter { it.isNotEmpty() && ',' !in it && it.none(Char::isWhitespace) }.distinct()
    }
}
