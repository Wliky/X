package com.x.feature.wechat

import android.app.Activity
import android.os.Handler
import android.os.Looper
import com.x.compat.PreparedForward
import com.x.compat.SnsCardRoute
import com.x.compat.SnsMomentAccess
import com.x.compat.SnsNativeForward
import com.x.compat.SnsNativeForwardOutcome
import com.x.compat.SnsSnapshot
import com.x.compat.cardRoute
import com.x.config.ConfigSource
import com.x.config.XConfig
import com.x.core.XLog
import com.x.feature.Feature
import com.x.feature.FeatureContext
import com.x.feature.FeatureRegistry
import com.x.feature.FeatureSpec
import com.x.host.SelfAccount
import com.x.ui.SnsFakeOverlay
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "X/SnsForward"
private const val FORWARD_NOTE = "通过微信原生转发页发送，可多选好友"

/** 转发朋友圈：预填朋友圈编辑页或进入微信原生转发页。 */
class SnsForwardFeature : Feature {
    override val spec: FeatureSpec = FeatureRegistry.find("fake_sns_forward")!!

    override fun install(context: FeatureContext) {
        SnsFakeSupport.install(context)
        SnsForwardRuntime.install(context)
    }

    override fun onConfigChanged(featureId: String, enabled: Boolean) {
        if (featureId == spec.id && !enabled) SnsForwardRuntime.cancelAll()
    }
}

/** 仅非卡片动态可交给原生聊天转发页。 */
internal fun forwardUsesNativeChat(
        destination: SnsFakeOverlay.ForwardTarget,
        snapshot: SnsSnapshot
): Boolean = destination == SnsFakeOverlay.ForwardTarget.CHAT && !snapshot.isCard

/** 转发内容准备及微信原生页面交接。 */
internal object SnsForwardRuntime {
    private class Task(val account: String, val access: SnsMomentAccess) {
        val canceled = AtomicBoolean(false)
        val workerFinished = AtomicBoolean(false)
        @Volatile var handedToHost = false
        @Volatile var recipients = emptyList<String>()
    }

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var context: FeatureContext? = null
    @Volatile private var config: ConfigSource? = null
    @Volatile private var active: Task? = null

    fun install(featureContext: FeatureContext) {
        context = featureContext
        config = featureContext.config
        if (!featureContext.isMainProcess) return
        SnsNativeForward.install(featureContext)
        val release = featureContext.appContext?.let { app ->
            SelfAccount.observe(app) {
                val task = active
                if (task != null && task.account != SelfAccount.wxid(app)) main.post {
                    if (active === task && task.account != SelfAccount.wxid(app)) cancelAll()
                }
            }
        }
        featureContext.hooks.onRollback { release?.invoke(); cancelAll() }
    }

    private fun enabled(): Boolean = try {
        config?.let { FeatureSwitch.on(it, XConfig.KEY_FAKE_SNS_FORWARD, XConfig.DEFAULT_FAKE_SNS_FORWARD) } == true
    } catch (_: Throwable) { false }

    private fun valid(task: Task): Boolean = active === task && !task.canceled.get() && enabled() &&
            task.account == SelfAccount.wxid(context?.appContext)

