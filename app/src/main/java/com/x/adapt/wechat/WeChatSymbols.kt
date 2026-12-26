package com.x.adapt.wechat

import com.x.adapt.TargetReport
import com.x.core.Reflect
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * 微信宿主里只能按名字定位的混淆符号。
 *
 * 这些类没有可用于锚点规则的字符串种子或调用条件，按宿主版本登记在此；
 * 混淆包整体改名时只需在对应版本的表里补一行映射，调用点保持不变。
 */
object WeChatSymbols {

    /** 一个只能按名字定位的宿主类。 */
    class Symbol(val id: String, val label: String, val className: String)

    /** 宿主改名后的类名映射，键为登记用的基线名。 */
    private val RENAMED = mapOf(
            "zp0.j1" to "jr0.i1",
            "com.tencent.mm.storage.f9" to "com.tencent.mm.storage.i9",
            "jr.a" to "sr.a",
            "q71.e1" to "j91.e1",
            "q71.o" to "j91.o",
            "q71.n1" to "j91.n1",
            "q71.c1" to "j91.c1",
            "q71.d1" to "j91.d1",
            "q71.w0" to "j91.w0",
            "w41.i9" to "o61.i9",
            "w41.z1" to "o61.z1",
            "com.tencent.mm.modelbase.n1" to "com.tencent.mm.modelbase.o1",
            "com.tencent.mm.modelbase.s1" to "com.tencent.mm.modelbase.t1",
            "ep3.u0" to "et3.u0",
            "fi5.n0" to "dn5.n0",
            "jv5.x" to "i06.x",
            "mc0.b" to "pd0.b",
            "com.tencent.mm.vfs.z6" to "com.tencent.mm.vfs.d7"
    )

    /** 宿主改名后的成员名映射，键为登记用的基线名。 */
    private val RENAMED_MEMBERS = mapOf(
            "voice_file_insert" to "U1",
            "voice_file_new" to "r1",
            "voice_storage_get" to "Yj",
            "vfs_path_source" to "Ak",
            "vfs_path_target" to "Bk"
    )

    /** 类名与成员名整体改写的起始版本。 */
    private const val RENAMED_VERSION = 3240L

    /** 未绑定时按基线版本取名字。 */
    private var renamed = false

    /** 按宿主版本选择符号名，未登记的新版本沿用最新一版映射。 */
    fun bind(versionCode: Long) {
        renamed = versionCode >= RENAMED_VERSION
    }

    /** 版本超出符号表覆盖范围时的说明，已覆盖返回 null。 */
    fun coverageGap(versionCode: Long): String? =
            if (versionCode > RENAMED_VERSION) {
                "符号表登记到 versionCode $RENAMED_VERSION，当前宿主 $versionCode 沿用最近一版映射"
            } else {
                null
            }

    private fun name(base: String): String = if (renamed) RENAMED[base] ?: base else base

    private fun member(key: String, base: String): String =
            if (renamed) RENAMED_MEMBERS[key] ?: base else base

    /** 消息存储服务入口。 */
    val MESSAGE_SERVICE get() = name("com.tencent.mm.plugin.messenger.foundation.h2")

    /** 服务定位表，按接口类取实例。 */
    val SERVICE_LOCATOR get() = name("zp0.j1")

    /** 消息实体。 */
    val MESSAGE_ENTITY get() = name("com.tencent.mm.storage.f9")

    /** 表情包解码器。 */
    val EMOJI_DECODER get() = name("jr.a")

    /** 引用消息发送入口。 */
    val QUOTE_SENDER get() = name("com.tencent.mm.pluginsdk.model.app.k0")

    /** 语音信息工具，按文件名读时长。 */
    val VOICE_INFO get() = name("q71.e1")

    /** 语音发送场景。 */
    val VOICE_SCENE get() = name("q71.o")

    /** 语音文件名生成与存储操作。 */
    val VOICE_FILE get() = name("q71.n1")

    /** 语音路径识别。 */
    val VOICE_PATH get() = name("q71.c1")

    /** 语音消息对象。 */
    val VOICE_MESSAGE get() = name("q71.d1")

    /** 语音存储入口。 */
    val VOICE_STORAGE get() = name("q71.w0")

