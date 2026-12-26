package com.x.feature.wechat

import com.x.core.XLog
import com.x.feature.FeatureContext
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.net.URL
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 在小程序的 JS 运行时上追加一段脚本。
 *
 * 宿主每次把脚本交给运行时都会经过运行时的求值方法，钩子在其返回后取同一个运行时实例，
 * 调用实例自己的字符串求值方法投递脚本，脚本于是在该运行时的全局作用域执行。
 */
internal object AppBrandScriptInjector {

    /** 小程序 JS 运行时基类，求值方法都定义在这里。 */
    private const val RUNTIME_ID = "appbrand_js_runtime"

    /**
     * 每个运行时上已经投递过脚本的功能。
     *
     * <p>按功能分别记账：同一个运行时上，多个功能各要投递自己的脚本。</p>
     */
    private val injected = Collections.synchronizedMap(WeakHashMap<Any, MutableSet<String>>())

    /** 本进程已经报告过的运行时缺失。 */
    private val warned = ConcurrentHashMap.newKeySet<String>()

    private fun warnOnce(tag: String, message: String) {
        if (warned.add("$tag|$message")) XLog.w(tag, message)
    }

    /**
     * 安装投递钩子。
     *
     * @param script 每次投递的脚本文本
     * @param enabled 每次投递前实时判定开关，关闭时不投递
     * @param onInjected 脚本投递成功后的回调，调用方自行控制日志频次
     */
    fun install(
            context: FeatureContext,
            script: String,
            tag: String,
            hookId: String,
            enabled: () -> Boolean,
            onInjected: () -> Unit
    ) {
        val runtime = context.targetClass(RUNTIME_ID) ?: run {
            warnOnce(tag, "小程序 JS 运行时未命中")
            return
        }
        val entries = ArrayList<Method>(2)
        runtime.declaredMethods.firstOrNull(::isBatchMethod)?.let(entries::add)
        runtime.declaredMethods.firstOrNull(::isEvaluateMethod)?.let(entries::add)
        if (entries.isEmpty()) {
            warnOnce(tag, "运行时求值方法未命中：${runtime.name}")
            return
        }
        val probeLogged = AtomicBoolean(false)
        var installed = 0
        for (entry in entries) {
            val handle = context.hooks.hook(
                    entry,
                    XposedInterface.Hooker { chain ->
                        val result = chain.proceed()
                        val self = chain.thisObject ?: return@Hooker result
                        if (probeLogged.compareAndSet(false, true)) {
                            XLog.i(tag, "运行时求值已触发：${entry.name}")
                        }
                        if (!enabled()) {
                            return@Hooker result
                        }
                        // 自己投递的那次也走同一个方法，先登记再调用以免递归。
                        val alreadyInjected = synchronized(injected) {
                            val done = injected.getOrPut(self) { HashSet() }
                            !done.add(hookId)
                        }
                        if (alreadyInjected) {
                            return@Hooker result
                        }
                        try {
                            val evaluate = self.javaClass.methods.firstOrNull(::isEvaluateMethod)
                                    ?: run {
                                forget(self, hookId)
                                return@Hooker result
                            }
                            // 来源地址传 null 时运行时直接求值字符串本身。
                            evaluate.invoke(self, null, script, null)
                            onInjected()
                        } catch (t: Throwable) {
                            forget(self, hookId)
                            XLog.w(tag, "脚本投递失败：${t.javaClass.simpleName}: ${t.message}")
                        }
                        result
                    },
                    "$hookId.${entry.name}"
            )
            if (handle != null) installed++
        }
        if (installed == 0) {
            warnOnce(tag, "运行时求值钩子安装失败")
        }
    }

    /** 撤销某个功能在某次投递失败后的登记，让下次求值时重试。 */
    private fun forget(runtime: Any, hookId: String) {
        synchronized(injected) {
            val done = injected[runtime] ?: return
            done.remove(hookId)
            if (done.isEmpty()) {
                injected.remove(runtime)
            }
        }
    }

    /** 运行时批量求值：(ArrayList, String, 回调) -> void，排除以 Runnable 为回调的重载。 */
    private fun isBatchMethod(method: Method): Boolean =
            method.returnType == Void.TYPE &&
                    method.parameterCount == 3 &&
                    method.parameterTypes[0] == ArrayList::class.java &&
                    method.parameterTypes[1] == String::class.java &&
                    method.parameterTypes[2] != Runnable::class.java

    /** 运行时执行字符串脚本：(URL, String, ValueCallback) -> void。 */
    private fun isEvaluateMethod(method: Method): Boolean =
            method.returnType == Void.TYPE &&
                    method.parameterCount == 3 &&
                    method.parameterTypes[0] == URL::class.java &&
                    method.parameterTypes[1] == String::class.java
}
