package com.x.feature.wechat

import com.x.feature.FeatureContext

/** 与通用联系人选择器共用的朋友圈好友池。 */
internal object SnsFakeContacts {
    fun load(context: FeatureContext, account: String): Array<Array<String>> =
            load(HostWriteApi(context), account)

    internal fun load(api: HostWriteApi, account: String): Array<Array<String>> {
        if (account.isBlank()) return emptyArray()
        return api.aiConversations(account, contacts = true)
                .filterNot { it.group }
                .map { arrayOf(it.id, it.name) }
                .toTypedArray()
    }
}
