package com.x.feature.wechat

import android.content.Context
import com.x.config.ConfigSource
import com.x.config.XConfig
import com.x.config.XSettings
import com.x.core.XLog
import com.x.diagnostics.FeatureCapability
import com.x.diagnostics.XDiagnostics
import com.x.feature.Feature
import com.x.feature.FeatureContext
import com.x.feature.FeatureRegistry
import com.x.feature.FeatureSpec
import com.x.hook.HookManager
import com.x.host.SelfAccount
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.WeakHashMap

private const val TAG = "X/MessageTail"

/** 当前线程正在发送的小尾巴，用于只在本次发送的序列化结果里补充来源信息。 */
private val pendingTail = ThreadLocal<SourceLabel?>()

/** 发送聊天文字消息时改为带来源的链接卡片消息，接收方也能看到底部来源栏。 */
class MessageTailFeature : Feature {

    /** 功能元数据。 */
    override val spec: FeatureSpec = FeatureRegistry.find("message_tail")!!

    private var config: ConfigSource? = null
    private var diagnostics: android.content.SharedPreferences? = null
    private var hooks: HookManager? = null
    private var writer: HostWriteApi? = null

    /** 宿主应用消息发送入口。 */
    @Volatile
    private var sender: Method? = null

    /** 宿主应用消息 XML 序列化入口是否已接管。 */
    @Volatile
    private var serializerHooked = false

    /** 发送组件到「会话上下文字段、取会话方法」的反射缓存。 */
    private val talkerAccess = WeakHashMap<Class<*>, Pair<Field, Method>?>()

    /** 安装发送文字拦截。 */
    override fun install(context: FeatureContext) {
        config = context.config
        diagnostics = context.diagnostics
        hooks = context.hooks
        writer = HostWriteApi(context)
        val entry = requireNotNull(context.target("send_text_entry")) { "发送文字入口未命中" }
        val extract = requireNotNull(context.target("send_text_extract")) { "发送消息片段提取未命中" }
        val app = requireNotNull(context.appContext).applicationContext
        context.hooks.hook(
                entry,
                XposedInterface.Hooker { chain ->
                    val args = chain.getArgs()
                    val text = args.getOrNull(0) as? String
                    val extra = args.getOrNull(3) as? Map<*, *>
                    val tail = config?.let(MessageTailLogic::tail)
                    val talker = if (tail != null && text != null && MessageTailLogic.accepts(text, extra)) {
                        MessageTailLogic.talker(chain.getThisObject(), talkerAccess)
                    } else {
                        null
                    }
                    if (tail != null && text != null && talker != null &&
                            send(app, talker, text.trim(), tail)) {
                        diagnostics?.let { XDiagnostics.hit(it, spec.id) }
                        true
                    } else {
                        chain.proceed()
                    }
                },
                "x.message_tail.send"
        )
        context.hooks.hook(
                extract,
                XposedInterface.Hooker { chain ->
                    val args = chain.getArgs()
                    val content = args.getOrNull(0) as? String
                    val tag = args.getOrNull(1) as? String
                    val result = chain.proceed()
                    if (tag == "appmsg" && content != null && result is String) {
                        MessageTailLogic.keepAppInfo(result, content)
                    } else {
                        result
                    }
                },
                "x.message_tail.extract"
        )
        val replaySender = QuoteReplay.sender(context.loader)
        if (replaySender == null) {
            FeatureCapability.runtimeFailure(spec.id, "应用消息发送入口未命中")
        } else {
            sender = replaySender
            try {
                installSerializer(context.hooks, replaySender)
            } catch (t: Throwable) {
                XLog.w(TAG, "应用消息序列化接管失败：" + XLog.errorType(t))
                FeatureCapability.runtimeFailure(spec.id, "应用消息序列化接管失败")
            }
        }
        if (replaySender != null && serializerHooked) FeatureCapability.clearRuntime(spec.id, "应用消息")
        XLog.d(TAG, "消息小尾巴已接管")
    }

