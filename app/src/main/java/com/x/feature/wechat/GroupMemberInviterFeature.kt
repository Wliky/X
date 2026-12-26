package com.x.feature.wechat

import android.app.Activity
import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.x.core.XLog
import com.x.diagnostics.FeatureCapability
import com.x.diagnostics.XDiagnostics
import com.x.feature.Feature
import com.x.feature.FeatureContext
import com.x.host.XActivity
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

private const val TAG = "X/GroupInviter"
private const val ROW_KEY = ProfileRows.GROUP_INVITER_KEY
private const val ROW_LABEL = "邀请人"
private const val EXTRA_USER = "Contact_User"
private const val EXTRA_ROOM = "Contact_ChatRoomId"

/** 群成员资料页的邀请人，点击进入对方主页，查询结果仅用于本次页面展示。 */
class GroupMemberInviterFeature : Feature {
    override val spec = WeChatFeatures.GROUP_MEMBER_INVITER
    private val pages = WeakHashMap<Activity, Any>()
    private val inviters = WeakHashMap<Activity, String>()
    private var pageClass: Class<*>? = null
    private var show: ((Activity) -> Unit)? = null

    override fun install(context: FeatureContext) {
        val init = requireNotNull(context.target("profile_contact_init")) { "联系人资料页初始化目标未解析" }
        val click = requireNotNull(context.target("profile_contact_click")) { "联系人资料页点击目标未解析" }
        val preference = click.parameterTypes.getOrNull(1) ?: throw IllegalStateException("资料页点击目标缺少 Preference 参数")
        val api = HostWriteApi(context)
        val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val main = Handler(Looper.getMainLooper())
        pageClass = init.declaringClass
        context.hooks.onRollback { worker.cancel() }
        fun enabled() = context.hooks.isActive && FeatureSwitch.on(context.config, spec.configKey, spec.defaultEnabled)

        fun open(activity: Activity, inviter: String) {
            val page = pageClass ?: return
            if (inviter.isEmpty() || activity.isFinishing || activity.isDestroyed) return
            val intent = Intent().setClass(activity, page)
            intent.putExtra(EXTRA_USER, inviter)
            ProfilePageLogic.room(ProfilePageLogic.of(activity.intent)).takeIf { it.isNotEmpty() }
                    ?.let { intent.putExtra(EXTRA_ROOM, it) }
            runCatching { activity.startActivity(intent) }
                    .onFailure { XLog.w(TAG, "打开邀请人主页失败：${XLog.errorType(it)}") }
        }

        fun inject(activity: Activity) {
            if (!init.declaringClass.isInstance(activity) || activity.isFinishing || activity.isDestroyed) return
            val extras = ProfilePageLogic.of(activity.intent)
            val room = ProfilePageLogic.room(extras)
            val member = ProfilePageLogic.member(extras)
            val token = Any()
            pages[activity] = token
            if (!enabled() || room.isBlank() || member.isBlank()) {
                inviters.remove(activity)
                ProfileRows.screen(activity)?.let { ProfileRows.removeContact(it, ROW_KEY) }
                return
            }
            val owner = api.editAccount()
            val page = WeakReference(activity)
            var value = "正在读取…"
            var counted = false

            fun render() {
                val target = page.get() ?: return
                if (pages[target] !== token || target.isFinishing || target.isDestroyed || !enabled()) return
                val current = ProfilePageLogic.of(target.intent)
                if (room != ProfilePageLogic.room(current) || member != ProfilePageLogic.member(current) ||
                        owner != api.editAccount()) return
                val screen = ProfileRows.screen(target) ?: return
                val existing = ProfileRows.find(screen, ROW_KEY)
                val ready = if (existing == null) {
                    val row = ProfileRows.newRow(target, preference, ROW_KEY, ROW_LABEL, value)
                    row != null && ProfileRows.insertContact(screen, row)
                } else {
                    ProfileRows.updateSummary(target, existing, ProfileRows.summaryOf(existing), value)
                    ProfileRows.order(screen)
                }
                if (!ready) {
                    ProfileRows.reportIssue(screen, context.diagnostics, spec.id, "显示邀请人")
                    return
                }
                if (!counted) {
                    ProfileRows.clearIssue(context.diagnostics, spec.id)
                    FeatureCapability.clearRuntime(spec.id, "邀请人读取")
                    XDiagnostics.hit(context.diagnostics, spec.id)
                    counted = true
                }
                val inviter = inviters[target] ?: return
                ProfileRows.bind(target, ROW_LABEL) { open(target, inviter) }
            }

            ProfileRows.postInsert(activity, ::render)
            worker.launch {
                val result = runCatching { api.groupMemberInviter(owner, room, member) }.getOrElse {
                    XLog.w(TAG, "邀请人读取失败：${XLog.errorType(it)}")
                    FeatureCapability.runtimeFailure(spec.id, "邀请人读取失败")
                    GroupMemberInviter.Inviter(label = "暂时无法读取")
                }
                main.post {
                    value = result.label
                    page.get()?.let { if (result.username.isNotEmpty()) inviters[it] = result.username }
                    runCatching { render() }.onFailure {
                        XLog.w(TAG, "邀请人显示失败：${XLog.errorType(it)}")
                        FeatureCapability.runtimeFailure(spec.id, "邀请人显示失败")
                    }.onSuccess {
                        FeatureCapability.clearRuntime(spec.id, "邀请人显示失败")
                        FeatureCapability.clearRuntime(spec.id, "邀请人读取失败")
                    }
                }
            }
        }

        show = ::inject
        context.hooks.hook(init, XposedInterface.Hooker { chain ->
            val result = chain.proceed()
            val activity = chain.getThisObject() as? Activity
            if (activity != null && enabled()) runCatching { inject(activity) }.onFailure {
                XLog.w(TAG, "邀请人初始化失败：${XLog.errorType(it)}")
            }
            result
        }, "x.group_member_inviter.init")
        context.hooks.hook(click, XposedInterface.Hooker { chain ->
            val args = chain.getArgs()
            val activity = chain.getThisObject() as? Activity
            val inviter = activity?.let { inviters[it] }.orEmpty()
            if (activity != null && inviter.isNotEmpty() && enabled() && args.size > 1 &&
                    ROW_KEY == ProfileRows.keyOf(args[1])) {
                open(activity, inviter)
                true
            } else {
                chain.proceed()
            }
        }, "x.group_member_inviter.click")
    }

    override fun onConfigChanged(featureId: String, enabled: Boolean) {
        if (featureId != spec.id) return
        if (enabled) XActivity.current()?.let { show?.invoke(it) }
        else {
            val open = pages.keys.toList()
            pages.clear()
            inviters.clear()
            for (page in open) {
                if (!page.isDestroyed && !page.isFinishing) {
                    ProfileRows.screen(page)?.let { ProfileRows.removeContact(it, ROW_KEY) }
                }
            }
        }
    }
}
