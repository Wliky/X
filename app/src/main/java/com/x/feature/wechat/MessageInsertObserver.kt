package com.x.feature.wechat

import com.x.core.XLog
import com.x.diagnostics.XDiagnostics
import com.x.feature.FeatureContext
import io.github.libxposed.api.XposedInterface
import java.util.concurrent.ConcurrentHashMap

/** 消息底层入库前后的共享通知。 */
internal object MessageInsertObserver {
    private val beforeObservers = ConcurrentHashMap<String, (Any?) -> Unit>()
    private val observers = ConcurrentHashMap<String, (ChatBinding.MessageInfo) -> Unit>()

    /** 在入库前处理消息实体，可修改待写入的内存对象。 */
    fun beforeInsert(context: FeatureContext, id: String, observer: (Any?) -> Unit) {
        install(context)
        beforeObservers[id] = observer
        context.hooks.onRollback { beforeObservers.remove(id, observer) }
    }

    fun subscribe(context: FeatureContext, id: String, observer: (ChatBinding.MessageInfo) -> Unit) {
        install(context)
        observers[id] = observer
        context.hooks.onRollback { observers.remove(id, observer) }
    }

    private fun install(context: FeatureContext) {
        context.hooks.shared("wechat.message_insert") { hooks ->
            val insert = requireNotNull(context.target("ai_message_insert"))
            val entity = requireNotNull(context.target("message_identity")).returnType
            check(insert.parameterTypes.contentEquals(arrayOf(entity, java.lang.Boolean.TYPE, java.lang.Boolean.TYPE)) &&
                    insert.returnType == java.lang.Long.TYPE && !java.lang.reflect.Modifier.isStatic(insert.modifiers)) {
                "消息入库接口签名不匹配"
            }
            val binding = ChatBinding().apply { resolveMessageClass(context) }
            hooks.hook(insert, XposedInterface.Hooker { chain ->
                val args = chain.getArgs()
                val message = args.firstOrNull()
                if (beforeObservers.isNotEmpty()) {
                    beforeObservers.forEach { (feature, action) ->
                        try {
                            action(message)
                        } catch (error: Throwable) {
                            XDiagnostics.fail(feature)
                            XLog.w("X/MessageInsert", "消息入库前处理失败：${XLog.errorType(error)}")
                        }
                    }
                }
                val result = chain.proceed()
                val inserted = (result as? Number)?.toLong() ?: 0L
                if (inserted > 0) {
                    val info = runCatching { binding.read(message) }
                            .onFailure { XLog.w("X/MessageInsert", "消息通知读取失败：${XLog.errorType(it)}") }
                            .getOrNull()
                    if (info == null) XLog.trace("X/MessageInsert", "消息通知未解析到记录：msgId=$inserted")
                    if (info != null) observers.forEach { (feature, action) ->
                        try { action(if (info.msgId > 0) info else info.copy(msgId = inserted)) }
                        catch (error: Throwable) {
                            XDiagnostics.fail(feature)
                            XLog.w("X/MessageInsert", "消息通知失败：${XLog.errorType(error)}")
                        }
                    }
                }
                result
            }, "x.message_insert.observer")
        }
    }
}