    /** 发送队列。 */
    val SEND_QUEUE get() = name("w41.i9")

    /** 当前登录账号。 */
    val CURRENT_USER get() = name("w41.z1")

    /** 队列场景基类。 */
    val SCENE_BASE get() = name("com.tencent.mm.modelbase.n1")

    /** 队列实现。 */
    val QUEUE_IMPL get() = name("com.tencent.mm.modelbase.s1")

    /** 文件系统服务。 */
    val VFS_SERVICE get() = name("ep3.u0")

    /** 宿主插件服务实例。 */
    internal fun pluginService(loader: ClassLoader, type: Class<*>): Any? {
        val provider = Reflect.classOf(name("fi5.n0"), loader) ?: return null
        val getter = Reflect.methodUp(provider, "c", Class::class.java)?.takeIf(Reflect::isStatic) ?: return null
        return Reflect.invoke(null, getter, type)?.takeIf(type::isInstance)
    }

    /** 文件系统上下文。 */
    val VFS_CONTEXT get() = name("jv5.x")

    /** 文件系统路径操作。 */
    val VFS_PATH get() = name("mc0.b")

    /** 文件系统底层文件操作。 */
    val VFS_FILE get() = name("com.tencent.mm.vfs.z6")

    /** 腾讯定位组件里的结果实现，由组件自身的加载器加载，不在宿主 APK 内。 */
    const val LOCATION_IMPL = "c.t.m.sapp.g.ez"

    /** 语音入库方法名。 */
    val VOICE_FILE_INSERT get() = member("voice_file_insert", "N1")

    /** 语音新文件名方法名。 */
    val VOICE_FILE_NEW get() = member("voice_file_new", "t1")

    /** 语音存储取实例方法名。 */
    val VOICE_STORAGE_GET get() = member("voice_storage_get", "Hj")

    /** 文件系统源路径方法名。 */
    val VFS_PATH_SOURCE get() = member("vfs_path_source", "hk")

    /** 文件系统目标路径方法名。 */
    val VFS_PATH_TARGET get() = member("vfs_path_target", "ik")

    /**
     * 符号自检的核心成员。
     *
     * 同名类在相邻版本里可能被换成内容完全不同的类，只判断类是否存在会把这种
     * 情况算成命中，因此额外核对一个成员的方法名与参数个数。
     */
    /** 表情解码器方法：单参 EmojiInfo 或双参 IEmojiInfo+boolean，返回字节数组。 */
    internal fun isEmojiDecoderMethod(method: Method): Boolean {
        if (Modifier.isStatic(method.modifiers) || method.returnType != ByteArray::class.java) return false
        val params = method.parameterTypes
        val first = params.firstOrNull() ?: return false
        if (!first.name.contains("EmojiInfo")) return false
        return params.size == 1 || params.size == 2 && params[1] == java.lang.Boolean.TYPE
    }

    private class Probe(
            val member: String,
            val params: Int,
            val check: ((Class<*>) -> Boolean)? = null
    ) {
        constructor(check: (Class<*>) -> Boolean) : this("", -1, check)
    }

    private class Entry(
            val id: String,
            val label: String,
            val base: String,
            val probe: Probe? = null
    )

    private const val ID_MESSAGE_SERVICE = "wechat_symbol_message_service"
    private const val ID_SERVICE_LOCATOR = "wechat_symbol_service_locator"
    private const val ID_MESSAGE_ENTITY = "wechat_symbol_message_entity"
    private const val ID_EMOJI_DECODER = "wechat_symbol_emoji_decoder"
    private const val ID_QUOTE_SENDER = "wechat_symbol_quote_sender"
    private const val ID_VOICE_INFO = "wechat_symbol_voice_info"
    private const val ID_VOICE_SCENE = "wechat_symbol_voice_scene"
    private const val ID_VOICE_FILE = "wechat_symbol_voice_file"
    private const val ID_VOICE_PATH = "wechat_symbol_voice_path"
    private const val ID_VOICE_MESSAGE = "wechat_symbol_voice_message"
    private const val ID_VOICE_STORAGE = "wechat_symbol_voice_storage"
    private const val ID_SEND_QUEUE = "wechat_symbol_send_queue"
    private const val ID_CURRENT_USER = "wechat_symbol_current_user"
    private const val ID_SCENE_BASE = "wechat_symbol_scene_base"
    private const val ID_QUEUE_IMPL = "wechat_symbol_queue_impl"
    private const val ID_VFS_SERVICE = "wechat_symbol_vfs_service"
    private const val ID_VFS_PROVIDER = "wechat_symbol_vfs_provider"
    private const val ID_VFS_CONTEXT = "wechat_symbol_vfs_context"
    private const val ID_VFS_PATH = "wechat_symbol_vfs_path"
    private const val ID_VFS_FILE = "wechat_symbol_vfs_file"

