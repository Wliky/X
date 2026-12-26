package com.x.feature.wechat

import com.x.core.Reflect
import com.x.core.XLog
import com.x.feature.FeatureContext
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/** 宿主网络队列：捕获队列实例后把自建请求交给宿主发送。 */
object WeChatNetQueue {

    private const val TAG = "X/NetQueue"
    private const val QUEUE_TARGET = "net_scene_queue"
    private const val MAX_HOOKS = 12

    /** 不属于队列语义的方法名。 */
    private val ignored = setOf(
            "toString", "hashCode", "equals", "getClass", "clone", "finalize",
            "notify", "notifyAll", "wait"
    )

    @Volatile
    private var instance: Any? = null

    @Volatile
    private var sender: Method? = null

    private val observers = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    /** 队列实例可用或变化时回调，返回取消监听。 */
    fun observe(listener: () -> Unit): () -> Unit {
        observers.add(listener)
        if (instance != null) runCatching { listener() }
        return { observers.remove(listener) }
    }

    private fun notifyObservers() {
        for (listener in observers) runCatching { listener() }
    }

    /** 安装实例捕获，队列类来自锚点 net_scene_queue。 */
    fun install(context: FeatureContext): Boolean {
        var ready = true
        context.hooks.shared("wechat.net_queue") { manager -> ready = installShared(context.withHooks(manager)) }
        return ready
    }

    private fun installShared(context: FeatureContext): Boolean {
        val queue = context.targetClass(QUEUE_TARGET) ?: run {
            XLog.w(TAG, "网络队列未命中")
            return false
        }
        val candidates = capturePoints(queue)
        if (candidates.isEmpty()) {
            XLog.w(TAG, "网络队列没有可用的捕获点：${queue.name}")
            return false
        }
        for (method in candidates) {
            context.hooks.hook(
                    method,
                    XposedInterface.Hooker { chain ->
                        val self = chain.getThisObject()
                        if (self != null && instance !== self) {
                            sender = null
                            instance = self
                            notifyObservers()
                        }
                        chain.proceed()
                    },
                    "x.net_queue.capture." + method.name + "." + method.parameterTypes.size
            )
        }
        XLog.d(TAG, "网络队列已接管：${queue.name}，捕获点 ${candidates.size} 个")
        return true
    }

    /** 是否已经拿到队列实例。 */
    fun ready(): Boolean = instance != null

    /** 投递请求，返回是否已交给队列。 */
    fun send(request: Any): Boolean {
        val current = instance ?: return false
        val method = sender?.takeIf { it.declaringClass.isInstance(current) && isSender(it, request) }
                ?: findSender(current.javaClass, request) ?: return false
        sender = method
        return try {
            method.isAccessible = true
            val result = if (method.parameterTypes.size == 2) {
                method.invoke(current, request, 0)
            } else {
                method.invoke(current, request)
            }
            when (result) {
                is Boolean -> result
                is Number -> result.toInt() >= 0
                else -> Reflect.isVoid(method)
            }
        } catch (t: Throwable) {
            XLog.w(TAG, "请求投递失败：${t.message}")
            false
        }
    }

    /** 队列类上的捕获点：与安装时同一套判定。 */
    internal fun capturePoints(queue: Class<*>): List<Method> =
            Reflect.matchingMethods(queue) { isCapture(it) }.take(MAX_HOOKS)

    /** 捕获点特征：实例方法、一到两个参数。 */
    private fun isCapture(method: Method): Boolean {
        if (Reflect.isStatic(method)) return false
        if (Modifier.isAbstract(method.modifiers)) return false
        if (method.isBridge || method.isSynthetic) return false
        if (method.name in ignored) return false
        return method.parameterTypes.size in 1..2
    }

    /** 发送点特征：请求对象加可选整数槽位，返回布尔、整数或空。 */
    private fun findSender(clazz: Class<*>, request: Any): Method? =
            Reflect.matchingMethods(clazz) { isSender(it, request) }.maxByOrNull { score(it) }

    private fun isSender(method: Method, request: Any): Boolean {
        if (Reflect.isStatic(method)) return false
        val params = method.parameterTypes
        if (params.isEmpty() || params.size > 2) return false
        if (!params[0].isInstance(request)) return false
        if (params.size == 2 && params[1] != Integer.TYPE) return false
        return Reflect.isVoid(method) ||
                method.returnType == java.lang.Boolean.TYPE ||
                method.returnType == Integer.TYPE
    }

    /** 两个参数优于一个参数，返回布尔优于返回空。 */
    private fun score(method: Method): Int {
        var score = if (method.parameterTypes.size == 2) 4 else 0
        if (method.returnType == java.lang.Boolean.TYPE) score += 2
        return score
    }
}
