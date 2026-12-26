package com.x.feature.wechat

import android.util.SparseArray
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageView
import com.x.config.XConfig
import com.x.core.Reflect
import com.x.core.XLog
import com.x.diagnostics.FeatureCapability
import com.x.diagnostics.XDiagnostics
import com.x.feature.Feature
import com.x.feature.FeatureContext
import com.x.feature.FeatureRegistry
import com.x.feature.FeatureSpec
import com.x.ui.ModuleIconDrawable
import com.x.ui.SettingsOverlay
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "X/PlusMenu"

/** 加号菜单入口：聊天首页右上角菜单里的模块设置。 */
class PlusMenuFeature : Feature {

    /** 功能元数据。 */
    override val spec: FeatureSpec = FeatureRegistry.find("plus_menu")!!

    /** 安装加号菜单注入与点击钩子。 */
    override fun install(context: FeatureContext) {
        val click = context.target("plus_menu_on_item_click")
        if (click == null) {
            XLog.w(TAG, "加号菜单点击入口未命中，功能不可用")
            FeatureCapability.runtimeFailure(spec.id, "加号菜单点击入口未命中", required = true)
            return
        }
        val diagnostics = context.diagnostics
        val id = spec.id
        val injector = PlusMenuInjector(context, click)
        injector.install()
        val handle = context.hooks.hook(
                click,
                XposedInterface.Hooker { chain ->
                    val args = chain.getArgs().toList()
                    val helper = chain.getThisObject()
                    injector.ensure(helper)
                    val position = Reflect.intOf(args.getOrNull(2)) ?: -1
                    val kind = injector.ourKindAt(helper, position)
                    if (kind == null) {
                        chain.proceed()
                    } else {
                        injector.dismiss(helper)
                        val view = args.filterIsInstance<View>().firstOrNull()
                        val activity = UiSupport.activityOf(view)
                        if (activity == null) {
                            XLog.w(TAG, "菜单点击缺少 Activity，无法打开页面")
                            chain.proceed()
                        } else {
                            SettingsOverlay.show(activity)
                            XDiagnostics.hit(diagnostics, id)
                            null
                        }
                    }
                },
                "x.plus_menu.click"
        )
        if (handle != null) {
            FeatureCapability.clearRuntime(spec.id, "加号菜单")
            XLog.d(TAG, "加号菜单入口已接管")
        } else {
            FeatureCapability.runtimeFailure(spec.id, "加号菜单钩子安装失败", required = true)
            XLog.i(TAG, "加号菜单钩子安装失败")
        }
    }
}

