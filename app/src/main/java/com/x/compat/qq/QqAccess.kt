package com.x.compat.qq

import android.view.View
import android.view.ViewGroup
import com.x.core.Reflect
import com.x.core.XLog
import org.json.JSONArray
import org.json.JSONObject
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.ArrayList
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * QQ 消息模型的反射访问面。
 *
 * NT 内核把契约层类名保留为明文（`MsgRecord`、`MsgElement`、`Contact`、`JsonGrayElement` 等），
 * 因此按明文名加载、按字段名读写即可，不依赖 dex 扫描。
 */
object QqAccess {

    private const val TAG = "X/QqAccess"

    /** 超过这个量级的时间值按毫秒处理。 */
    private const val MILLIS_THRESHOLD = 100_000_000_000L

    /** 按序号查库时一次取回的消息条数。 */
    private const val SEQ_WINDOW = 3

    private const val CLS_RECORD = "com.tencent.qqnt.kernel.nativeinterface.MsgRecord"
    private const val CLS_MSG_ELEMENT = "com.tencent.qqnt.kernel.nativeinterface.MsgElement"
    private const val CLS_TEXT_ELEMENT = "com.tencent.qqnt.kernel.nativeinterface.TextElement"
    private const val CLS_ELEMENT_TYPE = "com.tencent.qqnt.kernel.nativeinterface.ElementType"
    private const val CLS_ADD_TIP_CALLBACK =
            "com.tencent.qqnt.kernel.nativeinterface.IAddJsonGrayTipMsgCallback"

    /** 灰条元素类，按版本先后尝试：契约层有的在 kernelpublic，有的仍在 kernel。 */
    private val CLS_JSON_GRAY_ELEMENT = arrayOf(
            "com.tencent.qqnt.kernelpublic.nativeinterface.JsonGrayElement",
            "com.tencent.qqnt.kernel.nativeinterface.JsonGrayElement"
    )
    private val CLS_XML_TO_JSON_PARAM = arrayOf(
            "com.tencent.qqnt.kernelpublic.nativeinterface.XmlToJsonParam",
            "com.tencent.qqnt.kernel.nativeinterface.XmlToJsonParam"
    )
    private const val CLS_KERNEL_SERVICE = "com.tencent.qqnt.kernel.api.IKernelService"

    /** 内核消息服务接口：运行时拿到的是它的实现类，方法定义在接口上。 */
    private const val CLS_KERNEL_MSG_SERVICE =
            "com.tencent.qqnt.kernel.nativeinterface.IKernelMsgService"

    /** 界面层灰条接口，内核通道不可用时的兜底。 */
    private const val CLS_GRAY_TIP_BUILDER =
            "com.tencent.qqnt.graytips.local.LocalGrayTip\$LocalGrayTipBuilder"
    private const val CLS_GRAY_TIP = "com.tencent.qqnt.graytips.local.LocalGrayTip"
    private const val CLS_GRAY_TIP_API = "com.tencent.qqnt.graytips.api.INtGrayTipApi"
    private const val CLS_APP_RUNTIME = "mqq.app.AppRuntime"
    private const val CLS_JSON_GRAY_MSG_INFO =
            "com.tencent.qqnt.kernel.nativeinterface.JsonGrayMsgInfo"
    private const val CLS_QROUTE = "com.tencent.mobileqq.qroute.QRoute"
    private const val CLS_CONTACT = "com.tencent.qqnt.kernelpublic.nativeinterface.Contact"

    /** JSON 灰条插入方法的参数排布。 */
    private const val LAYOUT_PLAIN = 0
    private const val LAYOUT_INFO = 1
    private const val LAYOUT_EXT = 2
    private const val CLS_MSG_CALLBACK =
            "com.tencent.qqnt.kernel.nativeinterface.IMsgOperateCallback"
    private const val CLS_OPERATE_CALLBACK =
            "com.tencent.qqnt.kernel.nativeinterface.IOperateCallback"
    private const val CLS_MOBILE_QQ = "mqq.app.MobileQQ"

    /** 内核会话的 Java 代理：所有推送都从这里进入宿主。 */
    private const val CLS_WRAPPER_SESSION_PROXY =
            "com.tencent.qqnt.kernel.nativeinterface.IQQNTWrapperSession\$CppProxy"

    /** 消息门面实现：legacy 撤回通知挂在这里。 */
    private const val CLS_MSG_FACADE_IMPL =
            "com.tencent.mobileqq.msg.api.impl.MessageFacadeImpl"

    private const val CLS_MOBILE_QQ_LEGACY = "com.tencent.mobileqq.app.MobileQQ"

    /** 消息记录合成 AIO 列表项的转换器（默认包下的 Kotlin 单例）。 */
    private const val CLS_MSG_LIST_UTIL = "MsgListUtil"

    /** 单聊与群聊的会话类型，其余取值都不是正常聊天会话。 */
    private const val CHATTYPE_C2C = 1
    private const val CHATTYPE_GROUP = 2

    /** 宿主改写撤回消息时用的消息类型与子类型。 */
    private const val REVOKE_TIP_TYPE = 5
    private const val REVOKE_TIP_SUB_TYPE = 4

    const val TEXT_MSG_TYPE = 2
    const val TEXT_MSG_SUB_TYPE = 1

    /** 服务号、服务号子号与 QQ 通知的会话类型。 */
    private const val CHATTYPE_SERVICE_ASSISTANT = 118
    private const val CHATTYPE_SERVICE_ASSISTANT_SUB = 201
    private const val CHATTYPE_QQ_NOTIFY = 132

    /** 承载聊天内容的元素；一个都不出现说明这条记录是卡片推送。 */
    private val CHAT_ELEMENTS = listOf(
            "textElement",
            "faceElement",
            "marketFaceElement",
            "picElement",
            "pttElement",
            "avRecordElement",
            "videoElement",
            "fileElement",
            "replyElement",
            "walletElement",
            "multiForwardMsgElement",
            "shareLocationElement",
            "giphyElement"
    )

    /**
     * 能按原元素直接重发的元素，口径与宿主「转发」对齐：能转发的就能复读。
     *
     * `replyElement` 一并重发，引用消息因此连引用一起复读：元素里记着被引用消息的
     * id 与序号，宿主按这些字段重新解析出引用块。
     *
     * `arkElement` 与 `structMsgElement` 是分享卡片（链接、小程序、音乐、结构化消息），
     * 卡片内容自包含在元素里，重发时宿主按原样渲染，因此同样放行。
     *
     * `videoElement`、`avRecordElement` 与 `multiForwardMsgElement` 是视频、录屏与合并
     * 转发，元素自带媒体信息或转发标识，宿主能按原样发出。红包（`walletElement`）宿主
     * 连转发都不提供，这里也不放行。
     */
    private val SENDABLE_ELEMENTS = setOf(
            "textElement",
            "faceElement",
            "marketFaceElement",
            "picElement",
            "pttElement",
            "videoElement",
            "avRecordElement",
            "fileElement",
            "giphyElement",
            "shareLocationElement",
            "replyElement",
            "arkElement",
            "structMsgElement",
            "multiForwardMsgElement"
    )

    private val LIST_UPDATE_IMPLS = listOf(
            "com.tencent.qqnt.kernel.api.impl.mu",
            "com.tencent.qqnt.msg.j"
    )

    /** 非文字消息在提示里的占位名。 */
    private val ELEMENT_LABELS = listOf(
            "picElement" to "[图片]",
            "pttElement" to "[语音]",
            "videoElement" to "[视频]",
            "fileElement" to "[文件]",
            "arkElement" to "[卡片]",
            "replyElement" to "[回复]"
    )

    @Volatile
    private var cachedLoader: ClassLoader? = null

    @Volatile
    private var cachedRecord: Class<*>? = null

    // ---------------- 记录字段 ----------------

    private fun recordClass(loader: ClassLoader): Class<*>? {
        if (cachedLoader === loader && cachedRecord != null) return cachedRecord
        val type = Reflect.classOf(CLS_RECORD, loader)
        cachedLoader = loader
        cachedRecord = type
        return type
    }

    private fun field(loader: ClassLoader, name: String): Field? =
            Reflect.field(recordClass(loader), name)

    /** 消息 id。 */
    fun msgId(loader: ClassLoader, record: Any?): Long =
            number(Reflect.read(record, field(loader, "msgId")))

