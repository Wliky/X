package com.x.feature.wechat

import com.x.core.XLog
import com.x.feature.FeatureContext
import java.lang.reflect.Constructor

/** 宿主文本消息发送：用文本发送请求与网络队列提交文字，供各功能共用。 */
internal object WeChatTextChannel {
    private const val TAG = "X/Api"
    @Volatile private var constructor: Constructor<*>? = null

    fun install(context: FeatureContext) {
        context.hooks.shared("wechat.text_sender") { hooks ->
            val scene = requireNotNull(context.targetClass("ai_text_scene")) { "文本发送请求类未命中" }
            constructor = scene.getDeclaredConstructor(String::class.java, String::class.java,
                    Integer.TYPE, Integer.TYPE, java.lang.Long.TYPE, String::class.java).apply { isAccessible = true }
            hooks.onRollback { constructor = null }
            check(WeChatNetQueue.install(context.withHooks(hooks))) { "文本发送队列未就绪" }
        }
    }

    fun ready(): Boolean = constructor != null && WeChatNetQueue.ready()

    /** 在宿主主线程调用，返回是否已交给网络队列；source 为引用消息的 msgsource 内容。 */
    fun send(talker: String, text: String, source: String? = null): Boolean {
        val ctor = constructor ?: return false
        return WeChatNetQueue.send(ctor.newInstance(talker, text, 1, 0, 0L, source))
    }

    fun logInstallFailure(error: Throwable) {
        XLog.w(TAG, "文本发送通道未就绪：${error.message ?: XLog.errorType(error)}")
    }
}
