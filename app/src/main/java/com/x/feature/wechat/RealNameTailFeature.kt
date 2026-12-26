package com.x.feature.wechat

import android.app.Activity
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import com.x.config.ConfigSource
import com.x.config.XConfig
import com.x.config.XSettings
import com.x.core.XLog
import com.x.diagnostics.FeatureCapability
import com.x.diagnostics.XDiagnostics
import com.x.feature.Feature
import com.x.feature.FeatureContext
import com.x.feature.FeatureRegistry
import com.x.feature.FeatureSpec
import com.x.host.XActivity
import io.github.libxposed.api.XposedInterface
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private const val TAG = "X/RealNameTail"
/** 实名缓存所在的数据分区。 */
internal const val REAL_NAME_NAMESPACE = "x_real_name_tail"

/** 自动补查未查到冷却所在的数据分区。 */
internal const val REAL_NAME_TAIL_STATE_NAMESPACE = "x_real_name_tail_state"

/** 一次查询最多等这么久，超时按失败提示。 */
private const val QUERY_TIMEOUT_MS = 15_000L

/** 实名校验：资料页显示脱敏实名，点击重新查询。 */
class RealNameTailFeature : Feature {

    /** 功能元数据。 */
    override val spec: FeatureSpec = FeatureRegistry.find("real_name_tail")!!

    private var config: ConfigSource? = null
    private var diagnostics: SharedPreferences? = null
    private var cache: SharedPreferences? = null
    private var state: SharedPreferences? = null
    private var query: RealNameQuery? = null
    @Volatile
    private var scheduler: RealNameTailScheduler? = null
    private var renderer: RealNameTailRenderer? = null
    private val main = Handler(Looper.getMainLooper())
    private val refreshSeq = AtomicLong()
    @Volatile
    private var selfWxid: String = ""

    /** 安装资料页、群昵称钩子与实名查询通道。 */
    override fun install(context: FeatureContext) {
        config = context.config
        diagnostics = context.diagnostics
        cache = context.dataPreferences(REAL_NAME_NAMESPACE)
        state = context.dataPreferences(REAL_NAME_TAIL_STATE_NAMESPACE)
        if (!context.isMainProcess) return
        selfWxid = runCatching { VoiceHostSend(context).account() }.getOrDefault("")
        val initView = requireNotNull(context.target("profile_contact_init")) {
            "联系人资料页初始化目标未解析"
        }
        val click = requireNotNull(context.target("profile_contact_click")) {
            "联系人资料页点击目标未解析"
        }
        val preferenceClass = click.parameterTypes.getOrNull(1)
                ?: throw IllegalStateException("资料页点击目标缺少 Preference 参数")
        val queueReady = WeChatNetQueue.install(context)
        val realName = RealNameQuery(context, TAG)
        val responseReady = realName.install()
        if (queueReady && responseReady) {
            query = realName
            FeatureCapability.clearRuntime(spec.id, "实名查询")
        } else {
            val reason = when {
                !queueReady && !responseReady -> "实名查询发送和响应通道都未解析"
                !queueReady -> "实名查询发送通道未解析"
                else -> "实名查询响应通道未解析"
            }
            FeatureCapability.runtimeFailure(
                    spec.id,
                    "$reason，资料页仍可显示缓存，点击查询会失败"
            )
        }
        val nicknameRenderer = RealNameTailRenderer(cache, { selfWxid }, ::groupNicknameEnabled, ::nicknameStyle)
        renderer = nicknameRenderer
        if (nicknameRenderer.install(context)) {
            FeatureCapability.clearRuntime(spec.id, "群昵称")
        } else {
            FeatureCapability.runtimeFailure(
                    spec.id,
                    "群昵称绑定锚点未解析，仅资料页显示实名"
            )
        }
        if (query != null) ensureScheduler()
        subscribeMessages(context)
        context.hooks.onRollback { stop() }
        context.hooks.hook(
                initView,
                XposedInterface.Hooker { chain ->
                    val result = chain.proceed()
                    if (enabled()) {
                        try {
                            (chain.getThisObject() as? Activity)?.let { inject(it, preferenceClass) }
                        } catch (t: Throwable) {
                            XLog.w(TAG, "实名校验入口插入失败：${t.message}")
                        }
                    }
                    result
                },
                "x.real_name_tail.init"
        )
        context.hooks.hook(
                click,
                XposedInterface.Hooker { chain ->
                    val args = chain.getArgs()
                    if (args.size > 1 &&
                            ProfileRows.REAL_NAME_TAIL_KEY == ProfileRows.keyOf(args[1])) {
                        refresh(chain.getThisObject() as? Activity)
                        true
                    } else {
                        chain.proceed()
                    }
                },
                "x.real_name_tail.click"
        )
        XLog.d(TAG, "实名校验已接管，队列就绪：${WeChatNetQueue.ready()}")
    }