/** 加号菜单项注入：连续 key 追加、排到收付款之后、补图标。 */
internal class PlusMenuInjector(
        private val context: FeatureContext,
        private val click: Method
) {

    companion object {
        const val ITEM_ID = 0x7401
        const val TITLE = "模块设置"
        private const val ANCHOR_TITLE = "收付款"
    }

    private val hookedAdapters = HashSet<Class<*>>()
    private val identityFields = ConcurrentHashMap<Class<*>, ItemIdentity>()
    private val wrapperFields = ConcurrentHashMap<Class<*>, List<Field>>()

    private class ItemIdentity(val ints: List<Field>, val strings: List<Field>)

    private var dismissResolved = false
    private var dismissMethod: Method? = null

    /** 在适配器创建与菜单填充时机补项。 */
    fun install() {
        val helperClass = click.declaringClass
        val adapterMethod = findAdapterMethod(helperClass)
        if (adapterMethod != null) {
            try {
                context.hooks.hook(
                        adapterMethod,
                        XposedInterface.Hooker { chain ->
                            val result = chain.proceed()
                            ensure(chain.getThisObject())
                            result
                        },
                        "x.plus_menu.adapter"
                )
                XLog.i(TAG, "适配器补项钩子已安装：" + adapterMethod.name)
            } catch (t: Throwable) {
                XLog.w(TAG, "适配器补项钩子安装失败：" + t.message)
            }
        } else {
            XLog.w(TAG, "未找到适配器方法，改在菜单填充时补项")
        }
        hookFill(helperClass, true)
        var current: Class<*>? = helperClass.superclass
        while (current != null && current != Any::class.java) {
            hookFill(current, false)
            current = current.superclass
        }
    }

    private fun findAdapterMethod(helperClass: Class<*>): Method? {
        for (method in helperClass.declaredMethods) {
            if (Modifier.isStatic(method.modifiers)) continue
            if (method.parameterTypes.isNotEmpty()) continue
            if (!BaseAdapter::class.java.isAssignableFrom(method.returnType)) continue
            method.isAccessible = true
            return method
        }
        return null
    }

    /** 保证菜单数组里有启用的入口项且排在收付款之后。 */
    fun ensure(helper: Any?) {
        val items = itemsOf(helper) ?: return
        if (items.size() == 0) return
        val desired = LinkedHashMap<Int, String>()
        if (FeatureSwitch.on(context.config, XConfig.KEY_PLUS_MENU, XConfig.DEFAULT_PLUS_MENU)) {
            desired[ITEM_ID] = TITLE
        }
        val existing = LinkedHashMap<Int, Any>()
        val others = ArrayList<Any>()
        val before = ArrayList<Int>()
        for (index in 0 until items.size()) {
            val wrapper = items.valueAt(index)
            val kind = ourKind(wrapper)
            before.add(kind ?: 0)
            if (kind == null) others.add(wrapper)
            else if (kind in desired) existing[kind] = wrapper
        }
        val rebuilt = ArrayList<Any>(others)
        if (desired.isNotEmpty()) {
            val wanted = desired.entries.mapNotNull { (kind, title) ->
                existing[kind] ?: newWrapper(helper, kind, title)
            }
            val anchor = rebuilt.indexOfFirst { ANCHOR_TITLE == titleOf(it) }
            val at = if (anchor >= 0) anchor + 1 else rebuilt.size
            rebuilt.addAll(at.coerceIn(0, rebuilt.size), wanted)
        }
        val after = rebuilt.map { ourKind(it) ?: 0 }
        if (before == after) return
        items.clear()
        rebuilt.forEachIndexed { index, wrapper -> items.put(index, wrapper) }
        notifyAdapter(helper)
        if (desired.keys.any { kind -> before.none { it == kind } }) {
            XLog.i(TAG, "已追加菜单项：" + desired.values.joinToString("、") + "，当前 " + items.size() + " 项")
        }
    }

    /** 取点击位置对应的模块项编号，不是模块项返回空。 */
    fun ourKindAt(helper: Any?, position: Int): Int? {
        val items = itemsOf(helper) ?: return null
        if (position >= 0 && position < items.size()) {
            ourKind(items.valueAt(position))?.let { return it }
        }
        return ourKind(items.get(position))
    }

    /** 该点击位置是不是模块项。 */
    fun isOurs(helper: Any?, position: Int): Boolean = ourKindAt(helper, position) != null

    /** 关闭加号菜单。 */
    fun dismiss(helper: Any?) {
        val target = helper ?: return
        val method = findDismiss(target.javaClass) ?: return
        try {
            method.invoke(target)
        } catch (t: Throwable) {
            XLog.w(TAG, "关闭加号菜单失败：" + t.message)
        }
    }

    private fun hookFill(owner: Class<*>, afterProceed: Boolean) {
        for (method in owner.declaredMethods) {
            if (Modifier.isStatic(method.modifiers)) continue
            if (method.returnType != Boolean::class.javaPrimitiveType) continue
            val count = method.parameterTypes.size
            if (count != 0 && !(count == 1 && method.parameterTypes[0] == Int::class.javaPrimitiveType)) {
                continue
            }
            try {
                context.hooks.hook(
                        method,
                        XposedInterface.Hooker { chain ->
                            if (afterProceed) {
                                val result = chain.proceed()
                                ensure(chain.getThisObject())
                                result
                            } else {
                                ensure(chain.getThisObject())
                                chain.proceed()
                            }
                        },
                        "x.plus_menu.fill." + method.name
                )
            } catch (t: Throwable) {
                XLog.w(TAG, "补项钩子安装失败：" + method.name + " " + t.message)
            }
        }
    }

    private fun newWrapper(helper: Any?, kind: Int, title: String): Any? {
        val factory = itemFactory() ?: return null
        val itemClass = factory.returnType
        val item = newItem(itemClass, kind, title) ?: return null
        val items = itemsOf(helper)
        val sample = if (items != null && items.size() > 0) {
            (0 until items.size()).map { items.valueAt(it) }.firstOrNull { ourKind(it) == null }
        } else null
        if (sample == null) return item
        val wrapperClass = sample.javaClass
        if (wrapperClass != itemClass) {
            val wrapper = try {
                val constructor = wrapperClass.getDeclaredConstructor(itemClass)
                constructor.isAccessible = true
                constructor.newInstance(item)
            } catch (_: Throwable) {
                null
            }
            if (wrapper != null) return wrapper
        }
        return item
    }

    private fun itemFactory(): Method? {
        for (method in click.declaringClass.declaredMethods) {
            if (method.parameterTypes.size != 1) continue
            if (method.parameterTypes[0] != Int::class.javaPrimitiveType) continue
            val type = method.returnType
            if (type.isPrimitive || type == Void.TYPE) continue
            if (!hasItemConstructor(type)) continue
            return method
        }
        return null
    }

    private fun hasItemConstructor(type: Class<*>): Boolean = type.declaredConstructors.any { candidate ->
        val params = candidate.parameterTypes
        val five = params.size == 5 &&
                params[0] == Int::class.javaPrimitiveType && params[1] == String::class.java &&
                params[2] == String::class.java &&
                params[3] == Int::class.javaPrimitiveType && params[4] == Int::class.javaPrimitiveType
        val six = params.size == 6 &&
                params[0] == Int::class.javaPrimitiveType && params[1] == String::class.java &&
                params[2] == String::class.java &&
                params[3] == Int::class.javaPrimitiveType && params[4] == Int::class.javaPrimitiveType &&
                params[5] == String::class.java
        five || six
    }

    private fun newItem(type: Class<*>, id: Int, title: String): Any? {
        for (constructor in type.declaredConstructors) {
            val params = constructor.parameterTypes
            try {
                constructor.isAccessible = true
                if (params.size == 5) return constructor.newInstance(id, title, "", 0, 0)
                if (params.size == 6) return constructor.newInstance(id, title, "", 0, 0, "")
            } catch (_: Throwable) {
            }
        }
        return null
    }

    private fun ourKind(wrapper: Any?): Int? {
        val item = itemOf(wrapper) ?: return null
        val identity = identityOf(item.javaClass)
        for (field in identity.ints) {
            try {
                val value = field.getInt(item)
                if (value == ITEM_ID) return value
            } catch (_: Throwable) {
            }
        }
        for (field in identity.strings) {
            try {
                val value = field.get(item)
                if (TITLE == value) return ITEM_ID
            } catch (_: Throwable) {
            }
        }
        return null
    }

    /** 菜单项的编号与标题字段按类缓存，避免每行视图都扫一遍反射字段。 */
    private fun identityOf(type: Class<*>): ItemIdentity = identityFields.getOrPut(type) {
        val ints = ArrayList<Field>()
        val strings = ArrayList<Field>()
        var current: Class<*>? = type
        while (current != null && current != Any::class.java) {
            for (field in current.declaredFields) {
                if (Modifier.isStatic(field.modifiers)) continue
                try {
                    field.isAccessible = true
                } catch (_: Throwable) {
                    continue
                }
                if (field.type == Int::class.javaPrimitiveType) ints.add(field)
                if (field.type == String::class.java) strings.add(field)
            }
            current = current.superclass
        }
        ItemIdentity(ints, strings)
    }

    private fun itemOf(wrapper: Any?): Any? {
        if (wrapper == null) return null
        val fields = wrapperFields.getOrPut(wrapper.javaClass) { wrapperFieldCandidates(wrapper.javaClass) }
        for (field in fields) {
            val value = try {
                field.get(wrapper)
            } catch (_: Throwable) {
                null
            } ?: continue
            val name = value.javaClass.name
            if (!name.startsWith("java.") && !name.startsWith("android.")) return value
        }
        return wrapper
    }

    private fun wrapperFieldCandidates(type: Class<*>): List<Field> {
        val candidates = ArrayList<Field>()
        var current: Class<*>? = type
        while (current != null && current != Any::class.java) {
            for (field in current.declaredFields) {
                if (Modifier.isStatic(field.modifiers)) continue
                if (field.type.isPrimitive || field.type == String::class.java) continue
                if (View::class.java.isAssignableFrom(field.type)) continue
                try {
                    field.isAccessible = true
                } catch (_: Throwable) {
                    continue
                }
                candidates.add(field)
            }
            current = current.superclass
        }
        return candidates
    }

    private fun titleOf(wrapper: Any?): String? {
        val item = itemOf(wrapper) ?: return null
        for (field in identityOf(item.javaClass).strings) {
            return try {
                field.get(item) as? String
            } catch (_: Throwable) {
                null
            }
        }
        return null
    }

    @Suppress("UNCHECKED_CAST")
    private fun itemsOf(helper: Any?): SparseArray<Any>? {
        var current: Class<*>? = helper?.javaClass ?: click.declaringClass
        while (current != null && current != Any::class.java) {
            for (field in current.declaredFields) {
                if (!SparseArray::class.java.isAssignableFrom(field.type)) continue
                field.isAccessible = true
                val value = try {
                    if (Modifier.isStatic(field.modifiers)) field.get(null) else field.get(helper)
                } catch (_: Throwable) {
                    null
                }
                if (value is SparseArray<*>) return value as SparseArray<Any>
            }
            current = current.superclass
        }
        return null
    }

    private fun notifyAdapter(helper: Any?) {
        val adapter = adapterOf(helper) as? BaseAdapter ?: return
        installIcon(helper)
        try {
            adapter.notifyDataSetChanged()
        } catch (_: Throwable) {
        }
    }

    private fun adapterOf(helper: Any?): Any? {
        var current: Class<*>? = helper?.javaClass ?: click.declaringClass
        while (current != null && current != Any::class.java) {
            for (field in current.declaredFields) {
                if (Modifier.isStatic(field.modifiers)) continue
                if (!BaseAdapter::class.java.isAssignableFrom(field.type)) continue
                field.isAccessible = true
                val value = try {
                    field.get(helper)
                } catch (_: Throwable) {
                    null
                }
                if (value is BaseAdapter) return value
            }
            current = current.superclass
        }
        return null
    }

    private fun installIcon(helper: Any?) {
        val adapter = adapterOf(helper) ?: return
        synchronized(hookedAdapters) {
            if (!hookedAdapters.add(adapter.javaClass)) return
        }
        val getView = findGetView(adapter.javaClass) ?: return
        try {
            context.hooks.hook(
                    getView,
                    XposedInterface.Hooker { chain ->
                        val result = chain.proceed()
                        try {
                            if (result is View) {
                                val args = chain.getArgs().toList()
                                val position = Reflect.intOf(args.getOrNull(0)) ?: -1
                                val owner = helperOf(chain.getThisObject())
                                if (owner != null && isOurs(owner, position)) {
                                    applyIcon(result)
                                }
                            }
                        } catch (_: Throwable) {
                        }
                        result
                    },
                    "x.plus_menu.icon"
            )
            XLog.i(TAG, "加号菜单图标钩子已安装")
        } catch (t: Throwable) {
            XLog.w(TAG, "加号菜单图标钩子安装失败：" + t.message)
        }
    }

    private fun helperOf(adapter: Any?): Any? {
        val owner = adapter ?: return null
        var current: Class<*>? = owner.javaClass
        while (current != null && current != Any::class.java) {
            for (field in current.declaredFields) {
                if (Modifier.isStatic(field.modifiers)) continue
                val value = try {
                    field.isAccessible = true
                    field.get(owner)
                } catch (_: Throwable) {
                    null
                } ?: continue
                if (value.javaClass == click.declaringClass) return value
            }
            current = current.superclass
        }
        return null
    }

    private fun findGetView(type: Class<*>): Method? {
        var current: Class<*>? = type
        while (current != null && current != Any::class.java) {
            for (method in current.declaredMethods) {
                if (method.name != "getView" || method.parameterTypes.size != 3) continue
                val params = method.parameterTypes
                if (params[0] == Int::class.javaPrimitiveType &&
                        View::class.java.isAssignableFrom(params[1]) &&
                        ViewGroup::class.java.isAssignableFrom(params[2]) &&
                        View::class.java.isAssignableFrom(method.returnType)) {
                    method.isAccessible = true
                    return method
                }
            }
            current = current.superclass
        }
        return null
    }

    private fun applyIcon(view: View) {
        val icon = findImageView(view) ?: return
        icon.visibility = View.VISIBLE
        icon.colorFilter = null
        icon.setImageDrawable(ModuleIconDrawable(icon.context))
    }

    private fun findImageView(view: View): ImageView? {
        if (view is ImageView) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                val found = findImageView(view.getChildAt(index))
                if (found != null) return found
            }
        }
        return null
    }

    private fun findDismiss(helperClass: Class<*>): Method? {
        if (dismissResolved) return dismissMethod
        dismissResolved = true
        val candidates = ArrayList<Method>()
        var current: Class<*>? = helperClass.superclass
        while (current != null && current != Any::class.java) {
            for (method in current.declaredMethods) {
                if (Modifier.isStatic(method.modifiers)) continue
                if (method.parameterTypes.isNotEmpty()) continue
                if (method.returnType != Void.TYPE) continue
                candidates.add(method)
            }
            current = current.superclass
        }
        dismissMethod = if (candidates.size == 1) {
            candidates[0]
        } else {
            candidates.firstOrNull { it.name == "a" }
        }
        dismissMethod?.isAccessible = true
        if (dismissMethod == null) {
            XLog.w(TAG, "未定位加号菜单关闭方法，候选 " + candidates.size + " 个")
        }
        return dismissMethod
    }
}
