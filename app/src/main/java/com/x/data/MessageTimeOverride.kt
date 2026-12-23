package com.x.data

/** 聊天界面原生时间条的表面显示覆盖记录。 */
data class MessageTimeOverride(
        val account: String,
        val msgId: Long,
        val format: String,
        val talker: String,
        val createTimeSeconds: Long,
        val overrideMillis: Long
) {
    val key: String get() = keyOf(account, msgId, format)

    val valid: Boolean get() = account.isNotBlank() && msgId > 0L && format.isNotBlank() &&
            talker.isNotBlank() && createTimeSeconds > 0L && overrideMillis > 0L

    fun matches(account: String, msgId: Long, talker: String?, createTimeSeconds: Long): Boolean =
            valid && this.account == account && this.msgId == msgId && this.talker == talker &&
                    this.createTimeSeconds == createTimeSeconds

    companion object {
        fun keyOf(account: String, msgId: Long, format: String): String = "$account:$msgId:$format"
    }
}
