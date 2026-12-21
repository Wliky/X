package com.x.ui

import android.app.Activity
import android.content.Intent
import com.x.core.XLog
import com.x.hook.HookManager
import com.x.hook.HookRuntime
import io.github.libxposed.api.XposedInterface

object HostResultBridge {

    private const val TAG = "X-Result"

    private val hooked = HashSet<Class<*>>()

    private val pending = HashMap<Int, (Intent?) -> Unit>()

    @JvmStatic
    fun prepare(activity: Activity, code: Int, handler: (Intent?) -> Unit): Boolean {
        val manager = HookRuntime.hooks() ?: return false
        pending[code] = handler
        hook(activity.javaClass, manager)
        hook(Activity::class.java, manager)
        return true
    }

    @JvmStatic
    fun cancel(code: Int) {
        pending.remove(code)
    }

    private fun hook(clazz: Class<*>, manager: HookManager) {
        if (!hooked.add(clazz)) {
            return
        }
        clazz.declaredMethods
                .filter { it.name == "onActivityResult" && it.parameterTypes.size == 3 }
                .forEach { method ->
                    manager.hook(method, XposedInterface.Hooker { chain ->
                        val result = chain.proceed()
                        dispatch(chain.args)
                        result
                    }, "x.host.result")
                }
    }

    private fun dispatch(args: List<Any?>) {
        val code = args.getOrNull(0) as? Int ?: return
        val handler = pending.remove(code) ?: return
        val data = args.getOrNull(2) as? Intent
        val ok = (args.getOrNull(1) as? Int) == Activity.RESULT_OK
        try {
            handler(if (ok) data else null)
        } catch (throwable: Throwable) {
            XLog.w(TAG, "处理回传失败 code=0x${Integer.toHexString(code)} ${XLog.errorType(throwable)}")
        }
    }
}
