package com.x.feature.wechat

import android.view.View
import com.x.core.Reflect
import com.x.core.XLog
import com.x.feature.FeatureContext
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.WeakHashMap

/** 聊天消息读取。 */
class ChatBinding {

    /** 消息快照。 */
    data class MessageInfo(
            val createTimeSeconds: Long,
            val type: Int,
            val isSend: Int,
            val talker: String?,
            val content: String?,
            val imgPath: String?,
            val msgId: Long,
            val raw: Any,
            val msgSvrId: Long = 0L,
            val createTimeMillis: Long = createTimeSeconds * 1000L,
            val sender: String? = null
    ) {
        /** 消息是否来自群聊会话。 */
        val isRoom: Boolean get() = isRoomTalker(talker)
    }

    /** 消息时间绘制所需字段。 */
    data class TimeInfo(
            val createTimeSeconds: Long,
            val type: Int,
            val talker: String?,
            val msgId: Long = 0L
    )

    private val messageByView = WeakHashMap<View, Any>()

    /** 宿主消息实体类，由消息查询锚点注入；未注入时退回静态类名比较。 */
    @Volatile
    private var messageClass: Class<*>? = null

    /** 适配器类 → 「按 position 取消息」方法，形状找不到时记住 null 不再重扫。 */
    @Volatile
    private var messageAtCache: Pair<Class<*>, Method?>? = null

    /** 取消息查询锚点的返回类型作为消息实体类，锚点缺失时保留静态类名。 */
    fun resolveMessageClass(context: FeatureContext) {
        messageClass = context.target("message_identity")?.returnType
        messageAtCache = null
    }

    /** 登记绑定关系。 */
    fun remember(adapter: Any?, holder: Any?, position: Int) {
        val view = itemView(holder) ?: return
        val message = messageAt(adapter, position)
        synchronized(messageByView) {
            if (message == null) messageByView.remove(view) else messageByView[view] = message
        }
    }

    /** 仅匹配已绑定的消息行根视图。 */
    internal fun boundMessage(row: View): Any? = synchronized(messageByView) { messageByView[row] }

    /** 按视图查消息。 */
    fun messageOf(view: View?): Any? {
        var current = view
        var depth = 0
        while (current != null && depth < 24) {
            val found = boundMessage(current)
            if (found != null) return found
            current = current.parent as? View
            depth++
        }
        return null
    }

    /** 读消息快照。 */
    fun read(message: Any?): MessageInfo? {
        if (message == null) return null
        val clazz = message.javaClass
        val at = createTimeMillis(message, clazz)
        val content = readNamed(message, clazz, "field_content") as? String
        val isSend = intOf(readNamed(message, clazz, "field_isSend")) ?: 0
        return MessageInfo(
                createTimeSeconds = at / 1000L,
                type = intOf(invokeNamed(message, clazz, "getType")) ?: 0,
                isSend = isSend,
                talker = readNamed(message, clazz, "field_talker") as? String,
                content = content,
                imgPath = readNamed(message, clazz, "field_imgPath") as? String,
                msgId = longOf(readNamed(message, clazz, "field_msgId")) ?: 0L,
                msgSvrId = longOf(readNamed(message, clazz, "field_msgSvrId")) ?: 0L,
                raw = message,
                createTimeMillis = at,
                sender = if (isSend == 1) null else senderOf(message, clazz, content)
        )
    }

    private fun senderOf(message: Any, clazz: Class<*>, content: String?): String? {
        for (name in SENDER_FIELDS) {
            val value = readNamed(message, clazz, name) as? String
            if (!value.isNullOrBlank()) return value
        }
        return senderPrefix(content).ifEmpty { null }
    }

    /** 只读消息时间绘制需要的字段。 */
    fun timeOf(message: Any?): TimeInfo? {
        if (message == null) return null
        val clazz = message.javaClass
        return TimeInfo(
                createTimeSeconds = createTimeMillis(message, clazz) / 1000L,
                type = intOf(invokeNamed(message, clazz, "getType")) ?: 0,
                talker = readNamed(message, clazz, "field_talker") as? String,
                msgId = msgIdOf(message)
        )
    }

    /** 只读消息 id：按位置扫描适配器时用，省掉整套快照反射。 */
    fun msgIdOf(message: Any?): Long {
        if (message == null) return 0L
        return longOf(readNamed(message, message.javaClass, "field_msgId")) ?: 0L
    }

    /** 写消息内容。 */
    fun writeContent(message: Any?, content: String): Boolean {
        if (message == null) return false
        return Reflect.write(message, cachedField(message.javaClass, "field_content"), content)
    }

