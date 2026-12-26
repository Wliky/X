package com.x.feature.qq

import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import com.x.adapt.qq.QqTargets
import com.x.compat.qq.QqAccess
import com.x.config.ConfigSource
import com.x.config.XConfig
import com.x.core.XLog
import com.x.diagnostics.FeatureCapability
import com.x.diagnostics.XDiagnostics
import com.x.feature.Feature
import com.x.feature.FeatureContext
import com.x.feature.wechat.FeatureSwitch
import com.x.feature.AvatarTime
import com.x.feature.MessageTimeStyle
import io.github.libxposed.api.XposedInterface
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicInteger

/** 有上限的去重键集合，满了以后不再接收新键。 */
internal class RecentKeys(private val limit: Int) {
    private val keys = HashSet<String>()

    @Synchronized
    fun add(key: String): Boolean = keys.size < limit && keys.add(key)
}

class QqMessageTimeFeature : Feature {

    override val spec = QqFeatures.MESSAGE_TIME

    private lateinit var config: ConfigSource
    private lateinit var loader: ClassLoader
    private var diagnostics: SharedPreferences? = null

    /** 外观参数快照，绑定新行时直接复用。 */
    @Volatile
    private var style: MessageTimeStyle? = null

    /** 诊断日志的采样计数。 */
    private val samples = AtomicInteger()

    /** 已挂过标签的消息行，弱引用让回收后的行自己消失。 */
    private val roots = Collections.newSetFromMap(WeakHashMap<ViewGroup, Boolean>())

    /** 当前记录的气泡访问失败原因，空表示正常。 */
    @Volatile
    private var failure: String? = null

    /** 已经打过画像的会话，避免刷屏。 */
    private val profiled = RecentKeys(PROFILE_LIMIT)

    override fun install(context: FeatureContext) {
        config = context.config
        loader = context.loader
        diagnostics = context.diagnostics
        style = MessageTimeStyle.read(config)
        val bind = context.target(QqTargets.CHAT_ITEM_BIND)
        if (bind == null) {
            XLog.w(TAG, "气泡绑定钩子未命中，消息时间不可用")
            FeatureCapability.runtimeFailure(ID, "气泡绑定钩子未命中", required = true)
            return
        }
        val hooked = context.hooks.hook(
                bind,
                XposedInterface.Hooker { chain ->
                    val result = chain.proceed()
                    val holder = chain.thisObject
                    if (holder != null) {
                        val root = QqAccess.bubbleView(holder)
                        if (root == null) {
                            if (enabled()) fail(FAIL_VIEW)
                        } else {
                            val item = QqAccess.bubbleMessage(holder)
                            if (item == null) {
                                if (enabled()) fail(FAIL_MESSAGE)
                            } else {
                                decorate(root, item)
                            }
                        }
                    }
                    result
                },
                "$ID.bind"
        )
        if (hooked != null) {
            FeatureCapability.clearRuntime(ID, "气泡绑定")
            XLog.i(TAG, "消息时间钩子已装：气泡绑定")
        } else {
            FeatureCapability.runtimeFailure(ID, "气泡绑定钩子安装失败", required = true)
        }
    }

    /** 记录气泡绑定失败原因，避免每次绑定重复写诊断。 */
    private fun fail(reason: String) {
        if (failure == reason) return
        failure = reason
        XLog.w(TAG, reason)
        FeatureCapability.runtimeFailure(ID, reason, required = true)
    }

    /** 气泡访问恢复后清掉绑定失败记录。 */
    private fun recover() {
        if (failure == null) return
        failure = null
        FeatureCapability.clearRuntime(ID, "气泡绑定")
    }

    override fun onConfigChanged(featureId: String, enabled: Boolean) {
        if (featureId == spec.id) refresh()
    }

    override fun onAppearanceChanged(featureId: String) {
        if (featureId == spec.id) refresh()
    }

    /** 按当前配置重画所有还活着的行。 */
    private fun refresh() {
        style = MessageTimeStyle.read(config)
        MAIN.post {
            val alive = synchronized(roots) { roots.toList() }
            XLog.i(TAG, "外观配置变化，重画 ${alive.size} 行")
            for (root in alive) {
                try {
                    attach(root, root.getTag(ROW_TAG))
                } catch (throwable: Throwable) {
                    XLog.w(TAG, "消息时间重绘失败：${throwable.javaClass.simpleName}")
                }
            }
        }
    }

    /** 每个会话首次出现时打一条记录画像，用来核对过滤规则。 */
    private fun profile(record: Any) {
        if (!profiled.add(QqAccess.peerUid(loader, record))) return
        XLog.i(TAG, "消息画像：${QqAccess.profile(loader, record)}")
    }

    private fun decorate(root: ViewGroup, item: Any?) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            try {
                attach(root, item)
            } catch (throwable: Throwable) {
                XLog.w(TAG, "消息时间渲染失败：${throwable.javaClass.simpleName}")
            }
            return
        }
        root.post { decorate(root, item) }
    }

    private fun attach(root: ViewGroup, item: Any?) {
        if (!enabled()) {
            trace { "跳过：开关未开" }
            clear(root)
            return
        }
        val record = QqAccess.msgRecord(loader, item)
        if (record == null) {
            trace { "跳过：取不到消息记录，item=${item?.javaClass?.simpleName}" }
            if (enabled()) fail(FAIL_RECORD)
            clear(root)
            return
        }
        recover()
        profile(record)
        if (QqAccess.isNoticeChat(loader, record)) {
            trace { "跳过：服务号/通知会话，${QqAccess.profile(loader, record)}" }
            clear(root)
            return
        }
        val seconds = QqAccess.msgTime(loader, record)
        val grayTip = QqAccess.isAnyGrayTip(loader, record)
        if (seconds <= 0L || grayTip) {
            trace { "跳过：seconds=$seconds，灰条=$grayTip" }
            clear(root)
            return
        }
        root.setTag(ROW_TAG, item)
        synchronized(roots) { roots.add(root) }
        val current = style ?: MessageTimeStyle.read(config).also { style = it }
        if (AvatarTime.bind(root, seconds, current, true)) XDiagnostics.hit(diagnostics, ID)
    }

    /** 每个进程只记前几条，够定位失败原因又不刷日志。 */
    private fun trace(message: () -> String) {
        if (samples.getAndIncrement() >= SAMPLE_LIMIT) return
        XLog.i(TAG, message())
    }

    private fun clear(root: ViewGroup) {
        root.setTag(ROW_TAG, null)
        synchronized(roots) { roots.remove(root) }
        AvatarTime.clear(root)
    }

    private fun enabled(): Boolean =
            FeatureSwitch.on(config, XConfig.KEY_MESSAGE_TIME, XConfig.DEFAULT_MESSAGE_TIME)

    companion object {
        private const val ID = "qq_message_time"
        private const val TAG = "X/QqMessageTime"
        /** 行根上的标签槽，避开宿主自己使用的 tag。 */
        private const val ROW_TAG = 0x7F0EFF10

        /** 绑定阶段取不到行视图或消息时的诊断原因。 */
        private const val FAIL_VIEW = "气泡绑定取不到行视图"
        private const val FAIL_MESSAGE = "气泡绑定取不到消息"
        private const val FAIL_RECORD = "气泡绑定取不到消息记录"

        /** 每个进程最多记录的诊断条数。 */
        private const val SAMPLE_LIMIT = 4

        /** 每个进程最多记录的画像会话数。 */
        private const val PROFILE_LIMIT = 64

        private val MAIN = Handler(Looper.getMainLooper())
    }
}