    /** 消息序号，撤回坐标以它为准。 */
    fun msgSeq(loader: ClassLoader, record: Any?): Long =
            number(Reflect.read(record, field(loader, "msgSeq")))

    /** 消息类型。 */
    fun msgType(loader: ClassLoader, record: Any?): Int =
            number(Reflect.read(record, field(loader, "msgType"))).toInt()

    /** 发送方向：1 自己发出，2 收到。 */
    fun sendType(loader: ClassLoader, record: Any?): Int =
            number(Reflect.read(record, field(loader, "sendType"))).toInt()

    /** 消息子类型。 */
    fun subMsgType(loader: ClassLoader, record: Any?): Int =
            number(Reflect.read(record, field(loader, "subMsgType"))).toInt()

    /** 发送者 uid。 */
    fun sender(loader: ClassLoader, record: Any?): String =
            Reflect.read(record, field(loader, "senderUid")) as? String ?: ""

    /** 发送者 uin，与账号 uin 同一套编号。 */
    fun senderUin(loader: ClassLoader, record: Any?): String =
            Reflect.read(record, field(loader, "senderUin"))?.toString().orEmpty()

    /** 当前登录账号 uin。 */
    fun currentUin(loader: ClassLoader, app: Any?): String {
        if (app == null) return ""
        val method = Reflect.methodOrNull(
                Reflect.classOf("mqq.app.AppRuntime", loader), "getCurrentUin"
        ) ?: return ""
        return try {
            (method.invoke(app) as? String) ?: ""
        } catch (throwable: Throwable) {
            XLog.w(TAG, "取 currentUin 失败：${throwable.javaClass.simpleName}")
            ""
        }
    }

    /** 发送者显示名，按备注、群名片、昵称的顺序取第一个非空的。 */
    fun senderName(loader: ClassLoader, record: Any?): String {
        for (name in arrayOf("sendRemarkName", "sendMemberName", "sendNickName")) {
            val value = Reflect.read(record, field(loader, name)) as? String
            if (!value.isNullOrBlank()) return value
        }
        // 私聊没有成员名片，会话名就是对方昵称。
        val peer = Reflect.read(record, field(loader, "peerName")) as? String
        if (!peer.isNullOrBlank()) return peer
        return ""
    }

    /**
     * 判定消息里的 uid 是不是当前账号。
     *
     * 账号接口给的是 uin，消息体里是带 `u_` 前缀的 NT uid，两种写法都要认。
     */
    fun isSelf(uid: String, candidate: String): Boolean {
        if (uid.isEmpty() || candidate.isEmpty()) return false
        if (candidate == uid) return true
        return candidate.removePrefix("u_") == uid.removePrefix("u_")
    }

    /** 会话 uid，单聊是对方 uid，群聊是群号。 */
    fun peerUid(loader: ClassLoader, record: Any?): String =
            Reflect.read(record, field(loader, "peerUid")) as? String ?: ""

    /** 会话类型：1 单聊，2 群聊。 */
    fun chatType(loader: ClassLoader, record: Any?): Int {
        val value = Reflect.read(record, field(loader, "chatType")) as? Int ?: 0
        if (value != 0) return value
        val peer = peerUid(loader, record)
        return if (peer.length > 5 && peer.all { it.isDigit() }) 2 else 1
    }

    /**
     * 从气泡 ViewHolder 取当前消息项。
     *
     * 返回类型带 `getMsgRecord` 的零参方法或字段就是消息项入口，不依赖宿主混淆后的方法名。
     */
    fun bubbleMessage(holder: Any): Any? {
        val type = holder.javaClass
        val getters = Reflect.matchingMethods(type) { method ->
            method.parameterCount == 0 && !Modifier.isStatic(method.modifiers) &&
                    !View::class.java.isAssignableFrom(method.returnType) &&
                    Reflect.methodUp(method.returnType, "getMsgRecord") != null
        }
        for (getter in getters) {
            val value = Reflect.invoke(holder, getter)
            if (value != null) return value
        }
        val field = Reflect.findField(type) { candidate ->
            !Modifier.isStatic(candidate.modifiers) &&
                    !View::class.java.isAssignableFrom(candidate.type) &&
                    Reflect.methodUp(candidate.type, "getMsgRecord") != null
        }
        return Reflect.read(holder, field)
    }

    /** 从气泡 ViewHolder 取整行容器视图。 */
    fun bubbleView(holder: Any): ViewGroup? {
        val type = holder.javaClass
        val item = Reflect.findField(type) { field ->
            field.name == "itemView" && View::class.java.isAssignableFrom(field.type)
        }
        (Reflect.read(holder, item) as? ViewGroup)?.let { return it }
        val getters = Reflect.matchingMethods(type) { method ->
            method.parameterCount == 0 && !Modifier.isStatic(method.modifiers) &&
                    View::class.java.isAssignableFrom(method.returnType)
        }
        for (getter in getters) {
            val view = Reflect.invoke(holder, getter)
            if (view is ViewGroup) return view
        }
        return null
    }

    /** 从 AIO 消息项取消息记录。 */
    fun msgRecord(loader: ClassLoader, item: Any?): Any? {
        if (item == null) return null
        val getter = Reflect.methodUp(item.javaClass, "getMsgRecord") ?: return null
        return try {
            getter.invoke(item)
        } catch (_: Throwable) {
            null
        }
    }

    /** 消息时间；NT 不同版本分别给秒或毫秒，取值后统一归一成秒。 */
    fun msgTime(loader: ClassLoader, record: Any?): Long =
            seconds(number(Reflect.read(record, field(loader, "msgTime"))))

    /** 把秒与毫秒两种量级的时间值统一成秒。 */
    fun seconds(value: Long): Long = if (value >= MILLIS_THRESHOLD) value / 1000L else value

    /** 把消息类型与子类型写回记录。 */
    fun setMsgType(loader: ClassLoader, record: Any?, value: Int, sub: Int): Boolean {
        val main = field(loader, "msgType") ?: return false
        val ok = writeNumber(record, main, value.toLong())
        val subOk = writeNumber(record, field(loader, "subMsgType"), sub.toLong())
        return ok && subOk
    }

    /** 按字段声明类型写数值：宿主用 long 存类型，直接写 Int 会被字段写入拒绝。 */
    private fun writeNumber(record: Any?, field: Field?, value: Long): Boolean {
        if (field == null) return false
        val written: Any = when (field.type) {
            Long::class.javaPrimitiveType, Long::class.javaObjectType -> value
            else -> value.toInt()
        }
        return Reflect.write(record, field, written)
    }

    // ---------------- 元素 ----------------

    /** 元素列表副本。 */
    fun elements(loader: ClassLoader, record: Any?): List<Any?>? {
        val raw = Reflect.read(record, field(loader, "elements")) as? List<*> ?: return null
        return ArrayList(raw)
    }

    /** 元素列表写回。 */
    fun setElements(loader: ClassLoader, record: Any?, list: List<Any?>?): Boolean {
        val target = field(loader, "elements") ?: return false
        if (list == null) return false
        return Reflect.write(record, target, ArrayList(list))
    }

    /** 元素种类，按字段名拼起来，用来核对记录类型与元素是否配套。 */
    fun elementKinds(loader: ClassLoader, record: Any?): String {
        val list = elements(loader, record) ?: return ""
        return list.joinToString("+") { element ->
            if (element == null) {
                "null"
            } else {
                elementNames(element).firstOrNull { it != "textElement" } ?: "textElement"
            }
        }
    }

    /** 普通文字的记录类型，兼容旧存档的文字类型。 */
    fun isTextType(type: Int, subType: Int): Boolean =
            (type == TEXT_MSG_TYPE && subType == TEXT_MSG_SUB_TYPE) || (type == 1 && subType == 0)

    /** 元素列表是否只含文字。 */
    fun isPlainText(list: List<Any?>?): Boolean {
        if (list.isNullOrEmpty()) return false
        var hasText = false
        for (element in list) {
            if (element == null) return false
            val names = elementNames(element)
            if (names.isEmpty() || names.any { it != "textElement" }) return false
            hasText = true
        }
        return hasText
    }