    /**
     * 按位置读适配器里的消息。
     *
     * 优先调适配器自己的「position → 消息实体」方法：菜单里改的就是它渲染的那份
     * 对象，写字段才会立刻反映到气泡上。宿主方法名随版本变，按形状找——
     * 单个 int 参数、返回消息实体。形状不唯一时退回旧的字段路径。
     */
    fun messageAt(adapter: Any?, position: Int): Any? {
        if (adapter == null || position < 0) return null
        val direct = messageAtMethod(adapter)
        if (direct != null) {
            val message = try {
                direct.invoke(adapter, position)
            } catch (_: Throwable) {
                null
            }
            if (message != null) return message
        }
        val listOwner = Reflect.read(adapter, cachedField(adapter.javaClass, "I")) ?: return null
        val items = Reflect.read(listOwner, cachedField(listOwner.javaClass, "o")) as? List<*>
                ?: return null
        val item = items.getOrNull(position) ?: return null
        val wrapper = Reflect.read(item, cachedField(item.javaClass, "d")) ?: return null
        return Reflect.read(wrapper, cachedField(wrapper.javaClass, "b"))
    }

    private fun messageAtMethod(adapter: Any): Method? {
        val clazz = adapter.javaClass
        messageAtCache?.let { if (it.first == clazz) return it.second }
        val intType = Int::class.javaPrimitiveType
        val matched = ArrayList<Method>()
        var type: Class<*>? = clazz
        while (type != null && type != Any::class.java) {
            for (method in type.declaredMethods) {
                if (method.parameterTypes.size == 1 && method.parameterTypes[0] == intType &&
                        returnsMessage(method.returnType)) {
                    method.isAccessible = true
                    matched.add(method)
                }
            }
            type = type.superclass
        }
        val method = matched.firstOrNull { it.name == "getItem" } ?: matched.singleOrNull()
        if (method == null && matched.isNotEmpty()) {
            XLog.w(TAG, "按位置取消息的候选不唯一：" + matched.joinToString(",") { it.name })
        }
        messageAtCache = clazz to method
        return method
    }

    /** 返回类型是否为锚点给出的消息实体类。 */
    private fun returnsMessage(type: Class<*>): Boolean = messageClass == type

    /** 取 holder 上的 itemView。 */
    fun itemView(holder: Any?): View? {
        if (holder == null) return null
        return Reflect.read(holder, cachedField(holder.javaClass, ITEM_VIEW)) as? View
    }

    private fun createTimeMillis(message: Any, clazz: Class<*>): Long {
        val raw = longOf(invokeNamed(message, clazz, "getCreateTime")) ?: return 0L
        return if (raw > SECONDS_UPPER_BOUND) raw else raw * 1000L
    }

    private fun invokeNamed(target: Any, clazz: Class<*>, name: String): Any? =
            Reflect.invoke(target, Reflect.methodByCount(clazz, name, 0))

    private fun readNamed(target: Any, clazz: Class<*>, name: String): Any? =
            Reflect.read(target, cachedField(clazz, name))

    private fun cachedField(clazz: Class<*>, name: String): Field? = Reflect.field(clazz, name)

    private fun intOf(value: Any?): Int? = Reflect.intOf(value)

    private fun longOf(value: Any?): Long? = Reflect.longOf(value)

    companion object {
        private const val TAG = "X/ChatBinding"

        private const val ITEM_VIEW = "itemView"

        private const val SECONDS_UPPER_BOUND = 100_000_000_000L

        private val SENDER_FIELDS = arrayOf("field_fromUsername", "field_sender", "field_from")

        /** 群聊会话的 talker 形态。 */
        fun isRoomTalker(talker: String?): Boolean {
            val value = talker ?: return false
            return value.endsWith("@chatroom") || value.endsWith("@im.chatroom")
        }

        /** 取群消息 `发送者:\n` 前缀里的发送者 ID。 */
        fun senderPrefix(content: String?): String {
            val text = content.orEmpty()
            val separator = text.indexOf(":\n")
            val xmlStart = text.indexOf("<msg")
            if (separator !in 1..80 || (xmlStart >= 0 && separator > xmlStart)) return ""
            return text.substring(0, separator).trim()
        }

        /** 去掉群消息的 `发送者:\n` 前缀，XML 内容的主体会保留。 */
        fun stripSenderPrefix(content: String?): String {
            val text = content.orEmpty()
            val separator = text.indexOf(":\n")
            val xmlStart = text.indexOf("<msg")
            return if (separator in 1..63 && (xmlStart < 0 || separator < xmlStart)) {
                text.substring(separator + 2)
            } else {
                text
            }
        }
    }
}