    /** 群消息观察不可用时仍保留资料页查询及昵称缓存展示。 */
    private fun subscribeMessages(context: FeatureContext) {
        val available = context.target("ai_message_insert") != null && context.target("message_identity") != null
        val subscribed = available && runCatching {
            MessageInsertObserver.subscribe(context, spec.id) { info -> onInserted(info) }
        }.isSuccess
        if (subscribed) {
            FeatureCapability.clearRuntime(spec.id, "群消息观察")
        } else {
            FeatureCapability.runtimeFailure(
                    spec.id,
                    "群消息观察通道不可用，仅显示缓存及资料页手动查询"
            )
        }
    }

    override fun onConfigChanged(featureId: String, enabled: Boolean) {
        if (featureId != spec.id) return
        if (enabled) {
            updateGroupNickname()
        } else {
            stop()
        }
    }

    override fun onAppearanceChanged(featureId: String) {
        if (featureId != spec.id) return
        updateGroupNickname()
    }

    private fun updateGroupNickname() {
        if (groupNicknameEnabled()) {
            ensureScheduler()
            renderer?.refreshAll()
        } else {
            stopGroupNickname()
        }
    }

    @Synchronized
    private fun ensureScheduler() {
        if (!groupNicknameEnabled() || scheduler != null) return
        val realName = query ?: return
        scheduler = RealNameTailScheduler(
                realName::query,
                cache,
                { selfWxid },
                ::groupNicknameEnabled,
                { wxid -> renderer?.applyForSender(wxid) },
                state = state
        )
    }

    @Synchronized
    private fun stopGroupNickname() {
        scheduler?.destroy()
        scheduler = null
        renderer?.onDisabled()
    }

    private fun stop() {
        refreshSeq.incrementAndGet()
        stopGroupNickname()
        query?.cancelAll()
    }

    /** 入站群消息才触发自动补查；缓存已有值时由绑定流程直接展示。 */
    private fun onInserted(info: ChatBinding.MessageInfo) {
        if (!groupNicknameEnabled()) return
        if (info.isSend == 1 || !info.isRoom) return
        val room = info.talker ?: return
        val sender = info.sender?.takeIf { it.isNotBlank() } ?: return
        if (sender == selfWxid) return
        if (cachedName(sender).isNotEmpty()) return
        val current = scheduler
        if (current != null) {
            current.onMessage(room, sender)
        } else {
            ensureScheduler()
            scheduler?.onMessage(room, sender)
        }
    }

    private fun enabled(): Boolean {
        val current = config ?: return false
        return FeatureSwitch.on(current, XConfig.KEY_REAL_NAME_TAIL, XConfig.DEFAULT_REAL_NAME_TAIL)
    }

    private fun groupNicknameEnabled(): Boolean {
        val current = config ?: return false
        return RealNameTailLogic.groupNicknameEnabled(
                enabled(),
                current.getBoolean(
                        XSettings.KEY_REAL_NAME_GROUP_NICKNAME,
                        XSettings.DEFAULT_REAL_NAME_GROUP_NICKNAME
                )
        )
    }

    private fun nicknameStyle(): RealNameTailLogic.NicknameStyle {
        val current = config ?: return RealNameTailLogic.NicknameStyle()
        return RealNameTailLogic.NicknameStyle(
                replacement = current.getString(XSettings.KEY_REAL_NAME_MASK_REPLACEMENT, "")
        )
    }

    private fun inject(activity: Activity, preferenceClass: Class<*>) {
        if (wxid(activity).isEmpty()) return
        ProfileRows.postInsert(activity) { addRow(activity, preferenceClass) }
    }

    private fun addRow(activity: Activity, preferenceClass: Class<*>) {
        val wxid = wxid(activity)
        if (wxid.isEmpty()) return
        val screen = ProfileRows.screen(activity)
        if (screen == null) {
            ProfileRows.reportIssue(null, diagnostics, spec.id, "取页面")
            return
        }
        val summary = summaryOf(wxid)
        val existing = ProfileRows.find(screen, ProfileRows.REAL_NAME_TAIL_KEY)
        if (existing != null) {
            ProfileRows.clearIssue(diagnostics, spec.id)
            ProfileRows.order(screen)
            applySummary(activity, summary)
            return
        }
        val row = ProfileRows.newRow(
                activity, preferenceClass, ProfileRows.REAL_NAME_TAIL_KEY, RealNameTailLogic.TITLE, summary
        )
        if (row == null) {
            ProfileRows.reportIssue(screen, diagnostics, spec.id, "造行")
            return
        }
        if (!ProfileRows.insertContact(screen, row)) {
            ProfileRows.reportIssue(screen, diagnostics, spec.id, "插入")
            return
        }
        ProfileRows.clearIssue(diagnostics, spec.id)
        XLog.i(TAG, "已插入实名校验行，长度=${summary.length}")
        ProfileRows.bind(activity, RealNameTailLogic.TITLE) { refresh(activity) }
    }