    /** 元素列表拼正文，多条元素以换行连接。 */
    fun textOfElements(list: List<Any?>): String {
        val builder = StringBuilder()
        for (element in list) {
            val text = textOfElement(element)
            if (text.isNullOrEmpty()) continue
            if (builder.isNotEmpty()) builder.append('\n')
            builder.append(text)
        }
        return builder.toString()
    }

    private fun textOfElement(element: Any?): String? {
        if (element == null) return null
        val text = readNamed(readNamed(element, "textElement"), "content") as? String
        if (!text.isNullOrEmpty()) return text
        // 表情有自己的名字，取名字比统一写「表情」更贴近原文。
        readNamed(element, "faceElement")?.let { face ->
            return faceLabel(readNamed(face, "faceText") as? String)
        }
        readNamed(element, "marketFaceElement")?.let { face ->
            val name = (readNamed(face, "faceName") as? String)?.trim().orEmpty()
            return if (name.isEmpty()) "[表情]" else "[$name]"
        }
        if (readNamed(element, "giphyElement") != null) return "[动画表情]"
        readNamed(element, "picElement")?.let { pic ->
            val subtype = (readNamed(pic, "picSubType") as? Number)?.toInt() ?: 0
            val emojiUrl = readNamed(pic, "emojiWebUrl") as? String
            val summary = (readNamed(pic, "summary") as? String).orEmpty()
            return if (subtype == 1 || !emojiUrl.isNullOrBlank() ||
                    summary.startsWith("[动画表情]") || summary.startsWith("[表情]")) {
                "[动画表情]"
            } else "[图片]"
        }
        for ((name, label) in ELEMENT_LABELS) {
            if (readNamed(element, name) != null) return label
        }
        return null
    }

    /** 系统表情的提示文字：`faceText` 形如 `/微笑`，取中文名包成 `[微笑]`。 */
    private fun faceLabel(raw: String?): String {
        val name = raw.orEmpty().trim().trim('/').trim(':').trim()
        if (name.isEmpty()) return "[表情]"
        val han = name.any { it.code in 0x4E00..0x9FFF }
        return if (han) "[$name]" else "[表情]"
    }

    /** 按字段名读元素内的对象，字段名在 NT 契约层保留明文。 */
    private fun readNamed(instance: Any?, name: String): Any? =
            Reflect.read(instance, Reflect.field(instance?.javaClass, name))

    /** 记录是否能按原内容再发一次；只有白名单里的元素才放行，其余一律不给入口。 */
    fun canResend(loader: ClassLoader, record: Any?): Boolean {
        val list = elements(loader, record) ?: return false
        if (list.isEmpty()) return false
        for (element in list) {
            if (element == null) continue
            val names = elementNames(element)
            if (names.isEmpty()) return false
            for (name in names) {
                if (name !in SENDABLE_ELEMENTS) return false
            }
        }
        return true
    }

    /** 记录是否被改写成撤回灰条。 */
    fun isRevokeGray(loader: ClassLoader, record: Any?): Boolean =
            anyGrayTip(loader, record) { gray -> readNamed(gray, "revokeElement") != null }

    /** 记录是否含任意灰条。 */
    fun isAnyGrayTip(loader: ClassLoader, record: Any?): Boolean =
            anyGrayTip(loader, record) { true }

    /** 记录是否已被宿主改写成本地撤回提示。 */
    fun isRevokedRecord(loader: ClassLoader, record: Any?): Boolean {
        if (record == null) return false
        if (msgType(loader, record) == REVOKE_TIP_TYPE &&
                subMsgType(loader, record) == REVOKE_TIP_SUB_TYPE) return true
        return isRevokeGray(loader, record)
    }

    /** 记录是否来自服务号或通知会话，这类会话是纯推送，不显示消息时间。 */
    fun isNoticeChat(loader: ClassLoader, record: Any?): Boolean {
        val value = Reflect.read(record, field(loader, "chatType")) as? Int ?: return false
        if (value == CHATTYPE_SERVICE_ASSISTANT ||
                value == CHATTYPE_SERVICE_ASSISTANT_SUB ||
                value == CHATTYPE_QQ_NOTIFY) return true
        if (value == CHATTYPE_C2C || value == CHATTYPE_GROUP) return false
        return isCardOnly(loader, record)
    }

    /** 记录里一个聊天内容元素都没有，只有卡片或提示。 */
    private fun isCardOnly(loader: ClassLoader, record: Any?): Boolean {
        val raw = Reflect.read(record, field(loader, "elements")) as? List<*> ?: return false
        if (raw.isEmpty()) return true
        for (element in raw) {
            if (element == null) continue
            for (name in CHAT_ELEMENTS) {
                if (readNamed(element, name) != null) return false
            }
        }
        return true
    }

    /** 记录画像：会话类型、会话与发送者、消息类型、元素字段名，用来核对过滤规则。 */
    fun profile(loader: ClassLoader, record: Any?): String {
        val chatType = Reflect.read(record, field(loader, "chatType")) as? Int ?: -1
        val sender = Reflect.read(record, field(loader, "senderUid")) as? String
        val names = (Reflect.read(record, field(loader, "elements")) as? List<*>)
                ?.filterNotNull()
                .orEmpty()
                .map { elementNames(it).joinToString(",") }
                .filter { it.isNotEmpty() }
        return "chatType=$chatType peer=${peerUid(loader, record)} sender=$sender" +
                " msgType=${msgType(loader, record)} elements=${names.joinToString("+")}"
    }

    /** 元素里非空的字段名。 */
    private fun elementNames(element: Any): List<String> =
            allFields(element.javaClass)
                    .filter { it.name.endsWith("Element") }
                    .filter { field ->
                        try {
                            field.get(element) != null
                        } catch (_: Throwable) {
                            false
                        }
                    }
                    .map { it.name }

    /**
     * 用宿主自己的元素类拼一条纯文本元素。
     *
     * 宿主靠元素类型判断该用哪套行模板，文本元素必须配 `ElementType.TEXT`。
     */
    fun newTextElement(loader: ClassLoader, text: String): Any? {
        val elementClass = Reflect.classOf(CLS_MSG_ELEMENT, loader) ?: return null
        val textClass = Reflect.classOf(CLS_TEXT_ELEMENT, loader) ?: return null
        return try {
            val content = textClass.getDeclaredConstructor().newInstance()
            if (!Reflect.write(content, Reflect.field(textClass, "content"), text)) return null
            val element = elementClass.getDeclaredConstructor().newInstance()
            if (!Reflect.write(element, Reflect.field(elementClass, "textElement"), content)) return null
            if (!Reflect.write(element, Reflect.field(elementClass, "elementType"), textType(loader))) return null
            element
        } catch (_: Throwable) {
            null
        }
    }

    /** `ElementType.TEXT` 的取值，跟随宿主常量，取不到按 1 处理。 */
    private fun textType(loader: ClassLoader): Int {
        val type = Reflect.classOf(CLS_ELEMENT_TYPE, loader)
        val value = Reflect.readStatic(Reflect.field(type, "TEXT")) as? Number
        return value?.toInt() ?: 1
    }

    /** 元素与子元素的完整字段快照，u 标识未收录字段。 */
    fun snapshotElement(element: Any?): JSONObject? {
        if (element == null) return null
        val type = Reflect.read(element, Reflect.field(element.javaClass, "elementType")) as? Number
                ?: return null
        if (elementNames(element).isEmpty()) return null
        val missing = ArrayList<String>()
        val fields = snapshotFields(element, -1, missing)
        return JSONObject()
                .put("g", SNAPSHOT_VERSION)
                .put("t", type.toInt())
                .put("r", fields)
                .put("u", missing.joinToString(","))
    }

    /** 消息的完整元素快照。 */
    fun snapshotElements(elements: List<Any?>): JSONObject? {
        if (elements.isEmpty()) return null
        val entries = JSONArray()
        for (element in elements) entries.put(snapshotElement(element) ?: return null)
        return JSONObject().put("g", SNAPSHOT_VERSION).put("a", entries)
    }

    /** 从消息快照重建全部元素。 */
    fun rebuildElements(loader: ClassLoader, snapshot: JSONObject): List<Any?>? {
        if (snapshotPartial(snapshot)) return null
        val entries = snapshot.optJSONArray("a") ?: return rebuildElement(loader, snapshot)?.let { listOf(it) }
        if (entries.length() == 0) return null
        val result = ArrayList<Any?>()
        for (i in 0 until entries.length()) {
            result.add(rebuildElement(loader, entries.optJSONObject(i) ?: return null) ?: return null)
        }
        return result
    }

