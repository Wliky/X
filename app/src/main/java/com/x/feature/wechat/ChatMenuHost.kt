package com.x.feature.wechat

import android.view.View
import com.x.core.Reflect
import com.x.core.XLog
import com.x.diagnostics.XDiagnostics
import com.x.feature.FeatureContext
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.lang.reflect.Field

private const val TAG = "X/ChatMenu"

/** 聊天长按菜单动作。 */
data class ChatMenuAction(
        val id: Int,
        val title: String,
        val key: String,
        val diagId: String,
        val iconNames: List<String> = emptyList(),
        val iconKind: MenuIconKind? = null,
        val moveToFront: Boolean = false,
        val moveAfter: String? = null,
        val moveBefore: String? = null,
        val fallbackToFront: Boolean = false,
        /** 菜单里已有同名项时接管它的点击，不再追加新项。 */
        val reuseTitle: String? = null,
        val accepts: (ChatBinding.MessageInfo?) -> Boolean = { true },
        val prepare: (View, Any?, ChatBinding.MessageInfo?) -> Boolean = { _, _, _ -> true },
        val proceedBeforeRun: Boolean = false,
        val run: (View?, Any?, ChatBinding.MessageInfo?) -> Boolean
)

/** 聊天绑定与长按菜单共用钩子。 */
object ChatMenuHost {

    /** 共享消息绑定。 */
    val binding = ChatBinding()

    private val actions = LinkedHashMap<Int, ChatMenuAction>()
    private val bindListeners = ArrayList<(View?, Int) -> Unit>()
    private val beforeBindListeners = ArrayList<(View?, Int) -> (() -> Unit)?>()

    @Volatile
    private var beforeListenerSnapshot: Array<(View?, Int) -> (() -> Unit)?> = emptyArray()

    /** 绑定回调的无锁快照，登记时整体替换。 */
    @Volatile
    private var listenerSnapshot: Array<(View?, Int) -> Unit> = emptyArray()

    /** holder 上的 itemView 字段，按类缓存，绑定回调每条消息都要取。 */
    private val holderItemViews = HashMap<Class<*>, Field?>()

    /** 原生菜单项编号 → 模块动作编号。 */
    private val aliases = HashMap<Int, Int>()

    @Volatile
    private var lastView: WeakReference<View>? = null

    private val lastMessage = MenuSnapshot<Any>()

    /**
     * 长按那一刻的消息快照。
     *
     * 只存 message 对象不行：宿主撤回后会把同一个对象原地改写成提示行（引用消息的正文
     * 甚至只剩一个数字），事后再读就拿不到原文了。这里存读出来的值对象。
     */
    private val lastInfo = MenuSnapshot<ChatBinding.MessageInfo>()

    /** 最近一次绑定的聊天列表适配器，供改写消息后刷新列表。 */
    @Volatile
    private var lastAdapter: WeakReference<Any>? = null

    /** 聊天列表适配器，取不到返回 null。 */
    fun adapter(): Any? = lastAdapter?.get()

    /** 最近一次长按消息的读取结果：优先用长按当时的快照，宿主改写后就取不到了。 */
    fun lastTappedInfo(): ChatBinding.MessageInfo? {
        lastInfo.current()?.let { return it }
        return lastMessage.current()?.let { binding.read(it) }
    }

    /** 登记菜单动作。 */
    fun register(context: FeatureContext, action: ChatMenuAction) {
        val owned = action.copy(accepts = { context.hooks.isActive && action.accepts(it) },
                prepare = { view, message, info ->
                    context.hooks.isActive && action.prepare(view, message, info)
                },
                run = { view, message, info -> context.hooks.isActive && action.run(view, message, info) })
        synchronized(actions) { actions[action.id] = owned }
        context.hooks.onRollback {
            synchronized(actions) { if (actions[action.id] === owned) actions.remove(action.id) }
        }
    }

    fun onBind(context: FeatureContext, listener: (View?, Int) -> Unit) {
        val owned: (View?, Int) -> Unit = { view, position ->
            if (context.hooks.isActive) listener(view, position)
        }
        synchronized(bindListeners) {
            bindListeners.add(owned)
            listenerSnapshot = bindListeners.toTypedArray()
        }
        context.hooks.onRollback {
            synchronized(bindListeners) {
                bindListeners.remove(owned)
                listenerSnapshot = bindListeners.toTypedArray()
            }
        }
    }