    /** 接管应用消息 XML 序列化，在本次发送的 `<msg>` 里补充来源信息。 */
    private fun installSerializer(manager: HookManager, send: Method) {
        if (serializerHooked) return
        synchronized(this) {
            if (serializerHooked) return
            val appMsg = send.parameterTypes.firstOrNull()
                    ?: throw IllegalStateException("应用消息发送入口没有参数")
            val build = appMsg.declaredMethods.firstOrNull { method ->
                Modifier.isStatic(method.modifiers) &&
                        method.returnType == String::class.java &&
                        method.parameterCount == 3 &&
                        method.parameterTypes[0] == appMsg &&
                        method.parameterTypes[1] == String::class.java
            } ?: throw IllegalStateException("未找到应用消息序列化入口")
            build.isAccessible = true
            manager.hook(
                    build,
                    XposedInterface.Hooker { chain ->
                        val tail = pendingTail.get()
                        val result = chain.proceed()
                        if (tail != null && result is String) {
                            MessageTailLogic.withAppInfo(result, tail)
                        } else {
                            result
                        }
                    },
                    "x.message_tail.xml"
            )
            serializerHooked = true
            XLog.d(TAG, "应用消息序列化已接管：${appMsg.name}#${build.name}")
        }
    }

    /** 通过宿主应用消息入口发送带来源栏的链接卡片消息，失败时回退原发送流程。 */
    private fun send(context: Context, talker: String, text: String, tail: SourceLabel): Boolean = try {
        val send = sender ?: QuoteReplay.sender(context.classLoader)?.also {
            sender = it
            hooks?.let { manager -> installSerializer(manager, it) }
        } ?: throw IllegalStateException("未找到应用消息发送入口")
        val avatar = runCatching {
            writer?.avatarUrl(SelfAccount.wxid(context)).orEmpty()
        }.getOrDefault("")
        val appMsg = QuoteReplay.parse(
                send.parameterTypes[0],
                MessageTailLogic.appMsgXml(tail, text, avatar)
        ) ?: throw IllegalStateException("消息小尾巴 XML 解析失败")
        val args = QuoteReplay.arguments(send, appMsg, talker, "X_tail_" + System.currentTimeMillis())
        val previous = pendingTail.get()
        pendingTail.set(tail)
        val invoked = try {
            send.invoke(null, *args)
        } finally {
            if (previous == null) pendingTail.remove() else pendingTail.set(previous)
        }
        val result = invoked as? android.util.Pair<*, *>
                ?: throw IllegalStateException("微信未返回发送结果")
        val code = (result.first as? Number)?.toInt() ?: -1
        if (code != 0) throw IllegalStateException("微信发送返回 code=$code")
        FeatureCapability.clearRuntime(spec.id, "小尾巴发送")
        XLog.i(TAG, "小尾巴已发送：${tail.name}，正文长度 ${text.length}，样式 卡片")
        true
    } catch (t: Throwable) {
        XLog.w(TAG, "小尾巴发送失败，回退原文字消息：" + XLog.errorType(t))
        FeatureCapability.runtimeFailure(spec.id, "小尾巴发送失败")
        false
    }
}

/** 消息小尾巴的配置读取、发送判定与应用消息 XML。 */
internal object MessageTailLogic {

    private const val APPINFO_CLOSE = "</appinfo>"
    private const val CARD_URL = "https://weixin.qq.com/"

    /** 当前生效的小尾巴，未开启或未设置来源时返回 null。 */
    fun tail(config: ConfigSource): SourceLabel? {
        if (!FeatureSwitch.on(config, XConfig.KEY_MESSAGE_TAIL, XConfig.DEFAULT_MESSAGE_TAIL)) {
            return null
        }
        return SourceLabel.resolve(
                config, XSettings.KEY_MESSAGE_TAIL_SOURCE_LABEL, XSettings.KEY_MESSAGE_TAIL_SOURCE_RANDOM
        )
    }

    /** 仅接管普通文字发送，命令与带 @ 提醒的消息交回宿主处理。 */
    fun accepts(text: String, extra: Map<*, *>?): Boolean {
        val value = text.trim()
        if (value.isEmpty() || value.startsWith("/")) return false
        if (extra != null && extra.containsKey("atuserlist")) return false
        return true
    }

    /** type 5 链接卡片消息 XML，正文作为卡片标题，来源沿用所选应用，右侧显示发送者头像。 */
    fun appMsgXml(tail: SourceLabel, text: String, avatarUrl: String = ""): String {
        val name = escape(sanitize(tail.name))
        return cardXml(text, "", avatarUrl,
                appId = escape(tail.id), sourceName = name,
                info = if (name.isNotEmpty()) appInfo(tail) else "")
    }