    private val ENTRIES = listOf(
            Entry(ID_MESSAGE_SERVICE, "消息服务", "com.tencent.mm.plugin.messenger.foundation.h2"),
            Entry(ID_SERVICE_LOCATOR, "服务定位表", "zp0.j1", Probe("b", 0)),
            Entry(ID_MESSAGE_ENTITY, "消息实体", "com.tencent.mm.storage.f9", Probe("getType", 0)),
            Entry(ID_EMOJI_DECODER, "表情解码器", "jr.a",
                    Probe { type -> type.declaredMethods.any(::isEmojiDecoderMethod) }),
            Entry(ID_QUOTE_SENDER, "引用发送入口", "com.tencent.mm.pluginsdk.model.app.k0"),
            Entry(ID_VOICE_INFO, "语音信息工具", "q71.e1"),
            Entry(ID_VOICE_SCENE, "语音发送场景", "q71.o"),
            Entry(ID_VOICE_FILE, "语音文件名工具", "q71.n1"),
            Entry(ID_VOICE_PATH, "语音路径识别", "q71.c1"),
            Entry(ID_VOICE_MESSAGE, "语音消息对象", "q71.d1"),
            Entry(ID_VOICE_STORAGE, "语音存储入口", "q71.w0"),
            Entry(ID_SEND_QUEUE, "发送队列", "w41.i9"),
            Entry(ID_CURRENT_USER, "当前账号", "w41.z1"),
            Entry(ID_SCENE_BASE, "队列场景基类", "com.tencent.mm.modelbase.n1"),
            Entry(ID_QUEUE_IMPL, "队列实现", "com.tencent.mm.modelbase.s1"),
            Entry(ID_VFS_SERVICE, "文件系统服务", "ep3.u0"),
            Entry(ID_VFS_PROVIDER, "插件服务提供者", "fi5.n0",
                    Probe { type ->
                        Reflect.methodUp(type, "c", Class::class.java)?.let(Reflect::isStatic) == true
                    }),
            Entry(ID_VFS_CONTEXT, "文件系统上下文", "jv5.x"),
            Entry(ID_VFS_PATH, "文件系统路径", "mc0.b", Probe("vfs_path_source", 3)),
            Entry(ID_VFS_FILE, "文件系统底层文件", "com.tencent.mm.vfs.z6", Probe("d", 3))
    )

    private fun entryUsable(loader: ClassLoader, entry: Entry): Boolean {
        val className = name(entry.base)
        val type = runCatching { Class.forName(className, false, loader) }.getOrNull() ?: return false
        val probe = entry.probe ?: return true
        return hasMember(type, probe)
    }

    /**
     * 把加载不到的符号登记为可选缺失。
     *
     * 可选缺失不影响宿主整体可用性判定，只出现在接口明细里；
     * 命中项不登记，避免报告被固定条目占满。
     */
    fun reportMissing(loader: ClassLoader, report: TargetReport) {
        for (entry in ENTRIES) {
            if (!entryUsable(loader, entry)) report.optionalMissing(entry.id, name(entry.base), entry.label)
        }
    }

    private fun hasMember(type: Class<*>, probe: Probe): Boolean {
        probe.check?.let { check -> return runCatching { check(type) }.getOrDefault(false) }
        return when (probe.member) {
            "vfs_path_source" -> hasMethod(type, VFS_PATH_SOURCE, probe.params)
            else -> hasMethod(type, probe.member, probe.params)
        }
    }

    private fun hasMethod(type: Class<*>, name: String, params: Int): Boolean =
            runCatching { type.methods.any { it.name == name && it.parameterCount == params } }
                    .getOrDefault(false)
}
