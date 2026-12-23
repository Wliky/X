package com.x.feature.wechat

import android.content.SharedPreferences

/** 按账号、动态与互动类型保存好友选择。 */
internal class SnsFakeSelection(private val preferences: (String) -> SharedPreferences) {
    fun read(account: String, snsId: String, likes: Boolean): Set<String> {
        if (account.isBlank() || snsId.isBlank()) return emptySet()
        return preferences(account).getStringSet(key(snsId, likes), emptySet())?.toSet().orEmpty()
    }

    fun write(account: String, snsId: String, likes: Boolean, selected: Set<String>): Boolean {
        if (account.isBlank() || snsId.isBlank()) return false
        val valid = selected.filter { it.isNotBlank() && !it.endsWith("@chatroom") && !SnsFakePersonas.isFake(it) }
                .take(SnsFakeGeneration.MAX_PER_SUBMIT).toSet()
        return preferences(account).edit().putStringSet(key(snsId, likes), valid).commit()
    }

    private fun key(snsId: String, likes: Boolean): String = "${if (likes) "likes" else "comments"}:$snsId"
}