    fun open(activity: Activity, target: SnsFakeSupport.Target) {
        if (!enabled() || activity.isFinishing || activity.isDestroyed) return
        val featureContext = context ?: return
        val app = featureContext.appContext ?: return
        val owner = SelfAccount.wxid(app)
        val access = SnsMomentAccess(featureContext, app)
        val snapshot = runCatching { access.snapshot(target.snsInfo, target.anchor) }.getOrNull()
        if (snapshot == null) { toast(activity, "无法读取这条动态"); return }
        val isCard = snapshot.isCard
        val route = snapshot.cardRoute()
        val reason = if (!isCard) {
            access.unsupportedReason(snapshot)
        } else if (route == SnsCardRoute.UNSUPPORTED) {
            "该卡片暂不支持转发"
        } else {
            null
        }
        val subtitle = reason ?: if (isCard) cardNote(route) else FORWARD_NOTE
        val linkCard = isCard && route == SnsCardRoute.LINK
        val previewText = if (isCard) snapshot.text.lines()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("http://", true) && !it.startsWith("https://", true) }
                .joinToString("\n") else snapshot.text
        SnsFakeOverlay.showForward(activity, SnsFakeOverlay.ForwardContent(
                subtitle = subtitle,
                stats = if (isCard) "" else describeMedia(snapshot),
                text = previewText, supported = reason == null,
                hasText = if (linkCard) snapshot.caption.isNotBlank() else !isCard && snapshot.text.isNotBlank(),
                hasMedia = if (linkCard) true else !isCard && snapshot.hasMedia, card = isCard
        )) { scope, destination ->
            if (!enabled() || owner != SelfAccount.wxid(app)) return@showForward
            if (isCard) {
                openCard(activity, access, snapshot, destination, scope)
                return@showForward
            }
            val withMedia = scope != SnsFakeOverlay.ForwardScope.TEXT
            val includeText = scope != SnsFakeOverlay.ForwardScope.MEDIA
            val toChat = forwardUsesNativeChat(destination, snapshot)
            if (toChat && owner.isBlank()) { toast(activity, "请先登录微信"); return@showForward }
            forward(activity, snapshot, access, owner, withMedia, includeText, toChat)
        }
    }

    private fun cardNote(route: SnsCardRoute): String = when (route) {
        SnsCardRoute.LINK, SnsCardRoute.FINDER, SnsCardRoute.MUSIC -> "选择好友转发或分享到朋友圈"
        SnsCardRoute.UNSUPPORTED -> "该卡片暂不支持转发"
    }

    private fun openCard(
        activity: Activity,
        access: SnsMomentAccess,
        snapshot: SnsSnapshot,
        destination: SnsFakeOverlay.ForwardTarget,
        scope: SnsFakeOverlay.ForwardScope
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val route = snapshot.cardRoute()
        if (route == SnsCardRoute.UNSUPPORTED) {
            toast(activity, "该卡片暂不支持转发")
            return
        }
        if (destination == SnsFakeOverlay.ForwardTarget.MOMENTS) {
            val started = runCatching {
                when (route) {
                    SnsCardRoute.LINK -> access.startLinkCardEditor(activity, snapshot)
                    SnsCardRoute.MUSIC -> access.startMusicCardEditor(activity, snapshot)
                    SnsCardRoute.FINDER -> access.startFinderCardEditor(activity, snapshot)
                    SnsCardRoute.UNSUPPORTED -> false
                }
            }.getOrElse {
                XLog.w(TAG, "卡片分享到朋友圈失败：${it.javaClass.simpleName}")
                false
            }
            if (!started) toast(activity, cardMissing(route))
            return
        }
        if (active != null) return
        val owner = SelfAccount.wxid(context?.appContext).orEmpty()
        if (owner.isBlank()) { toast(activity, "请先登录微信"); return }
        val extras = runCatching { access.cardForwardExtras(snapshot) }.getOrNull()
        if (extras == null) {
            toast(activity, cardMissing(route))
            return
        }
        val task = Task(owner, access)
        active = task
        monitor(activity, task)
        try {
            SnsNativeForward.requireReady()
            if (route == SnsCardRoute.LINK) {
                SnsNativeForward.startLinkSelect(activity, extras, valid = { valid(task) }) { outcome ->
                    try {
                        if (valid(task) && outcome.confirmed) {
                            val ok = when (scope) {
                                SnsFakeOverlay.ForwardScope.TEXT ->
                                    access.sendLinkText(snapshot, outcome.recipients)
                                SnsFakeOverlay.ForwardScope.MEDIA ->
                                    access.sendLinkCard(snapshot, outcome.recipients, withCaption = false)
                                else -> access.sendLinkCard(snapshot, outcome.recipients)
                            }
                            if (!ok) toast(activity, "链接发送失败")
                        }
                    } catch (t: Throwable) {
                        XLog.w(TAG, "链接卡片转发失败：${t.javaClass.simpleName}")
                        toast(activity, t.message ?: "链接发送失败")
                    } finally {
                        finish(task)
                    }
                }
            } else {
                SnsNativeForward.start(activity, extras, snapshot.caption, valid = { valid(task) }) { _ ->
                    finish(task)
                }
            }
            task.handedToHost = true
        } catch (t: Throwable) {
            fail(activity, task, t)
        }
    }

    private fun cardMissing(route: SnsCardRoute): String = when (route) {
        SnsCardRoute.LINK -> "没有可转发的链接"
        SnsCardRoute.MUSIC -> "没有可转发的音乐卡片"
        SnsCardRoute.FINDER -> "无法生成视频号卡片"
        SnsCardRoute.UNSUPPORTED -> "该卡片暂不支持转发"
    }

    private fun describeMedia(snapshot: SnsSnapshot): String = when {
        !snapshot.hasMedia -> ""
        snapshot.isVideo -> "视频"
        snapshot.isLive -> "实况/图片 ${snapshot.media.size} 张"
        else -> "图片 ${snapshot.media.size} 张"
    }

    private fun forward(
        activity: Activity, snapshot: SnsSnapshot, access: SnsMomentAccess, owner: String,
        withMedia: Boolean, includeText: Boolean, toChat: Boolean
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (active != null) return
        val task = Task(owner, access)
        active = task
        monitor(activity, task)
        Thread({
            try {
                val prepared = if (withMedia) access.prepare(snapshot, task.canceled) else PreparedForward(snapshot.text)
                val text = if (includeText) snapshot.text else ""
                if (!valid(task)) { finish(task); return@Thread }
                val plan = if (toChat) SnsForwardPlan.create(text, prepared).also { validateFiles(it) } else emptyList()
                main.post {
                    if (!valid(task) || activity.isFinishing || activity.isDestroyed) { finish(task); return@post }
                    try {
                        if (toChat) {
                            if (plan.isEmpty()) error("没有可转发的内容")
                            SnsNativeForward.requireReady()
                            startNative(activity, task, plan)
                        } else {
                            val editorWithMedia = withMedia &&
                                    (prepared.video.isNotEmpty() || prepared.images.isNotEmpty())
                            access.startEditor(activity, prepared, text, editorWithMedia)
                            task.handedToHost = true
                            finish(task, retainMedia = editorWithMedia)
                        }
                    } catch (t: Throwable) { fail(activity, task, t) }
                }
            } catch (t: Throwable) { fail(activity, task, t) }
            finally {
                task.workerFinished.set(true)
                if (task.canceled.get() && !task.handedToHost) task.access.cleanup()
            }
        }, "x-sns-forward").start()
    }

    private fun validateFiles(plan: List<SnsForwardPlan.Segment>) {
        for (segment in plan) {
            for (key in listOf("Retr_File_Name", "Retr_Live_Video_Path", "Retr_Msg_thumb_path")) {
                val path = segment.extras[key] as? String ?: continue
                check(path.isNotBlank() && File(path).let { it.isFile && it.length() > 0L }) { "媒体文件未准备完成" }
            }
            (segment.extras["Retr_File_Path_List"] as? List<*>)?.forEach { path ->
                check(path is String && File(path).let { it.isFile && it.length() > 0L }) { "媒体文件未准备完成" }
            }
        }
    }

    private fun startNative(
        activity: Activity,
        task: Task,
        items: List<SnsForwardPlan.Segment>,
        index: Int = 0
    ) {
        if (!valid(task) || activity.isFinishing || activity.isDestroyed || index >= items.size) {
            finish(task)
            return
        }
        val item = items[index]
        val closed: (SnsNativeForwardOutcome) -> Unit = { outcome ->
            onNativeClosed(activity, task, items, index, outcome)
        }
        if (index == 0) {
            SnsNativeForward.start(activity, item.extras, valid = { valid(task) }, closed = closed)
        } else if (item.kind == SnsForwardPlan.Kind.VIDEO) {
            sendVideoDirect(activity, task, item, items, index + 1, task.recipients, 0)
            return
        } else {
            SnsNativeForward.startDirect(activity, item.extras, task.recipients,
                    valid = { valid(task) }, closed = closed)
        }
        task.handedToHost = true
    }

    private fun sendVideoDirect(
        activity: Activity,
        task: Task,
        item: SnsForwardPlan.Segment,
        items: List<SnsForwardPlan.Segment>,
        nextIndex: Int,
        recipients: List<String>,
        position: Int
    ) {
        if (!valid(task) || activity.isFinishing || activity.isDestroyed) {
            finish(task)
            return
        }
        if (position >= recipients.size) {
            startNative(activity, task, items, nextIndex)
            return
        }
        val closed: (SnsNativeForwardOutcome) -> Unit = { outcome ->
            if (!valid(task)) {
                finish(task)
            } else if (outcome.confirmed) {
                sendVideoDirect(activity, task, item, items, nextIndex, recipients, position + 1)
            } else {
                finish(task)
            }
        }
        SnsNativeForward.startDirect(activity, item.extras, listOf(recipients[position]),
                valid = { valid(task) }, closed = closed)
        task.handedToHost = true
    }

    private fun onNativeClosed(
        activity: Activity,
        task: Task,
        items: List<SnsForwardPlan.Segment>,
        index: Int,
        result: SnsNativeForwardOutcome
    ) {
        if (!valid(task)) {
            finish(task)
            return
        }
        if (result.confirmed) {
            task.recipients = result.recipients
            val item = items[index]
            if (item.kind == SnsForwardPlan.Kind.VIDEO && task.recipients.size > 1) {
                sendVideoDirect(activity, task, item, items, index + 1, task.recipients.drop(1), 0)
                return
            }
            if (index + 1 < items.size) {
                try {
                    startNative(activity, task, items, index + 1)
                } catch (t: Throwable) {
                    fail(activity, task, t)
                }
                return
            }
        }
        finish(task)
    }

    private fun monitor(activity: Activity, task: Task) {
        main.postDelayed({
            if (active !== task) return@postDelayed
            if (!valid(task) || activity.isFinishing || activity.isDestroyed) finish(task)
            else monitor(activity, task)
        }, 1_000L)
    }

    private fun fail(activity: Activity, task: Task, error: Throwable) {
        val notify = valid(task) && error !is InterruptedException
        finish(task)
        if (notify) {
            XLog.w(TAG, "朋友圈转发失败：${error.javaClass.simpleName}")
            toast(activity, error.message ?: "准备朋友圈内容失败")
        }
    }

    private fun finish(task: Task, retainMedia: Boolean = task.handedToHost) {
        task.canceled.set(true)
        synchronized(this) {
            if (active === task) {
                active = null
                main.post { if (active == null) SnsNativeForward.cancel() }
            }
        }
        if (!retainMedia && task.workerFinished.get()) task.access.cleanup()
    }

    fun cancelAll() {
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post { cancelAll() }; return }
        val task = active
        SnsNativeForward.cancel()
        if (task != null) finish(task)
        SnsFakeOverlay.dismiss()
    }

    private fun toast(activity: Activity, text: String) {
        activity.runOnUiThread {
            if (!activity.isFinishing && !activity.isDestroyed) {
                try {
                    com.x.core.XToast.show(activity, text)
                } catch (_: Throwable) {
                }
            }
        }
    }
}