    /** 宿主绑定前还原消息行上的临时显示。 */
    internal fun onBeforeBind(context: FeatureContext, listener: (View?, Int) -> (() -> Unit)?) {
        val owned: (View?, Int) -> (() -> Unit)? = { view, position ->
            if (context.hooks.isActive) listener(view, position) else null
        }
        synchronized(beforeBindListeners) {
            beforeBindListeners.add(owned)
            beforeListenerSnapshot = beforeBindListeners.toTypedArray()
        }
        context.hooks.onRollback {
            synchronized(beforeBindListeners) {
                beforeBindListeners.remove(owned)
                beforeListenerSnapshot = beforeBindListeners.toTypedArray()
            }
        }
    }

    /** 取 itemView 字段，按 holder 类缓存。 */
    private fun itemViewFieldOf(holder: Any?): Field? {
        if (holder == null) return null
        val clazz = holder.javaClass
        if (holderItemViews.containsKey(clazz)) return holderItemViews[clazz]
        val found = Reflect.field(clazz, "itemView")
        holderItemViews[clazz] = found
        return found
    }

    /** 安装共享钩子。 */
    fun install(context: FeatureContext) {
        context.hooks.shared("wechat.chat_menu") { installShared(context.withHooks(it)) }
    }

    private fun installShared(context: FeatureContext) {
        binding.resolveMessageClass(context)
        val config = context.config
        val diagnostics = context.diagnostics
        val bind = context.target("chat_bind")
        val creates = context.targetList("message_menu_create").distinct()
        val clicks = context.targetList("message_menu_click").distinct()
        if (bind == null && creates.isEmpty() && clicks.isEmpty()) return
        if (bind != null) {
            context.hooks.hook(
                    bind,
                    XposedInterface.Hooker { chain ->
                        ChatBindLifecycle.run { cleanups ->
                            try {
                                val args = chain.getArgs()
                                val holder = args.getOrNull(0)
                                val position = Reflect.intOf(args.getOrNull(1)) ?: -1
                                val view = Reflect.read(holder, itemViewFieldOf(holder)) as? View
                                if (view != null) {
                                    for (listener in beforeListenerSnapshot) {
                                        try {
                                            listener(view, position)?.let { cleanups.add(it) }
                                        } catch (_: Throwable) {
                                            continue
                                        }
                                    }
                                }
                            } catch (_: Throwable) {
                            }
                            val result = chain.proceed()
                            try {
                                val args = chain.getArgs()
                                val holder = args.getOrNull(0)
                                val position = Reflect.intOf(args.getOrNull(1)) ?: -1
                                val owner = chain.getThisObject()
                                if (owner != null && lastAdapter?.get() !== owner) {
                                    lastAdapter = WeakReference(owner)
                                }
                                binding.remember(owner, holder, position)
                                val view = Reflect.read(holder, itemViewFieldOf(holder)) as? View
                                if (view != null) {
                                    for (listener in listenerSnapshot) {
                                        try {
                                            listener(view, position)
                                        } catch (_: Throwable) {
                                            continue
                                        }
                                    }
                                }
                            } catch (_: Throwable) {
                            }
                            result
                        }
                    },
                    "x.chat.bind"
            )
        }
        for ((index, create) in creates.withIndex()) {
            context.hooks.hook(
                    create,
                    XposedInterface.Hooker { chain ->
                        val result = chain.proceed()
                        try {
                            val args = chain.getArgs()
                            val menu = MenuSupport.menuOf(args)
                            val view = MenuSupport.viewOf(args)
                            if (menu != null && view != null) {
                                // 菜单项只按这次长按的这条消息判定；取不到消息就不注入，
                                // 否则会拿上一条长按的快照，把别的会话记录项也算进菜单。
                                lastView = WeakReference(view)
                                val message = binding.messageOf(view)
                                lastMessage.capture(message)
                                val group = MenuSupport.groupId(menu)
                                val current = binding.read(message)
                                lastInfo.capture(current)
                                val snapshot = synchronized(actions) { actions.values.toList() }
                                synchronized(aliases) { aliases.clear() }
                                for (action in snapshot) {
                                    if (!FeatureSwitch.on(config, action.key, false)) continue
                                    if (!action.prepare(view, message, current)) continue
                                    if (!action.accepts(current)) continue
                                    val reused = action.reuseTitle?.let {
                                        MenuSupport.findByTitle(menu, it)
                                    }
                                    if (reused != null) {
                                        synchronized(aliases) { aliases[reused.itemId] = action.id }
                                        // 原生项本来就有，位置仍按动作声明的顺序摆，
                                        // 否则会被微信放在列表后半段，与模块项混在一起。
                                        var moved = action.moveAfter?.let {
                                            MenuSupport.moveAfterTitle(menu, reused, it)
                                        } ?: false
                                        if (!moved) {
                                            moved = action.moveBefore?.let {
                                                MenuSupport.moveBeforeTitle(menu, reused, it)
                                            } ?: false
                                        }
                                        if (!moved && (action.moveToFront || action.fallbackToFront)) {
                                            MenuSupport.moveToFront(menu, reused)
                                        }
                                        XLog.d(
                                                TAG,
                                                "接管原生菜单项: ${reused.title} -> ${action.title}"
                                        )
                                        continue
                                    }
                                    MenuSupport.attach(
                                            menu, view, action.id, action.id, action.title,
                                            iconNames = action.iconNames,
                                            iconKind = action.iconKind,
                                            moveToFront = action.moveToFront,
                                            moveAfter = action.moveAfter,
                                            moveBefore = action.moveBefore,
                                            fallbackToFront = action.fallbackToFront,
                                            group = group
                                    )
                                }
                            }
                        } catch (_: Throwable) {
                        }
                        result
                    },
                    "x.chat.menu.create.$index"
            )
        }
        for ((index, click) in clicks.withIndex()) {
            context.hooks.hook(
                    click,
                    XposedInterface.Hooker { chain ->
                        val args = chain.getArgs()
                        val itemId = MenuSupport.itemId(args)
                        val action = actionOf(itemId)
                        if (action == null || !FeatureSwitch.on(config, action.key, false)) {
                            chain.proceed()
                        } else {
                            val view = MenuSupport.viewOf(args) ?: lastView?.get()
                            // 长按到点击之间列表可能重绑过，优先用长按时的消息快照，避免改到这一格新绑上来的消息。
                            val target = lastMessage.current() ?: binding.messageOf(view)
                            val info = binding.read(target)
                            ChatMenuDispatch.run(action.proceedBeforeRun, { chain.proceed() }, {
                                val handled = action.run(view, target, info)
                                if (handled) {
                                    XDiagnostics.hit(diagnostics, action.diagId)
                                    XLog.d(TAG, "菜单动作已处理：${action.title}")
                                }
                                handled
                            }, { XLog.e(TAG, "菜单动作分发失败", it) })
                        }
                    },
                    "x.chat.menu.click.$index"
            )
        }
        XLog.i(
                TAG,
                "聊天菜单通道就绪: bind=${bind != null} create=${creates.size} click=${clicks.size}"
        )
    }

    /** 菜单项编号可能是模块自己的，也可能是接管过来的原生项。 */
    private fun actionOf(itemId: Int?): ChatMenuAction? {
        if (itemId == null) return null
        val direct = synchronized(actions) { actions[itemId] }
        if (direct != null) return direct
        val mapped = synchronized(aliases) { aliases[itemId] } ?: return null
        return synchronized(actions) { actions[mapped] }
    }
}

/** 消息绑定生命周期的逆序清理。 */
internal object ChatBindLifecycle {
    fun <T> run(block: (MutableList<() -> Unit>) -> T): T {
        val cleanups = ArrayList<() -> Unit>()
        try {
            return block(cleanups)
        } finally {
            for (cleanup in cleanups.asReversed()) {
                try {
                    cleanup()
                } catch (_: Throwable) {
                }
            }
        }
    }
}