    /** 快照是否残缺：格式不是当前版本，或仍有字段没收录，重建出来都和原件不一致。 */
    fun snapshotPartial(snapshot: JSONObject): Boolean {
        if (snapshot.optInt("g") != SNAPSHOT_VERSION || snapshot.optString("u").isNotEmpty()) return true
        val entries = snapshot.optJSONArray("a") ?: return !snapshot.has("r")
        return entries.length() == 0 || (0 until entries.length()).any {
            val entry = entries.optJSONObject(it)
            entry == null || snapshotPartial(entry)
        }
    }

    /** 按宿主字段声明重建并核验完整元素。 */
    fun rebuildElement(loader: ClassLoader, snapshot: JSONObject): Any? {
        if (snapshotPartial(snapshot)) return null
        val elementClass = Reflect.classOf(CLS_MSG_ELEMENT, loader) ?: return null
        val fields = snapshot.optJSONObject("r") ?: return null
        val element = newInstance(elementClass) ?: return null
        return element.takeIf { restoreFields(it, fields, -1) && elementNames(it).isNotEmpty() }
    }

    /** 快照保留的嵌套层数；元素里的子对象最多套这么多层。 */
    private const val SNAPSHOT_DEPTH = 2

    /** 快照格式版本；字段收集方式变了就递增，旧快照按残缺处理。 */
    private const val SNAPSHOT_VERSION = 3

    /** 快照字段：标量、字节数组、枚举、映射与嵌套的子对象。 */
    private fun snapshotFields(target: Any, depth: Int, missing: MutableList<String>?): JSONObject {
        val json = JSONObject()
        for (field in allFields(target.javaClass)) {
            val value = readField(field, target)
            try {
                when {
                    value == null -> json.put(field.name, JSONObject.NULL)
                    value is String || value is Number || value is Boolean -> json.put(field.name, value)
                    value is ByteArray -> json.put(field.name, Base64.getEncoder().encodeToString(value))
                    value is Enum<*> -> json.put(field.name, value.name)
                    value is Map<*, *> -> {
                        val entries = JSONArray()
                        for ((key, item) in value) entries.put(JSONArray().put(mapScalar(key)).put(mapScalar(item)))
                        json.put(field.name, entries)
                    }
                    depth < SNAPSHOT_DEPTH && nestedHolder(value.javaClass) ->
                        json.put(field.name, snapshotFields(value, depth + 1, missing))
                    else -> missing?.add(field.name)
                }
            } catch (_: Exception) { missing?.add(field.name) }
        }
        return json
    }

    private fun restoreFields(target: Any, json: JSONObject, depth: Int): Boolean {
        val fields = allFields(target.javaClass).associateBy { it.name }
        val present = json.keys().asSequence().toSet()
        // 快照里有而宿主类已没有的字段，说明两边格式对不上，拒绝重建。
        if (present.any { it !in fields }) return false
        // 宿主升级新增的引用字段在快照里不存在，保持新建对象的默认值；
        // 字符串或基础类型缺字段时无法确认是新增还是残缺，按残缺处理。
        if (fields.values.any { field ->
                    field.name !in present && (field.type == String::class.java || field.type.isPrimitive)
                }) return false
        for (name in present) {
            val field = fields[name] ?: return false
            try {
                val raw = json.get(name)
                val value = if (raw === JSONObject.NULL) null else convert(field.type, raw, depth) ?: return false
                if (value == null && field.type.isPrimitive) return false
                if (!Reflect.write(target, field, value)) return false
            } catch (_: Exception) { return false }
        }
        return true
    }

    /** 按字段声明类型把快照值还原成宿主认的对象。 */
    private fun convert(type: Class<*>, raw: Any, depth: Int): Any? = when {
        type == String::class.java -> raw.toString()
        type == Int::class.javaPrimitiveType || type == Int::class.javaObjectType -> (raw as? Number)?.toInt()
        type == Long::class.javaPrimitiveType || type == Long::class.javaObjectType -> (raw as? Number)?.toLong()
        type == Short::class.javaPrimitiveType || type == Short::class.javaObjectType -> (raw as? Number)?.toShort()
        type == Byte::class.javaPrimitiveType || type == Byte::class.javaObjectType -> (raw as? Number)?.toByte()
        type == Float::class.javaPrimitiveType || type == Float::class.javaObjectType -> (raw as? Number)?.toFloat()
        type == Double::class.javaPrimitiveType || type == Double::class.javaObjectType -> (raw as? Number)?.toDouble()
        type == Boolean::class.javaPrimitiveType || type == Boolean::class.javaObjectType -> raw as? Boolean
        type == ByteArray::class.java -> (raw as? String)
                ?.let { Base64.getDecoder().decode(it) }
        type.isEnum -> (raw as? String)?.let { name ->
            type.enumConstants?.firstOrNull { (it as? Enum<*>)?.name == name }
        }
        Map::class.java.isAssignableFrom(type) -> (raw as? JSONArray)?.let { source ->
            val map = mapInstance(type) ?: throw IllegalArgumentException("Unsupported map type")
            for (i in 0 until source.length()) {
                val entry = source.getJSONArray(i)
                map[restoreMapScalar(entry.getJSONObject(0))] = restoreMapScalar(entry.getJSONObject(1))
            }
            map
        }
        depth < SNAPSHOT_DEPTH && nestedHolder(type) && raw is JSONObject ->
            newInstance(type)?.takeIf { restoreFields(it, raw, depth + 1) }
        else -> null
    }

    /** 映射字段要照声明类型造，字段声明成具体实现类时写别的进去会类型不符。 */
    @Suppress("UNCHECKED_CAST")
    private fun mapInstance(type: Class<*>): MutableMap<Any?, Any?>? {
        if (!type.isInterface && !Modifier.isAbstract(type.modifiers)) {
            return newInstance(type) as? MutableMap<Any?, Any?>
        }
        return HashMap<Any?, Any?>().takeIf { type.isInstance(it) }
    }

    /** 映射键和值的标量类型。 */
    private fun mapScalar(value: Any?): JSONObject {
        val kind = when (value) {
            null -> "null"
            is String -> "string"
            is Int -> "int"
            is Long -> "long"
            is Short -> "short"
            is Byte -> "byte"
            is Float -> "float"
            is Double -> "double"
            is Boolean -> "boolean"
            is ByteArray -> "bytes"
            else -> throw IllegalArgumentException("Unsupported map scalar")
        }
        return JSONObject().put("t", kind).put("v", if (value is ByteArray) {
            Base64.getEncoder().encodeToString(value)
        } else value ?: JSONObject.NULL)
    }

    private fun restoreMapScalar(json: JSONObject): Any? = when (json.getString("t")) {
        "null" -> null
        "string" -> json.getString("v")
        "int" -> json.getInt("v")
        "long" -> json.getLong("v")
        "short" -> json.getInt("v").toShort()
        "byte" -> json.getInt("v").toByte()
        "float" -> json.getDouble("v").toFloat()
        "double" -> json.getDouble("v")
        "boolean" -> json.getBoolean("v")
        "bytes" -> Base64.getDecoder().decode(json.getString("v"))
        else -> throw IllegalArgumentException("Unsupported map scalar")
    }

