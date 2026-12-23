package com.x.feature.wechat

import com.x.config.ConfigSource
import com.x.config.XSettings

/** 支付名单与毫秒延迟设置。 */
internal enum class PaymentKind(val mode: String, val whitelist: String, val blacklist: String, val delay: String) {
    RED_PACKET(XSettings.KEY_RED_PACKET_FILTER_MODE, XSettings.KEY_RED_PACKET_WHITELIST,
            XSettings.KEY_RED_PACKET_BLACKLIST, XSettings.KEY_RED_PACKET_DELAY_MS),
    TRANSFER(XSettings.KEY_TRANSFER_FILTER_MODE, XSettings.KEY_TRANSFER_WHITELIST,
            XSettings.KEY_TRANSFER_BLACKLIST, XSettings.KEY_TRANSFER_DELAY_MS)
}

internal object PaymentPolicy {
    fun mayComplete(owner: String, taskEpoch: Long, currentOwner: String, currentEpoch: Long,
                    enabled: Boolean, allowed: Boolean): Boolean =
            owner.isNotBlank() && owner == currentOwner && taskEpoch == currentEpoch && enabled && allowed

    fun incomingCard(type: Int, isSend: Int): Boolean = acceptsCard(type, isSend, PaymentKind.TRANSFER)

    fun allowsDirection(kind: PaymentKind, isSend: Int, grabSelf: Boolean = false): Boolean =
            isSend == 0 || (kind == PaymentKind.RED_PACKET && isSend == 1 && grabSelf)

    fun acceptsCard(type: Int, isSend: Int, kind: PaymentKind, grabSelf: Boolean = false): Boolean =
            type and 0xFFFF == 49 && allowsDirection(kind, isSend, grabSelf)

    fun grabSelf(config: ConfigSource): Boolean = config.getBoolean(
            XSettings.KEY_RED_PACKET_GRAB_SELF, XSettings.DEFAULT_RED_PACKET_GRAB_SELF)

    fun tokens(value: String): Set<String> = value.split('|', ',', '，', '\n', '\r')
            .map(String::trim).filter(String::isNotEmpty).toSet()

    fun allows(mode: String, whitelist: String, blacklist: String, talker: String, sender: String): Boolean {
        val ids = setOf(talker, sender).filter(String::isNotBlank)
        if (ids.isEmpty()) return false
        return when (mode.toIntOrNull() ?: 0) {
            0 -> true
            1 -> ids.any { it in tokens(whitelist) }
            2 -> ids.none { it in tokens(blacklist) }
            else -> false
        }
    }

    fun allows(config: ConfigSource, kind: PaymentKind, talker: String, sender: String, isSend: Int = 0): Boolean =
            allowsDirection(kind, isSend, grabSelf(config)) && allows(
                    config.getString(kind.mode, "0"), config.getString(kind.whitelist, ""),
                    config.getString(kind.blacklist, ""), talker, sender)

    fun delay(value: String): Long = value.trim().toLongOrNull()
            ?.coerceIn(0L, XSettings.MAX_PAYMENT_DELAY_MS.toLong()) ?: 0L

    fun remainingDelay(configured: Long, elapsed: Long): Long =
            (configured - elapsed.coerceAtLeast(0)).coerceAtLeast(0)
}