    /** 点击行：每次都真发一次查询，成功或失败都会给出提示。 */
    private fun refresh(activity: Activity?) {
        val page = activity ?: return
        val wxid = wxid(page)
        if (wxid.isEmpty()) {
            UiSupport.toast(page, RealNameTailLogic.notice("取不到成员 ID"))
            return
        }
        val realName = query
        if (realName == null) {
            applySummary(page, RealNameTailLogic.summary(RealNameTailLogic.State.Failed))
            UiSupport.toast(page, RealNameTailLogic.notice("当前版本不支持查询"))
            return
        }
        applySummary(page, RealNameTailLogic.summary(RealNameTailLogic.State.Querying))
        val token = refreshSeq.incrementAndGet()
        val finished = AtomicBoolean(false)

        fun finish(name: String?, failure: String?) {
            if (!finished.compareAndSet(false, true)) return
            main.post {
                if (!enabled() || refreshSeq.get() != token) return@post
                // 查询期间用户可能已经离开资料页，能对上同一个成员才写回行右侧的值。
                val target = livePage(wxid) ?: page
                val shown = RealNameTailLogic.display(name)
                if (shown.isNotEmpty()) {
                    save(wxid, shown)
                    render(target, shown)
                    UiSupport.toast(target, RealNameTailLogic.notice(shown))
                } else if (failure != null) {
                    // 通道或超时：手里还有可用结果就继续显示，没有才明确报失败。
                    val known = cachedName(wxid)
                    applySummary(target, if (known.isEmpty()) {
                        RealNameTailLogic.summary(RealNameTailLogic.State.Failed)
                    } else {
                        RealNameTailLogic.summary(RealNameTailLogic.State.Found(RealNameTailLogic.display(known)))
                    })
                    UiSupport.toast(target, RealNameTailLogic.notice(failure))
                    XLog.w(TAG, "实名查询失败：$wxid")
                } else {
                    // 查询走完但没有姓名：对方很可能未实名，顺手清掉可能被污染的旧缓存。
                    forget(wxid)
                    applySummary(target, RealNameTailLogic.summary(RealNameTailLogic.State.NotFound))
                    UiSupport.toast(target, RealNameTailLogic.notice("未查到，对方可能未实名"))
                    XLog.w(TAG, "实名查询未取到姓名：$wxid")
                }
            }
        }

        val room = ProfilePageLogic.room(ProfilePageLogic.of(page.intent))
        val started = realName.query(wxid, room) { name -> finish(name, null) }
        if (!started) {
            finish(null, "查询通道未就绪，稍后再试")
            return
        }
        main.postDelayed({ finish(null, "查询超时，稍后再试") }, QUERY_TIMEOUT_MS)
    }

    private fun render(activity: Activity, value: String) {
        val summary = RealNameTailLogic.summary(value)
        applySummary(activity, summary)
        XLog.i(TAG, "实名校验已更新，长度=${summary.length}")
        XDiagnostics.hit(diagnostics, spec.id)
    }

    /** 改行右侧的值并同步已渲染的文本，再绑一次点击。 */
    private fun applySummary(activity: Activity, summary: String) {
        val screen = ProfileRows.screen(activity) ?: return
        val row = ProfileRows.find(screen, ProfileRows.REAL_NAME_TAIL_KEY) ?: return
        val previous = ProfileRows.summaryOf(row)
        ProfileRows.updateSummary(activity, row, previous, summary)
        if (!activity.isFinishing && !activity.isDestroyed) {
            ProfileRows.bind(activity, RealNameTailLogic.TITLE) { refresh(activity) }
        }
    }

    /** 当前前台页面如果还是这个成员，就用它写回，避免写到已经销毁的旧列表上。 */
    private fun livePage(wxid: String): Activity? {
        val current = XActivity.current() ?: return null
        if (current.isFinishing || current.isDestroyed) return null
        return if (wxid(current) == wxid) current else null
    }

    private fun wxid(activity: Activity): String =
            ProfilePageLogic.member(ProfilePageLogic.of(activity.intent))

    private fun summaryOf(wxid: String): String {
        val known = cachedName(wxid)
        return if (known.isEmpty()) {
            RealNameTailLogic.summary(RealNameTailLogic.State.Pending)
        } else {
            RealNameTailLogic.summary(RealNameTailLogic.State.Found(RealNameTailLogic.display(known)))
        }
    }

    /** 读缓存；不合格的值（例如历史误存的英文状态词）直接清掉，避免继续显示 `r`。 */
    private fun cachedName(wxid: String): String {
        val raw = try {
            cache?.getString(wxid, null)
        } catch (_: Throwable) {
            null
        }
        val accepted = RealNameTailLogic.acceptable(raw)
        if (raw != null && accepted.isEmpty()) forget(wxid)
        return accepted
    }

    private fun save(wxid: String, name: String) {
        try {
            cache?.edit()?.putString(wxid, name)?.apply()
        } catch (_: Throwable) {
        }
        renderer?.applyForSender(wxid)
    }

    private fun forget(wxid: String) {
        try {
            cache?.edit()?.remove(wxid)?.apply()
        } catch (_: Throwable) {
        }
        renderer?.applyForSender(wxid)
    }
}
