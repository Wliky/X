package com.x.feature.wechat

import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap

/** 仅供朋友圈本地渲染使用的内存联系人。 */
internal object SnsFakeIdentity {
    private data class Key(val type: Class<*>, val username: String, val name: String)
    private val contacts = ConcurrentHashMap<Key, Any>()

    fun contact(type: Class<*>, username: String, name: String): Any? {
        if (!SnsFakePersonas.isFake(username) || name.isBlank() || Modifier.isAbstract(type.modifiers)) return null
        val key = Key(type, username, name)
        contacts[key]?.let { return it }
        return runCatching {
            val constructor = type.getDeclaredConstructor().apply { isAccessible = true }
            val contact = constructor.newInstance()
            check(write(contact, "field_username", username))
            check(write(contact, "field_nickname", name))
            write(contact, "field_conRemark", name)
            if (contacts.size >= 512) contacts.clear()
            contacts.putIfAbsent(key, contact) ?: contact
        }.getOrNull()
    }

    private fun write(target: Any, name: String, value: String): Boolean {
        var owner: Class<*>? = target.javaClass
        while (owner != null) {
            try {
                val field = owner.getDeclaredField(name)
                if (field.type != String::class.java || Modifier.isStatic(field.modifiers)) return false
                field.isAccessible = true
                field.set(target, value)
                return true
            } catch (_: NoSuchFieldException) {
                owner = owner.superclass
            }
        }
        return false
    }
}