    /** type 5 链接卡片消息 XML，不带应用来源信息。 */
    fun plainAppMsgXml(title: String, subtitle: String, avatarUrl: String): String =
            cardXml(title, subtitle, avatarUrl, appId = null, sourceName = null, info = "")

    private fun cardXml(
            title: String,
            subtitle: String,
            avatarUrl: String,
            appId: String?,
            sourceName: String?,
            info: String
    ): String = buildString {
        val thumb = escape(sanitize(avatarUrl.trim()))
        append("<msg><appmsg")
        if (appId != null) append(" appid=\"").append(appId).append("\"")
        append(" sdkver=\"0\">")
        append("<title>").append(escape(sanitize(title))).append("</title>")
        append("<des>").append(escape(sanitize(subtitle))).append("</des>")
        append("<action>view</action><type>5</type><showtype>0</showtype>")
        append("<content></content><url>").append(CARD_URL).append("</url><lowurl>").append(CARD_URL)
        append("</lowurl><dataurl></dataurl><lowdataurl></lowdataurl>")
        append("<recorditem><![CDATA[]]></recorditem><thumburl>").append(thumb).append("</thumburl><extinfo></extinfo>")
        if (sourceName != null) {
            append("<sourceusername></sourceusername><sourcedisplayname>").append(sourceName).append("</sourcedisplayname>")
        }
        append("<commenturl></commenturl>")
        append("<appattach><totallen>0</totallen><attachid></attachid><fileext></fileext></appattach>")
        append("</appmsg>")
        append(info)
        append("</msg>")
    }

    /** 给应用消息 `<msg>` XML 补充根级来源信息，接收端据此显示来源栏。 */
    fun withAppInfo(xml: String, tail: SourceLabel): String {
        if (xml.contains("<appinfo>")) return xml
        val close = xml.lastIndexOf("</msg>")
        if (close < 0) return xml
        return xml.substring(0, close) + appInfo(tail) + xml.substring(close)
    }

    /** 提取应用消息片段后补回根级来源信息，避免发送载荷只保留 `<appmsg>`。 */
    fun keepAppInfo(extracted: String, content: String): String {
        val close = content.indexOf("</appmsg>")
        if (close < 0) return extracted
        val start = content.indexOf("<appinfo>", close)
        if (start < 0) return extracted
        val end = content.indexOf(APPINFO_CLOSE, start)
        if (end < 0) return extracted
        val info = content.substring(start, end + APPINFO_CLOSE.length)
        return if (extracted.contains(info)) extracted else extracted + info
    }

    /** 应用来源信息节点。 */
    private fun appInfo(tail: SourceLabel): String =
            "<appinfo><version>1</version><appid>" + escape(tail.id) + "</appid><appname>" +
                    escape(tail.name) + "</appname></appinfo>"

    /** 从聊天发送组件读取当前会话用户名。 */
    fun talker(
            component: Any?,
            cache: MutableMap<Class<*>, Pair<Field, Method>?>
    ): String? {
        if (component == null) return null
        val accessors = synchronized(cache) {
            if (cache.containsKey(component.javaClass)) {
                cache[component.javaClass]
            } else {
                resolveTalkerAccess(component.javaClass).also { cache[component.javaClass] = it }
            }
        } ?: return null
        return try {
            val context = accessors.first.get(component) ?: return null
            (accessors.second.invoke(context) as? String)?.trim()?.takeIf { it.isNotEmpty() }
        } catch (_: Throwable) {
            null
        }
    }

    /** 发送组件的祖先类里带有会话上下文（含 String x() 方法）的字段。 */
    private fun resolveTalkerAccess(componentClass: Class<*>): Pair<Field, Method>? {
        var type: Class<*>? = componentClass
        while (type != null && type != Any::class.java) {
            for (field in type.declaredFields) {
                val contextType = field.type
                val getter = contextType.methods.firstOrNull {
                    it.name == "x" && it.parameterTypes.isEmpty() && it.returnType == String::class.java
                } ?: continue
                field.isAccessible = true
                getter.isAccessible = true
                return field to getter
            }
            type = type.superclass
        }
        return null
    }

    /** 去掉 XML 1.0 不允许的控制字符。 */
    private fun sanitize(value: String): String = buildString(value.length) {
        for (char in value) {
            if (char == '\n' || char == '\r' || char == '\t' || char >= ' ') append(char)
        }
    }

    private fun escape(value: String): String = value
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")
}
