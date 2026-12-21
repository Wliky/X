package com.x.feature.wechat

/** 群成员动态的 type 5 链接卡片内容。 */
internal object GroupActivityCard {

    /** 标题与副标题分别写入卡片标题和描述，右上角显示发送者头像。 */
    fun xml(title: String, subtitle: String = "", avatarUrl: String = ""): String =
            MessageTailLogic.plainAppMsgXml(title, subtitle, avatarUrl)
}

/** 群成员动态卡片发送，后台线程直调宿主应用消息入口。 */
internal class GroupCardSender(
        private val loader: ClassLoader
) {

    /** 发送一张群成员动态卡片，返回微信是否受理。 */
    fun send(talker: String, title: String, subtitle: String, avatarUrl: String): Boolean {
        val send = QuoteReplay.sender(loader) ?: throw IllegalStateException("未找到应用消息发送入口")
        val appMsg = QuoteReplay.parse(send.parameterTypes[0], GroupActivityCard.xml(title, subtitle, avatarUrl))
                ?: throw IllegalStateException("卡片 XML 解析失败")
        val args = QuoteReplay.arguments(send, appMsg, talker, "X_group_" + System.currentTimeMillis())
        val invoked = send.invoke(null, *args)
        val result = invoked as? android.util.Pair<*, *>
                ?: throw IllegalStateException("微信未返回发送结果")
        val code = (result.first as? Number)?.toInt() ?: -1
        if (code != 0) throw IllegalStateException("微信发送返回 code=$code")
        return true
    }
}