    /** 能按字段逐个重建的普通对象：非 JDK/Android 类型、有无参构造、不是接口与数组。 */
    private fun nestedHolder(type: Class<*>): Boolean {
        if (type.isPrimitive || type.isArray || type.isInterface || type.isEnum) return false
        if (type.name.startsWith("java.") || type.name.startsWith("android.")) return false
        return try {
            type.getDeclaredConstructor()
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun newInstance(type: Class<*>): Any? = try {
        type.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
    } catch (_: Throwable) {
        null
    }

    private val elementFields = ConcurrentHashMap<Class<*>, List<Field>>()

    /** 类自身与继承链上的非静态字段。 */
    private fun allFields(type: Class<*>): List<Field> = elementFields.computeIfAbsent(type) {
        val fields = ArrayList<Field>()
        var current: Class<*>? = type
        while (current != null && current != Any::class.java) {
            for (field in current.declaredFields) {
                if (Modifier.isStatic(field.modifiers)) continue
                try {
                    field.isAccessible = true
                } catch (_: Throwable) {
                    continue
                }
                fields.add(field)
            }
            current = current.superclass
        }
        fields
    }

    private fun readField(field: Field, target: Any): Any? = try {
        field.get(target)
    } catch (_: Throwable) {
        null
    }

    private inline fun anyGrayTip(
            loader: ClassLoader,
            record: Any?,
            predicate: (Any) -> Boolean
    ): Boolean {
        val raw = Reflect.read(record, field(loader, "elements")) as? List<*> ?: return false
        for (element in raw) {
            if (element == null) continue
            val gray = readNamed(element, "grayTipElement") ?: continue
            if (predicate(gray)) return true
        }
        return false
    }

    // ---------------- 宿主方法 ----------------

    /** 消息列表更新回调。 */
    fun listUpdateMethod(loader: ClassLoader): Method? {
        for (name in LIST_UPDATE_IMPLS) {
            val type = Reflect.classOf(name, loader) ?: continue
            val method = Reflect.methodOrNull(type, "onMsgInfoListUpdate", ArrayList::class.java)
            if (method != null) return method
        }
        return null
    }

    /** 新消息插入回调。 */
    fun listAddMethod(loader: ClassLoader): Method? {
        for (name in LIST_UPDATE_IMPLS) {
            val type = Reflect.classOf(name, loader) ?: continue
            val method = Reflect.methodOrNull(type, "onMsgInfoListAdd", ArrayList::class.java)
            if (method != null) return method
        }
        return null
    }

    /** 推送总入口 `onMsfPush(String, byte[], PushExtraInfo)`。 */
    fun pushMethod(loader: ClassLoader): Method? {
        val proxy = Reflect.classOf(CLS_WRAPPER_SESSION_PROXY, loader) ?: return null
        val extra = Reflect.classOf(
                "com.tencent.qqnt.kernel.nativeinterface.PushExtraInfo", loader
        ) ?: return null
        return Reflect.methodOrNull(proxy, "onMsfPush", String::class.java, ByteArray::class.java, extra)
    }

    /**
     * legacy 撤回通知入口 `MessageFacadeImpl#handleRevokedNotifyAndNotify(ArrayList, boolean)`。
     *
     * 9.3.80 里这个方法仍在且未被混淆；撤回从这条路径进来时同样会把原文改写成灰条。
     */
    fun revokeNotifyMethod(loader: ClassLoader): Method? {
        val impl = Reflect.classOf(CLS_MSG_FACADE_IMPL, loader) ?: return null
        return Reflect.methodOrNull(
                impl, "handleRevokedNotifyAndNotify",
                ArrayList::class.java, Boolean::class.javaPrimitiveType
        )
    }

    /**
     * 消息记录转 AIO 列表项的入口。
     *
     * 行类型由转换器按记录类型算出来，成项之后再改记录只能改数据、改不了已经选好的类型，
     * 因此「灰条还原成原文」只有成项之前这一步是有效的。
     */
    fun transformMethods(loader: ClassLoader): List<Method> {
        val util = Reflect.classOf(CLS_MSG_LIST_UTIL, loader) ?: return emptyList()
        return util.declaredMethods.filter { method ->
            val params = method.parameterTypes
            when {
                method.name == "f" && params.size == 3 && params[0] == List::class.java &&
                        params[2].name == "kotlin.jvm.functions.Function1" -> true
                method.name == "d" && params.size == 1 && params[0].name == CLS_RECORD -> true
                else -> false
            }
        }
    }

    /** `KernelServiceImpl#initService()`，wrapper session 在此之后才存在。 */
    fun initServiceMethod(loader: ClassLoader): Method? {
        val impl = Reflect.classOf("com.tencent.qqnt.kernel.api.impl.KernelServiceImpl", loader)
        return Reflect.methodOrNull(impl, "initService")
    }

    /** 当前登录账号 uid。 */
    fun currentUid(loader: ClassLoader, app: Any?): String {
        if (app == null) return ""
        val method = Reflect.methodOrNull(
                Reflect.classOf("mqq.app.AppRuntime", loader), "getCurrentUid"
        ) ?: return ""
        return try {
            (method.invoke(app) as? String) ?: ""
        } catch (throwable: Throwable) {
            XLog.w(TAG, "取 currentUid 失败：${throwable.javaClass.simpleName}")
            ""
        }
    }


    // ---------------- 消息查询 ----------------

    /** 当前宿主运行时。 */
    fun appRuntime(loader: ClassLoader): Any? {
        val mobileQQ = Reflect.classOf(CLS_MOBILE_QQ, loader)
                ?: Reflect.classOf(CLS_MOBILE_QQ_LEGACY, loader)
                ?: return null
        val instance = try {
            Reflect.methodOrNull(mobileQQ, "getMobileQQ")?.invoke(null)
        } catch (_: Throwable) {
            null
        } ?: return null
        val runtime = try {
            Reflect.methodOrNull(mobileQQ, "peekAppRuntime")?.invoke(instance)
        } catch (_: Throwable) {
            null
        }
        return runtime
    }

    /** 宿主内核会话，挂监听用。 */
    fun wrapperSession(loader: ClassLoader, app: Any?): Any? {
        if (app == null) return null
        val kernelApi = Reflect.classOf(CLS_KERNEL_SERVICE, loader) ?: return null
        val service = try {
            app.javaClass.methods.firstOrNull {
                it.name == "getRuntimeService" && it.parameterCount == 2 &&
                        it.parameterTypes[0] == Class::class.java
            }?.invoke(app, kernelApi, "all")
        } catch (_: Throwable) {
            null
        } ?: return null
        val getter = try {
            service.javaClass.methods.firstOrNull {
                it.name == "getWrapperSession" && it.parameterCount == 0
            }
        } catch (_: Throwable) {
            null
        } ?: return null
        return try {
            getter.invoke(service)
        } catch (_: Throwable) {
            null
        }
    }

    /** 宿主内核消息服务。 */
    fun messageService(loader: ClassLoader, app: Any?): Any? {
        if (app == null) return null
        val service = kernelService(loader, app) ?: return null
        val getter = Reflect.methodOrNull(service.javaClass, "getMsgService") ?: return null
        return try {
            getter.invoke(service)
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * native 消息服务。
     *
     * 包装层只转发了一部分接口，本地记录这类写入方法只在 native 桥接口上声明。
     * 先向包装层要它持有的实现，要不到再从内核会话上取同一个服务实例。
     */
    fun kernelMsgService(loader: ClassLoader, app: Any?): Any? {
        if (app == null) return null
        val iface = Reflect.classOf(CLS_KERNEL_MSG_SERVICE, loader) ?: return null
        val wrapper = messageService(loader, app)
        if (wrapper != null) {
            if (iface.isInstance(wrapper)) return wrapper
            val getter = Reflect.methodOrNull(wrapper.javaClass, "getService")
                    ?: wrapper.javaClass.methods.firstOrNull {
                        it.parameterCount == 0 && it.returnType == iface
                    }
            val service = callQuietly(getter, wrapper)
            if (service != null && iface.isInstance(service)) return service
        }
        val kernel = kernelService(loader, app) ?: return null
        val session = callQuietly(
                Reflect.methodOrNull(kernel.javaClass, "getWrapperSession"), kernel
        ) ?: return null
        val service = callQuietly(
                Reflect.methodOrNull(session.javaClass, "getMsgService"), session
        )
        return service?.takeIf { iface.isInstance(it) }
    }

    private fun callQuietly(method: Method?, receiver: Any?): Any? {
        if (method == null) return null
        return try {
            method.isAccessible = true
            method.invoke(receiver)
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 从宿主消息库取回被撤回的那条消息。
     *
     * 撤回指令被吞掉后宿主不知道这条消息被撤回，库里仍是原文，因此这条路径不依赖内存缓存。
     * 按序号单条查询是宿主唯一保证会回调的入口，先走它；取不到再按 id 精确查、
     * 最后用区间查询筛选精确坐标。
     */
    fun findMessage(
            loader: ClassLoader,
            app: Any?,
            peerUid: String,
            chatType: Int,
            msgId: Long,
            msgSeq: Long,
            timeoutMs: Long = 800L
    ): Any? {
        if (app == null || peerUid.isEmpty()) return null
        // 每轮只校验本轮用到的坐标：撤回包给的 id 与库里的不一定一致，
        // 用序号取到的记录再拿包里的 id 去比会整体落空。
        if (msgSeq != 0L) {
            val hit = findSingleMessage(loader, app, peerUid, chatType, msgSeq, timeoutMs)
            if (matches(loader, hit, peerUid, chatType, 0L, msgSeq)) return hit
        }
        if (msgId != 0L) {
            val hit = findMessageById(loader, app, peerUid, chatType, msgId, timeoutMs)
            if (matches(loader, hit, peerUid, chatType, msgId, 0L)) return hit
        }
        if (msgSeq != 0L) {
            val hit = findMessageBySeq(loader, app, peerUid, chatType, msgSeq, timeoutMs)
            if (matches(loader, hit, peerUid, chatType, 0L, msgSeq)) return hit
        }
        return null
    }

    /** 记录与给定坐标是否同一条；不排除撤回灰条，调用方要能看到被改写后的原记录。 */
    private fun matches(loader: ClassLoader, record: Any?, peer: String, type: Int, id: Long, seq: Long): Boolean =
            record != null &&
                    QqMessageMatch(peer, type, id, seq).matches(QqMessageMatch(
                            peerUid(loader, record), chatType(loader, record), msgId(loader, record), msgSeq(loader, record)))

    /** 按序号取单条消息。 */
    private fun findSingleMessage(
            loader: ClassLoader,
            app: Any?,
            peerUid: String,
            chatType: Int,
            msgSeq: Long,
            timeoutMs: Long
    ): Any? {
        val service = messageService(loader, app) ?: return null
        val contactClass = Reflect.classOf(CLS_CONTACT, loader) ?: return null
        val callbackClass = Reflect.classOf(CLS_MSG_CALLBACK, loader) ?: return null
        val query = serviceMethod(loader, service, "getSingleMsg", 3) ?: return null
        val ctor = Reflect.ctorOrNull(
                contactClass,
                Int::class.javaPrimitiveType,
                String::class.java,
                String::class.java
        ) ?: return null

        val latch = CountDownLatch(1)
        var hit: Any? = null
        val handler = java.lang.reflect.InvocationHandler { proxy, method, args ->
            when (method.name) {
                "onResult" -> {
                    hit = if ((args?.getOrNull(0) as? Number)?.toInt() == 0)
                        (args.getOrNull(2) as? List<*>)?.filterNotNull()?.singleOrNull {
                            matches(loader, it, peerUid, chatType, 0L, msgSeq)
                        } else null
                    latch.countDown()
                    null
                }
                "toString" -> "x.msg.single"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.getOrNull(0)
                else -> null
            }
        }
        return try {
            val callback = java.lang.reflect.Proxy.newProxyInstance(
                    loader, arrayOf(callbackClass), handler
            )
            val contact = ctor.newInstance(chatType, peerUid, "")
            query.invoke(service, contact, msgSeq, callback)
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            val result = hit
            if (result == null) XLog.w(TAG, "按序号取单条未命中：会话 $peerUid，序号 $msgSeq")
            result
        } catch (throwable: Throwable) {
            XLog.w(TAG, "按序号取单条失败：${XLog.errorType(throwable)}")
            null
        }
    }

    /** 按消息 id 查库。 */
    private fun findMessageById(
            loader: ClassLoader,
            app: Any?,
            peerUid: String,
            chatType: Int,
            msgId: Long,
            timeoutMs: Long
    ): Any? {
        val msgService = messageService(loader, app) ?: run {
            XLog.w(TAG, "查库失败：取不到消息服务")
            return null
        }
        val contactClass = Reflect.classOf(CLS_CONTACT, loader) ?: run {
            XLog.w(TAG, "查库失败：Contact 类缺失")
            return null
        }
        val callbackClass = Reflect.classOf(CLS_MSG_CALLBACK, loader) ?: run {
            XLog.w(TAG, "查库失败：查询回调类缺失")
            return null
        }
        val query = serviceMethod(loader, msgService, "getMsgsByMsgId", 3) ?: run {
            XLog.w(TAG, "查库失败：getMsgsByMsgId 未命中")
            return null
        }
        val ctor = Reflect.ctorOrNull(
                contactClass,
                Int::class.javaPrimitiveType,
                String::class.java,
                String::class.java
        ) ?: return null

        val latch = CountDownLatch(1)
        var hit: Any? = null
        val handler = java.lang.reflect.InvocationHandler { proxy, method, args ->
            when (method.name) {
                "onResult" -> {
                    hit = if ((args?.getOrNull(0) as? Number)?.toInt() == 0)
                        (args.getOrNull(2) as? List<*>)?.filterNotNull()?.singleOrNull {
                            matches(loader, it, peerUid, chatType, msgId, 0L)
                        } else null
                    latch.countDown()
                    null
                }
                "toString" -> "x.msg.query"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.getOrNull(0)
                else -> null
            }
        }
        return try {
            val callback = java.lang.reflect.Proxy.newProxyInstance(
                    loader, arrayOf(callbackClass), handler
            )
            val contact = ctor.newInstance(chatType, peerUid, "")
            val ids = ArrayList<Long>()
            ids.add(msgId)
            query.invoke(msgService, contact, ids, callback)
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            val result = hit
            if (result == null) XLog.w(TAG, "按 id 查库未取到消息：消息号 $msgId")
            result
        } catch (throwable: Throwable) {
            XLog.w(TAG, "按 id 查库失败：${XLog.errorType(throwable)}")
            null
        }
    }

    /** 按消息序号查库，只接受精确目标。 */
    private fun findMessageBySeq(
            loader: ClassLoader,
            app: Any?,
            peerUid: String,
            chatType: Int,
            msgSeq: Long,
            timeoutMs: Long
    ): Any? {
        val msgService = messageService(loader, app) ?: return null
        val contactClass = Reflect.classOf(CLS_CONTACT, loader) ?: return null
        val callbackClass = Reflect.classOf(CLS_MSG_CALLBACK, loader) ?: return null
        val query = serviceMethod(loader, msgService, "getMsgs", 5) ?: run {
            XLog.w(TAG, "按序号查库失败：getMsgs 未命中")
            return null
        }
        val ctor = Reflect.ctorOrNull(
                contactClass,
                Int::class.javaPrimitiveType,
                String::class.java,
                String::class.java
        ) ?: return null

        val latch = CountDownLatch(1)
        var rows: List<*>? = null
        val handler = java.lang.reflect.InvocationHandler { proxy, method, args ->
            when (method.name) {
                "onResult" -> {
                    rows = if ((args?.getOrNull(0) as? Number)?.toInt() == 0)
                        args.getOrNull(2) as? List<*> else null
                    latch.countDown()
                    null
                }
                "toString" -> "x.msg.seq.query"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.getOrNull(0)
                else -> null
            }
        }
        return try {
            val callback = java.lang.reflect.Proxy.newProxyInstance(
                    loader, arrayOf(callbackClass), handler
            )
            val contact = ctor.newInstance(chatType, peerUid, "")
            query.invoke(msgService, contact, msgSeq, SEQ_WINDOW, false, callback)
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            val candidates = rows.orEmpty().filterNotNull()
            val result = candidates.singleOrNull {
                matches(loader, it, peerUid, chatType, 0L, msgSeq)
            }
            if (result == null) XLog.w(TAG, "按序号查库未取到消息：序号 $msgSeq")
            result
        } catch (throwable: Throwable) {
            XLog.w(TAG, "按序号查库失败：${XLog.errorType(throwable)}")
            null
        }
    }

    /** 宿主内核服务实例。 */
    private fun kernelService(loader: ClassLoader, app: Any): Any? {
        val type = Reflect.classOf(CLS_KERNEL_SERVICE, loader) ?: return null
        val getter = try {
            app.javaClass.methods.firstOrNull {
                it.name == "getRuntimeService" && it.parameterCount == 2 &&
                        it.parameterTypes[0] == Class::class.java
            }
        } catch (_: Throwable) {
            null
        } ?: return null
        return try {
            getter.invoke(app, type, "all")
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 把一条已有消息的元素再发一次，供复读使用。
     *
     * 直接复用原消息的元素，不另行拼装，避免依赖元素构造器的参数顺序；
     * 引用元素原样带上，复读出来的消息仍指向同一条被引用消息。
     */
    fun resend(
            loader: ClassLoader,
            app: Any?,
            record: Any?,
            peerUid: String,
            chatType: Int
    ): Boolean {
        val source = elements(loader, record) ?: return false
        // 语音、图片这类元素没有文本，只要元素在就能按原样重发。
        if (source.isEmpty()) return false
        val service = messageService(loader, app) ?: return false
        val contactClass = Reflect.classOf(CLS_CONTACT, loader) ?: return false
        val callbackClass = Reflect.classOf(CLS_OPERATE_CALLBACK, loader) ?: return false
        val send = serviceMethod(loader, service, "sendMsg", 5)?.takeIf {
            it.parameterTypes[1].isAssignableFrom(contactClass)
        } ?: run {
            XLog.w(TAG, "复读失败：sendMsg 未命中")
            return false
        }
        val ctor = Reflect.ctorOrNull(
                contactClass,
                Int::class.javaPrimitiveType,
                String::class.java,
                String::class.java
        ) ?: return false
        return try {
            val handler = java.lang.reflect.InvocationHandler { proxy, method, args ->
                when (method.name) {
                    "onResult" -> {
                        XLog.i(TAG, "复读回调：返回码=${args?.firstOrNull() as? Int}，参数数=${args?.size ?: 0}")
                        null
                    }
                    "toString" -> "x.msg.send"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.getOrNull(0)
                    else -> null
                }
            }
            val callback = java.lang.reflect.Proxy.newProxyInstance(
                    loader, arrayOf(callbackClass), handler
            )
            val list = ArrayList<Any?>(source)
            val contact = ctor.newInstance(chatType, peerUid, "")
            send.invoke(service, 0L, contact, list, HashMap<String, Any?>(), callback)
            true
        } catch (throwable: Throwable) {
            val cause = (throwable as? java.lang.reflect.InvocationTargetException)
                    ?.targetException ?: throwable
            XLog.w(TAG, "复读失败：${XLog.errorType(cause)}")
            false
        }
    }

    // ---------------- 消息落库 ----------------

    /**
     * 以本地记录的形式往宿主消息库里写一条消息。
     *
     * 走不带参数对象的七参重载：宿主按元素与类型自己排位置，
     * `needStore` 打开才会落库，进程重建后这条消息仍然读得到。
     */
    fun addLocalRecord(
            loader: ClassLoader,
            app: Any?,
            peerUid: String,
            chatType: Int,
            element: Any?,
            msgType: Long,
            msgSubType: Long,
            onResult: ((Int, Long) -> Unit)? = null
    ): Boolean {
        if (app == null || peerUid.isEmpty() || element == null) return false
        val service = kernelMsgService(loader, app) ?: run {
            XLog.w(TAG, "写回失败：消息服务未就绪")
            return false
        }
        val contactClass = Reflect.classOf(CLS_CONTACT, loader) ?: return false
        val callbackClass = Reflect.classOf(CLS_OPERATE_CALLBACK, loader) ?: return false
        val insert = serviceMethod(loader, service, "addLocalRecordMsg", 7) ?: run {
            XLog.w(TAG, "写回失败：addLocalRecordMsg 未命中")
            return false
        }
        val contactCtor = Reflect.ctorOrNull(
                contactClass,
                Int::class.javaPrimitiveType,
                String::class.java,
                String::class.java
        ) ?: run {
            XLog.w(TAG, "写回失败：Contact 构造器未命中")
            return false
        }
        return try {
            val contact = contactCtor.newInstance(chatType, peerUid, "")
            val callback = callbackFor(loader, callbackClass) { code, id ->
                XLog.i(TAG, "写回回调：返回码 $code，消息号 $id")
                onResult?.invoke(code, id)
            }
            insert.invoke(
                    service, contact, msgType, msgSubType, element,
                    HashMap<String, Any?>(), true, callback
            )
            true
        } catch (throwable: Throwable) {
            val cause = (throwable as? java.lang.reflect.InvocationTargetException)
                    ?.targetException ?: throwable
            XLog.w(TAG, "写回失败：${XLog.errorType(cause)}")
            false
        }
    }

    /** 在当前会话补插一条纯文本本地消息。 */
    fun insertLocalText(
            loader: ClassLoader,
            app: Any?,
            peerUid: String,
            chatType: Int,
            text: String,
            onResult: ((Int, Long) -> Unit)? = null
    ): Boolean {
        if (text.isEmpty()) return false
        val element = newTextElement(loader, text) ?: run {
            XLog.w(TAG, "本地消息失败：文本元素不可用")
            return false
        }
        return addLocalRecord(loader, app, peerUid, chatType, element,
                TEXT_MSG_TYPE.toLong(), TEXT_MSG_SUB_TYPE.toLong(), onResult)
    }

    // ---------------- 本地灰条 ----------------

    /**
     * 在当前会话插入一条本地 JSON 灰条，结果由宿主异步回调。
     *
     * 走内核消息服务而不是界面层的灰条接口：`addLocalJsonGrayTipMsg` 与宿主自己插灰条
     * 用的是同一条通道，两个布尔位分别控制落库与刷新会话列表，任一个关掉都只剩内存里的临时提示。
     */
    fun addJsonGrayTip(
            loader: ClassLoader,
            app: Any?,
            peerUid: String,
            chatType: Int,
            json: String,
            summary: String,
            onResult: ((Int, Long) -> Unit)? = null
    ): Boolean {
        if (app == null || peerUid.isEmpty() || json.isEmpty()) return false
        val contactClass = Reflect.classOf(CLS_CONTACT, loader) ?: return false
        val elementClass = CLS_JSON_GRAY_ELEMENT.asSequence()
                .mapNotNull { Reflect.classOf(it, loader) }
                .firstOrNull() ?: run {
            XLog.w(TAG, "本地灰条失败：JsonGrayElement 缺失")
            return false
        }
        val paramClass = CLS_XML_TO_JSON_PARAM.asSequence()
                .mapNotNull { Reflect.classOf(it, loader) }
                .firstOrNull()
        val callbackClass = Reflect.classOf(CLS_ADD_TIP_CALLBACK, loader)
        val contactCtor = Reflect.ctorOrNull(
                contactClass,
                Int::class.javaPrimitiveType,
                String::class.java,
                String::class.java
        ) ?: run {
            XLog.w(TAG, "本地灰条失败：Contact 构造器未命中")
            return false
        }
        val elementCtor = elementClass.declaredConstructors.firstOrNull {
            it.parameterCount == 5 &&
                    it.parameterTypes[0] == Long::class.javaPrimitiveType &&
                    it.parameterTypes[1] == String::class.java
        } ?: run {
            XLog.w(TAG, "本地灰条失败：JsonGrayElement 构造器未命中")
            return false
        }
        elementCtor.isAccessible = true
        if (paramClass != null && elementCtor.parameterTypes[4] != paramClass) {
            XLog.w(TAG, "本地灰条失败：JsonGrayElement 参数类型不匹配")
            return false
        }
        val service = messageService(loader, app)
        val kernel = kernelMsgService(loader, app)
        val services = listOfNotNull(service, kernel).let { all ->
            all.filterIndexed { index, value -> all.indexOfFirst { it === value } == index }
        }
        val matched = services.firstNotNullOfOrNull { candidate ->
            jsonGrayInsert(loader, candidate, elementClass, contactClass, callbackClass)
                    ?.let { candidate to it }
        } ?: run {
            XLog.w(TAG, "本地灰条失败：灰条插入方法未命中，服务类=${services.firstOrNull()?.javaClass?.name}，" +
                    "同类方法=${services.firstOrNull()?.let(::grayTipLikeMethods)}")
            return false
        }
        val insert = matched.second.first
        val layout = matched.second.second
        val target = matched.first

        return try {
            // 参数依次是会话、灰条元素、是否落库、是否刷新会话列表、回调；
            // 业务号跟着会话类型走，单聊与群聊的灰条样式由它区分。
            val contact = contactCtor.newInstance(chatType, peerUid, "")
            val element = elementCtor.newInstance(
                    QqGrayTip.busiId(chatType), json, summary, false, null
            )
            val callback = callbackFor(loader, callbackClass, onResult)
            when (layout) {
                LAYOUT_EXT -> insert.invoke(target, contact, null, element, true, true, callback)
                LAYOUT_INFO -> insert.invoke(target, contact, element, null, true, true, callback)
                else -> insert.invoke(target, contact, element, true, true, callback)
            }
            true
        } catch (throwable: Throwable) {
            val cause = (throwable as? java.lang.reflect.InvocationTargetException)
                    ?.targetException ?: throwable
            XLog.w(TAG, "本地灰条插入失败：${XLog.errorType(cause)}")
            false
        }
    }

    /**
     * 界面层灰条通道：直接构造宿主自己的灰条对象再交给它的接口插入。
     *
     * 内核通道在某些版本取不到方法时用它兜底，文案与内核通道一致，只是不带落库回调。
     */
    fun addLocalGrayTip(
            loader: ClassLoader,
            app: Any?,
            peerUid: String,
            chatType: Int,
            msgSeq: Long,
            text: String,
            onResult: ((Int, Long) -> Unit)? = null
    ): Boolean {
        if (app == null || peerUid.isEmpty() || text.isEmpty()) return false
        val builderClass = Reflect.classOf(CLS_GRAY_TIP_BUILDER, loader) ?: return false
        val tipClass = Reflect.classOf(CLS_GRAY_TIP, loader) ?: return false
        val apiClass = Reflect.classOf(CLS_GRAY_TIP_API, loader) ?: return false
        val appClass = Reflect.classOf(CLS_APP_RUNTIME, loader)
        val callbackClass = Reflect.classOf(CLS_ADD_TIP_CALLBACK, loader)
        val infoClass = Reflect.classOf(CLS_JSON_GRAY_MSG_INFO, loader)

        val ctor = Reflect.ctorOrNull(
                builderClass,
                String::class.java,
                Int::class.javaPrimitiveType,
                Long::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                infoClass
        ) ?: run {
            XLog.w(TAG, "兜底灰条失败：构造器未命中")
            return false
        }
        val addText = Reflect.methodOrNull(
                builderClass, "e", String::class.java, Int::class.javaPrimitiveType
        ) ?: run {
            XLog.w(TAG, "兜底灰条失败：文本方法未命中")
            return false
        }
        val build = Reflect.methodOrNull(builderClass, "j")
                ?: Reflect.methodOrNull(builderClass, "k")
                ?: Reflect.matchingMethods(builderClass) {
                    it.parameterCount == 0 && it.returnType == tipClass
                }.firstOrNull() ?: run {
            XLog.w(TAG, "兜底灰条失败：构造方法未命中")
            return false
        }
        val insert = Reflect.methodOrNull(apiClass, "addLocalGrayTip", appClass, tipClass, callbackClass)
                ?: run {
                    XLog.w(TAG, "兜底灰条失败：插入方法未命中")
                    return false
                }
        val route = Reflect.classOf(CLS_QROUTE, loader) ?: return false
        val api = Reflect.methodOrNull(route, "api", Class::class.java)?.let {
            try {
                it.invoke(null, apiClass)
            } catch (_: Throwable) {
                null
            }
        } ?: run {
            XLog.w(TAG, "兜底灰条失败：取不到接口实现")
            return false
        }

        return try {
            // 参数依次是 peerUid、chatType、msgSeq、对齐方式、本地标记、更新消息标记、JSON 灰条信息。
            // msgSeq 决定灰条落在列表哪个位置；两个标记都要开，否则灰条只留在内存里。
            val builder = ctor.newInstance(peerUid, chatType, msgSeq, 1, true, true, null)
            addText.invoke(builder, text, 1)
            val tip = build.invoke(builder)
            insert.invoke(api, app, tip, callbackFor(loader, callbackClass, onResult))
            true
        } catch (throwable: Throwable) {
            val cause = (throwable as? java.lang.reflect.InvocationTargetException)
                    ?.targetException ?: throwable
            XLog.w(TAG, "兜底灰条插入失败：${XLog.errorType(cause)}")
            false
        }
    }

    /**
     * 在服务接口上找方法。
     *
     * 内核给的是接口实现对象，同名方法往往只在接口里声明，按实现类的可见方法找会落空，
     * 所以先按接口查，实例对不上再退回实现类自身的可见方法。
     */
    private fun serviceMethod(
            loader: ClassLoader,
            service: Any,
            name: String,
            argCount: Int
    ): Method? {
        val iface = Reflect.classOf(CLS_KERNEL_MSG_SERVICE, loader)
        val declared = iface?.declaredMethods?.firstOrNull {
            it.name == name && it.parameterCount == argCount
        }
        if (declared != null && iface.isInstance(service)) {
            declared.isAccessible = true
            return declared
        }
        return service.javaClass.methods.firstOrNull {
            it.name == name && it.parameterCount == argCount
        }
    }

    /**
     * 找内核服务上的 JSON 灰条插入方法并给出参数排布。
     *
     * 部分版本会混淆方法名，按参数形状匹配：首参是会话，末参是灰条回调，
     * 中间是灰条元素与两个布尔位；可选的消息信息参数排在灰条元素前面或后面。
     */
    internal fun jsonGrayInsert(
            loader: ClassLoader,
            service: Any,
            elementClass: Class<*>,
            contactClass: Class<*>,
            callbackClass: Class<*>?
    ): Pair<Method, Int>? {
        val candidates = LinkedHashSet<Method>()
        val visible = service.javaClass.methods
        visible.firstOrNull { it.name == "addLocalJsonGrayTipMsg" && it.parameterCount == 5 }
                ?.let { preferred -> candidates.add(preferred) }
        val iface = Reflect.classOf(CLS_KERNEL_MSG_SERVICE, loader)
        if (iface != null && iface.isInstance(service)) {
            candidates.addAll(iface.declaredMethods.filter { it.name == "addLocalJsonGrayTipMsg" })
        }
        candidates.addAll(visible)
        for (method in candidates) {
            val types = method.parameterTypes
            if (method.returnType.name != "void" || types.size !in 5..6) continue
            if (types[0] != contactClass) continue
            val elementIndex = types.indexOfFirst { it == elementClass }
            if (elementIndex != 1 && elementIndex != 2) continue
            val last = types.last()
            val callbackOk = last == callbackClass ||
                    (last.isInterface && last.name.endsWith("Callback"))
            if (!callbackOk) continue
            val plain = types.size == 5 && elementIndex == 1 &&
                    isBool(types[2]) && isBool(types[3])
            val withInfo = types.size == 6 && isBool(types[3]) && isBool(types[4])
            if (!plain && !withInfo) continue
            method.isAccessible = true
            val layout = when {
                plain -> LAYOUT_PLAIN
                elementIndex == 1 -> LAYOUT_INFO
                else -> LAYOUT_EXT
            }
            return method to layout
        }
        return null
    }

    private fun isBool(type: Class<*>): Boolean =
            type == Boolean::class.javaPrimitiveType || type == Boolean::class.javaObjectType

    /** 服务类里与灰条相关的方法名，方法找不到时进日志。 */
    private fun grayTipLikeMethods(service: Any): String = try {
        service.javaClass.methods.asSequence()
                .mapNotNull { it.name }
                .filter { it.contains("GrayTip", ignoreCase = true) }
                .distinct()
                .take(8)
                .joinToString(",")
                .ifEmpty { "无" }
    } catch (_: Throwable) {
        "读取失败"
    }

    /** 宿主异步回调：把错误码和消息号原样交给调用方记录。 */
    private fun callbackFor(
            loader: ClassLoader,
            callbackClass: Class<*>?,
            onResult: ((Int, Long) -> Unit)?
    ): Any? {
        if (callbackClass == null || onResult == null) return null
        val handler = java.lang.reflect.InvocationHandler { proxy, method, args ->
            when (method.name) {
                "onResult" -> {
                    onResult(
                            (args?.getOrNull(0) as? Number)?.toInt() ?: -1,
                            (args?.getOrNull(1) as? Number)?.toLong() ?: 0L
                    )
                    null
                }
                "toString" -> "x.graytip.callback"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === (args?.getOrNull(0))
                else -> null
            }
        }
        return try {
            java.lang.reflect.Proxy.newProxyInstance(loader, arrayOf(callbackClass), handler)
        } catch (throwable: Throwable) {
            XLog.w(TAG, "灰条回调创建失败：${throwable.javaClass.simpleName}")
            null
        }
    }

    private fun number(value: Any?): Long = (value as? Number)?.toLong() ?: 0L
}
