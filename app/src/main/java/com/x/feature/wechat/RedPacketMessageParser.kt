package com.x.feature.wechat

import java.net.URI
import java.net.URLDecoder

internal data class RedPacketMessageInfo(val sendId: String, val nativeUrl: String, val talker: String,
                                        val sender: String, val messageType: Int, val channelId: Int,
                                        val headImage: String, val senderTitle: String, val isUnion: Boolean)

/** 后台红包请求所需的消息参数。 */
internal object RedPacketMessageParser {
    fun parse(message: ChatBinding.MessageInfo, owner: String = "", grabSelf: Boolean = false): RedPacketMessageInfo? {
        if (!PaymentPolicy.acceptsCard(message.type, message.isSend, PaymentKind.RED_PACKET, grabSelf)) return null
        if (message.isSend == 1 && owner.isBlank()) return null
        val content = message.content.orEmpty()
        val body = MessageXml.bodyOf(content, message.isSend)
        if (MessageXml.isTransfer(body)) return null
        val url = MessageXml.xmlTag(body, "nativeurl")
        if (url.isBlank()) return null
        val query = runCatching {
            URI(url).rawQuery.orEmpty().split('&').associate {
                URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('=', ""), "UTF-8")
            }
        }.getOrNull() ?: return null
        if (MessageXml.appMsgSubtype(body) != 2001 && !url.contains("hongbao", true) && !url.contains("wxhb", true)) return null
        val id = query["sendid"].orEmpty().ifBlank { MessageXml.xmlTag(body, "sendid") }
        val talker = message.talker.orEmpty()
        if (id.isBlank() || talker.isBlank()) return null
        val sender = if (message.isSend == 1) owner else MessageXml.xmlTag(body, "fromusername")
                .ifBlank { query["sendusername"].orEmpty() }
                .ifBlank { message.sender.orEmpty() }
                .ifBlank { MessageXml.groupPrefix(content, message.isSend)?.removeSuffix(":\n").orEmpty() }.ifBlank { talker }
        return RedPacketMessageInfo(id, url, talker, sender, query["msgtype"]?.toIntOrNull() ?: 1,
                query["channelid"]?.toIntOrNull() ?: 1, MessageXml.xmlTag(body, "headimgurl"),
                MessageXml.xmlTag(body, "sendertitle"), MessageXml.xmlTag(body, "sceneid") == "1005" ||
                        MessageXml.xmlTag(body, "union_source").isNotBlank() || url.contains("union", true))
    }
}
