package com.x.feature.wechat

import com.x.ai.AiText
import com.x.feature.NoticeRenderer
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** 本人发送的群内可见消息样式。 */
internal enum class GroupSendStyle(val title: String) {
    TEXT("文字"),
    CARD("卡片")
}

/** 当前微信账号的本机提示开关、选中群聊与本人发送范围。 */
@Serializable
internal data class GroupActivityPolicy(
        val local: Boolean = true,
        val localRooms: Set<String> = emptySet(),
        val send: Set<String> = emptySet(),
        val autoSend: Boolean = false,
        val sendStyle: GroupSendStyle = GroupSendStyle.TEXT,
        val sendTemplates: Map<GroupNotice, String> = emptyMap(),
        val cardTemplates: Map<GroupNotice, String> = emptyMap(),
        val cardSubtitles: Map<GroupNotice, String> = emptyMap()
) {
    fun localActive(room: String) = local && (localRooms.isEmpty() || room in localRooms)

    fun activeSend(room: String) = autoSend && room in send

    fun deliver(room: String, changes: List<GroupActivity.Change>, active: () -> Boolean,
                groupName: (String) -> String, publicName: (String) -> String,
                insert: (String) -> Boolean, submit: (String) -> Unit,
                now: Long = System.currentTimeMillis() / 1000L,
                memberLink: ((String, String) -> String)? = null,
                localRefresh: () -> Unit = {},
                submitCard: (String, String, String) -> Unit = { title, subtitle, _ ->
                    submit(if (subtitle.isBlank()) title else title + "\n" + subtitle)
                }) {
        if (changes.isEmpty() || !active()) return
        var localInserted = false
        if (localActive(room)) {
            for (change in changes) {
                if (!active()) return
                val text = GroupSystemNotice.render(change, { publicName(change.member) }, memberLink)
                if (!active()) return
                if (insert(text)) localInserted = true
            }
        }
        if (!activeSend(room)) {
            if (localInserted && active()) localRefresh()
            return
        }
        val time by lazy { NoticeRenderer.formatTime(TIME_FORMAT, now) }
        val groupTitle by lazy { groupName(room).ifBlank { "本群" } }
        if (sendStyle == GroupSendStyle.CARD) {
            for (change in changes) {
                if (!active()) return
                val title = change.event.renderCardTitle(cardTemplates[change.event], change,
                        { time }, { groupTitle }, { publicName(change.member) })
                val subtitle = change.event.renderCardSubtitle(cardSubtitles[change.event], change,
                        { time }, { groupTitle }, { publicName(change.member) })
                if (!active()) return
                submitCard(title, subtitle, change.member)
            }
            return
        }
        val text = changes.joinToString("\n\n") { change ->
            change.event.render(sendTemplates[change.event], change,
                    { time }, { groupTitle }, { publicName(change.member) })
        }
        if (!active()) return
        submit(text)
    }

    private fun validateSettings() {
        require(send.size <= 200 && send.all(AiText::groupChat)) { "本人发送的群聊设置无效" }
        require(localRooms.size <= 200 && localRooms.all(AiText::groupChat)) { "系统提示的群聊设置无效" }
        sendTemplates.forEach { (event, text) -> event.validate(text) }
        cardTemplates.forEach { (event, text) -> event.validate(text) }
        cardSubtitles.forEach { (event, text) -> event.validate(text) }
    }

    fun save(raw: String, owner: String): String {
        require(owner.isNotBlank())
        validateSettings()
        val values = (runCatching { decode(raw) }.getOrNull() ?: emptyMap()) + (owner to this)
        return Json.encodeToString(values).also { require(it.length <= 16384) { "选择的群聊过多，请减少后重试" } }
    }

    companion object {
        private fun decode(raw: String): Map<String, GroupActivityPolicy> =
                if (raw.isBlank()) emptyMap() else Json.decodeFromString<Map<String, GroupActivityPolicy>>(raw).also { map ->
                    map.forEach { (id, policy) ->
                        require(id.isNotBlank()) { "群成员动态账号无效" }
                        policy.validateSettings()
                    }
                }

        fun read(raw: String, owner: String): GroupActivityPolicy =
                runCatching { decode(raw)[owner] }.getOrNull() ?: GroupActivityPolicy()

        fun validate(raw: String) { decode(raw) }

        private const val TIME_FORMAT = "yyyy-MM-dd HH:mm:ss"
    }
}
