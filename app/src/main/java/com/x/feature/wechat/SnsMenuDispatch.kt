package com.x.feature.wechat

import java.util.WeakHashMap

/** 朋友圈自定义菜单项的目标绑定、单次消费与界面派发。 */
internal class SnsMenuDispatch<T>(
    private val post: (() -> Unit) -> Unit,
    private val open: (Action, T?) -> Unit,
    private val onFailure: (Throwable) -> Unit
) {
    enum class Action(val itemId: Int) {
        LIKE(0x584E464C), COMMENT(0x584E4643), FORWARD(0x584E4646);

        companion object {
            fun of(itemId: Int): Action? = entries.firstOrNull { it.itemId == itemId }
        }
    }

    private val bindings = WeakHashMap<Any, T>()
    private val consumed = WeakHashMap<Any, Boolean>()
    private var generation = 0

    @Synchronized
    fun bind(item: Any?, target: T) {
        if (item == null) return
        bindings[item] = target
        consumed.remove(item)
    }

    @Synchronized
    fun clear() {
        generation++
        bindings.clear()
        consumed.clear()
    }

    fun run(item: Any?, itemId: Int, fallback: () -> T?, proceed: () -> Any?): Any? {
        val action = Action.of(itemId) ?: return proceed()
        try {
            val (target, capturedGeneration) = synchronized(this) {
                if (item != null && consumed.put(item, true) == true) return null
                (if (item == null) fallback() else bindings.remove(item) ?: fallback()) to generation
            }
            post {
                if (synchronized(this) { generation != capturedGeneration }) return@post
                try { open(action, target) } catch (error: Throwable) { onFailure(error) }
            }
        } catch (error: Throwable) {
            onFailure(error)
        }
        return null
    }
}
