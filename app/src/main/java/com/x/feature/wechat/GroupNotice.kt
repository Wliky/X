package com.x.feature.wechat

/** 本人发送各事件的默认文案与可用变量。 */
internal enum class GroupNotice(
        val title: String,
        val defaultText: String,
        val cardTitle: String,
        val cardSubtitle: String
) {
    LEAVE("成员退群",
            "{group}退群通知\n用户：{nickname}\n昵称：{name}\nID：{id}\n时间：{time}",
            "{group}退群通知",
            "{name}退出了群聊\n{id}\n{time}"),
    RENAME("群昵称变化",
            "{group}改名通知：\n用户：{nickname}\n昵称：{name}\n新昵称：{newName}\nID：{id}\n时间：{time}",
            "{group}改名通知",
            "{name}将群昵称设置为{newName}\n{time}");

    val variables: Map<String, String> by lazy {
        buildMap {
            put("{nickname}", "微信昵称")
            put("{name}", "昵称")
            if (this@GroupNotice == RENAME) put("{newName}", "新昵称")
            put("{id}", "用户ID")
            put("{group}", "群名称")
            put("{time}", "时间")
        }
    }

    fun validate(text: String) {
        require(text.length <= 500) { "${title}模板最多 500 个字符" }
        val unknown = token.findAll(text).firstOrNull { it.value !in variables }
        require(unknown == null) { "${title}模板不支持 ${unknown?.value}" }
    }

    fun render(template: String?, change: GroupActivity.Change, time: () -> String,
               group: () -> String, nickname: () -> String): String {
        val rawName by lazy { nickname() }
        val publicName by lazy { rawName.ifBlank { "有成员" } }
        val name by lazy { change.before.ifBlank { publicName } }
        val source = template?.takeIf { it.isNotBlank() } ?: defaultText
        return token.replace(source) {
            when (it.value) {
                "{nickname}" -> publicName
                "{name}" -> name
                "{newName}" -> change.after.orEmpty().ifBlank { publicName }
                "{id}" -> change.member
                "{group}" -> group()
                "{time}" -> time()
                else -> it.value
            }
        }.trim()
    }

    fun renderCardTitle(template: String?, change: GroupActivity.Change, time: () -> String,
                        group: () -> String, nickname: () -> String): String =
            renderCardTemplate(template?.takeIf { it.isNotBlank() } ?: cardTitle,
                    change, time, group, nickname)

    fun renderCardSubtitle(template: String?, change: GroupActivity.Change, time: () -> String,
                           group: () -> String, nickname: () -> String): String =
            renderCardTemplate(template?.takeIf { it.isNotBlank() } ?: cardSubtitle,
                    change, time, group, nickname)

    private fun renderCardTemplate(source: String, change: GroupActivity.Change, time: () -> String,
                                   group: () -> String, nickname: () -> String): String {
        val publicName = nickname().trim().ifBlank { "有成员" }
        val after = change.after
        val shown = if (after == null) publicName else change.before.ifBlank { publicName }
        val fresh = after?.ifBlank { publicName } ?: publicName
        return token.replace(source) {
            when (it.value) {
                "{nickname}" -> publicName
                "{name}" -> shown
                "{newName}" -> fresh
                "{id}" -> change.member
                "{group}" -> group()
                "{time}" -> time()
                else -> it.value
            }
        }.trim()
    }

    private companion object {
        val token = Regex("""\{[^{}\s]+\}""")
    }
}

/** 本机系统提示的固定文案。 */
internal object GroupSystemNotice {
    private const val UNKNOWN_NAME = "有成员"

    fun render(change: GroupActivity.Change, publicName: () -> String,
               link: ((String, String) -> String)?): String {
        val public = publicName().trim().ifBlank { UNKNOWN_NAME }
        val after = change.after
        val shown = if (after == null) public else change.before.ifBlank { public }
        val linked = link?.invoke(shown, change.member) ?: MessageXml.escapeXml(shown)
        return if (after == null) {
            linked + "退出了群聊"
        } else {
            linked + "设置群内昵称为\"" +
                    MessageXml.escapeXml(after.ifBlank { public }) + "\""
        }
    }
}

/** 本机提示里的成员主页链接。 */
internal object GroupActivityLinks {
    const val PREFIX = "weixin://weixinhongbao/x/group_activity/"
    private const val COLOR = "#54688F"
    private const val SEPARATOR = '/'

    /** 成员昵称对应的可点击文本。 */
    fun text(name: String, room: String, member: String): String =
            "<_wc_custom_link_ color=\"$COLOR\" href=\"${uri(room, member)}\">" +
                    "${MessageXml.escapeXml(name)}</_wc_custom_link_>"

    /** 群与成员编码后的链接地址。 */
    fun uri(room: String, member: String): String =
            PREFIX + encode(room) + SEPARATOR + encode(member)

    /** 解析本模块的成员主页链接。 */
    fun parse(uri: String): Pair<String, String>? {
        if (!uri.startsWith(PREFIX)) return null
        val rest = uri.substring(PREFIX.length).substringBefore('?')
        val split = rest.indexOf(SEPARATOR)
        if (split <= 0) return null
        val room = decode(rest.substring(0, split))
        val member = decode(rest.substring(split + 1))
        if (!ProfilePageLogic.isRoom(room) || member.isBlank() || ProfilePageLogic.isRoom(member)) return null
        return room to member
    }

    private fun encode(value: String): String =
            java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private fun decode(value: String): String =
            runCatching { java.net.URLDecoder.decode(value, "UTF-8") }.getOrDefault("")

    private val stringFields = java.util.concurrent.ConcurrentHashMap<Class<*>, List<java.lang.reflect.Field>>()

    /** 从点击参数或其字段中取出本模块的成员主页链接。 */
    fun find(args: List<Any?>): String? {
        for (arg in args) {
            val text = (arg as? CharSequence)?.toString() ?: continue
            if (text.startsWith(PREFIX)) return text
        }
        for (arg in args) {
            if (arg == null || arg is CharSequence || arg.javaClass.name.startsWith("android.")) continue
            for (field in fieldsOf(arg.javaClass)) {
                val value = runCatching { field.get(arg) }.getOrNull() as? CharSequence ?: continue
                val text = value.toString()
                if (text.startsWith(PREFIX)) return text
            }
        }
        return null
    }

    private fun fieldsOf(type: Class<*>): List<java.lang.reflect.Field> {
        stringFields[type]?.let { return it }
        val found = ArrayList<java.lang.reflect.Field>()
        var current: Class<*>? = type
        while (current != null && current != Any::class.java) {
            for (field in current.declaredFields) {
                if (!CharSequence::class.java.isAssignableFrom(field.type)) continue
                if (runCatching { field.isAccessible = true }.isFailure) continue
                found.add(field)
            }
            current = current.superclass
        }
        val fields = found.toList()
        stringFields[type] = fields
        return fields
    }
}
