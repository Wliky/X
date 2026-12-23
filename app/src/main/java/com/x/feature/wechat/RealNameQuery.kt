package com.x.feature.wechat

import com.x.adapt.wechat.BeforeTransferFields
import com.x.core.Reflect
import com.x.core.XLog
import com.x.feature.FeatureContext
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicLong

/** 实名查询：借微信转账前查询场景换取实名，场景来自锚点 before_transfer_scene。 */
class RealNameQuery(
        private val context: FeatureContext,
        private val tag: String
) {

    private class PendingEntry(val generation: Long, val onResult: (String?) -> Unit)

    /** 场景实例到回调；响应里没解析到姓名时以 null 回调，调用方据此提示失败。 */
    private val pending = Collections.synchronizedMap(WeakHashMap<Any, PendingEntry>())

    /** 代次：清理挂起查询后，旧响应一律丢弃。 */
    private val generation = AtomicLong()

    @Volatile
    private var constructor: Constructor<*>? = null

    @Volatile
    private var installed = false

    /** 安装响应钩子，场景或回调缺失时返回 false。 */
    fun install(): Boolean {
        val scene = context.targetClass(SCENE_TARGET) ?: run {
            XLog.w(tag, "实名查询场景未命中")
            return false
        }
        val ctor = scene.declaredConstructors.firstOrNull {
            it.parameterTypes.size == 2 &&
                    it.parameterTypes[0] == String::class.java &&
                    it.parameterTypes[1] == String::class.java
        }?.apply { isAccessible = true }
        if (ctor == null) {
            XLog.w(tag, "实名查询场景缺少双字符串构造器：${scene.name}")
            return false
        }
        val callback = Reflect.matchingMethods(scene) { isResponse(it) }.firstOrNull()
        if (callback == null) {
            XLog.w(tag, "实名查询场景缺少响应回调：${scene.name}")
            return false
        }
        val handle = context.hooks.optionalHook(
                callback,
                XposedInterface.Hooker { chain ->
                    val result = chain.proceed()
                    val target = chain.getThisObject()
                    val listener = if (target == null) null else pending.remove(target)
                    if (target != null && listener != null && listener.generation == generation.get()) {
                        val name = RealNameTailLogic.acceptable(parse(target))
                        if (name.isEmpty()) {
                            XLog.w(tag, "实名响应里没有可用姓名，按未查到处理")
                            listener.onResult(null)
                        } else {
                            XLog.i(tag, "实名响应已解析，姓名长度=${name.length}")
                            XLog.sample(tag) { "实名响应：$name" }
                            listener.onResult(name)
                        }
                    }
                    result
                },
                "x.real_name.query.response"
        )
        if (handle == null) return false
        constructor = ctor
        installed = true
        XLog.i(
                tag,
                "实名查询已接管: ${scene.name}#${callback.name}，队列就绪=${WeChatNetQueue.ready()}"
        )
        return true
    }

    /** 发起查询，回调在宿主线程执行。 */
    fun query(wxid: String, room: String, onResult: (String?) -> Unit): Boolean {
        if (!installed) return false
        val ctor = constructor ?: return false
        val scene = try {
            ctor.newInstance(wxid, room)
        } catch (t: Throwable) {
            XLog.w(tag, "实名查询场景创建失败：${XLog.errorType(t)}")
            return false
        }
        pending[scene] = PendingEntry(generation.get(), onResult)
        if (WeChatNetQueue.send(scene)) {
            XLog.i(tag, "已发起实名查询：$wxid")
            return true
        }
        pending.remove(scene)
        XLog.w(tag, "网络队列未就绪，暂不能主动查询")
        return false
    }

    /** 作废全部挂起查询：旧响应不再回调。 */
    fun cancelAll() {
        generation.incrementAndGet()
        pending.clear()
    }

    /** 从响应里取姓名：先按已知字段，再按形状兜底。 */
    private fun parse(scene: Any): String {
        val response = Reflect.read(
                scene,
                Reflect.field(scene.javaClass, BeforeTransferFields.RESPONSE)
        )
        nameOf(response)?.let { return it }
        for (field in Reflect.allFields(scene.javaClass)) {
            if (Modifier.isStatic(field.modifiers)) continue
            if (field.type.isPrimitive || field.type == String::class.java) continue
            val value = Reflect.read(scene, field) ?: continue
            if (value.javaClass.name.startsWith("java.")) continue
            nameOf(value)?.let { return it }
        }
        return ""
    }

    private fun nameOf(holder: Any?): String? {
        if (holder == null) return null
        val direct = Reflect.read(
                holder,
                Reflect.field(holder.javaClass, BeforeTransferFields.NAME)
        ) as? String
        if (!direct.isNullOrBlank() && RealNameTailLogic.looksLikeName(direct)) return direct
        for (field in Reflect.allFields(holder.javaClass)) {
            if (field.type != String::class.java) continue
            val value = Reflect.read(holder, field) as? String ?: continue
            if (RealNameTailLogic.looksLikeName(value)) return value
        }
        return null
    }

    private fun isResponse(method: Method): Boolean {
        val types = method.parameterTypes
        if (types.size < 4) return false
        for (index in 0 until 3) {
            if (types[index] != java.lang.Integer.TYPE) return false
        }
        return types[3] == String::class.java
    }

    private companion object {
        /** 转账前查询场景的锚点 id。 */
        const val SCENE_TARGET = "before_transfer_scene"
    }
}
