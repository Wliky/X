package com.x.feature.wechat

import android.app.Activity
import android.os.Handler
import android.os.Looper
import com.x.config.ConfigSource
import com.x.config.XConfig
import com.x.config.XSettings
import com.x.core.Reflect
import com.x.core.XLog
import com.x.diagnostics.FeatureCapability
import com.x.diagnostics.XDiagnostics
import com.x.feature.Feature
import com.x.feature.FeatureContext
import com.x.feature.FeatureRegistry
import com.x.feature.FeatureSpec
import com.x.ui.XChoiceOverlay
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicInteger

private const val TAG = "X/GameEmoji"

/** 指定骰子/猜拳：发送前改写 EmojiInfo 的素材字段。 */
class GameEmojiFeature : Feature {

    /** 功能元数据。 */
    override val spec: FeatureSpec = FeatureRegistry.find("game_emoji")!!

    /** 安装表情发送钩子与当前 Activity 跟踪。 */
    override fun install(context: FeatureContext) {
        val emojiClass = Reflect.classOf(
                "com.tencent.mm.storage.emotion.EmojiInfo", context.loader)
        if (emojiClass == null) {
            XLog.w(TAG, "未找到 EmojiInfo，功能不可用")
            FeatureCapability.runtimeFailure(spec.id, "表情信息类未命中", required = true)
            return
        }
        val fields = GameEmojiLogic.resolveFields(emojiClass)
        if (fields == null) {
            XLog.w(TAG, "EmojiInfo 字段不完整，功能不可用")
            FeatureCapability.runtimeFailure(spec.id, "表情信息类字段不完整", required = true)
            return
        }
        val sends = context.targetList("game_emoji_send")
        if (sends.isEmpty()) {
            XLog.w(TAG, "表情发送入口未命中，功能不可用")
            FeatureCapability.runtimeFailure(spec.id, "表情发送入口未命中", required = true)
            return
        }
        val config = context.config
        val diagnostics = context.diagnostics
        val id = spec.id
        var installed = 0
        for (send in sends) {
            val handle = try {
                context.hooks.hook(
                        send,
                        XposedInterface.Hooker { chain ->
                            GameEmojiLogic.handleSend(
                                    chain, send, emojiClass, fields, config, diagnostics, id)
                        },
                        "x.game_emoji." + send.name + "." + send.parameterTypes.size
                )
            } catch (t: Throwable) {
                XLog.w(TAG, "发送钩子安装失败 " + send.name + ": " + t.message)
                null
            }
            if (handle != null) installed++
        }
        if (installed > 0) FeatureCapability.clearRuntime(spec.id, "表情")
        else FeatureCapability.runtimeFailure(spec.id, "表情发送钩子安装失败", required = true)
        XLog.i(TAG, "表情发送接管 $installed/${sends.size} 个")
    }
}

/** 骰子猜拳取值与改写。 */
object GameEmojiLogic {

    private val MAIN = Handler(Looper.getMainLooper())

    /** 重放发送时置位，避免重放又被自己的 Hook 拦下来。 */
    private val REPLAYING = ThreadLocal<Boolean>()

    /** 重放期间要应用的目标结果；下游方法各自持有 EmojiInfo，靠它逐个改写。 */
    private val REPLAY_VALUE = ThreadLocal<Int>()

    private val PROBE_COUNT = AtomicInteger()

    private class GameResult(
            val value: Int,
            val label: String,
            val md5: String,
            val size: Int,
            val fileName: String
    )

    private val RPS_RESULTS = arrayOf(
            GameResult(1, "剪刀", "514914788fc461e7205bf0b6ba496c49", 2782, "jsb_j.png"),
            GameResult(2, "石头", "f790e342a02e0f99d34b316547f9aeab", 2278, "jsb_s.png"),
            GameResult(3, "布", "091577322c40c05aa3dd701da29d6423", 3612, "jsb_b.png")
    )

    private val DICE_RESULTS = arrayOf(
            GameResult(1, "1 点", "da1c289d4e363f3ce1ff36538903b92f", 2342, "dice_1.png"),
            GameResult(2, "2 点", "9e3f303561566dc9342a3ea41e6552a6", 2278, "dice_2.png"),
            GameResult(3, "3 点", "dbcc51db2765c1d0106290bae6326fc4", 2404, "dice_3.png"),
            GameResult(4, "4 点", "9a21c57defc4974ab5b7c842e3232671", 2422, "dice_4.png"),
            GameResult(5, "5 点", "3a8e16d650f7e66ba5516b2780512830", 2538, "dice_5.png"),
            GameResult(6, "6 点", "5ba8e9694b853df10b9f2a77b312cc09", 2536, "dice_6.png")
    )

    private val RPS_MD5 = RPS_RESULTS.map { it.md5 }.toSet()
    private val DICE_MD5 = DICE_RESULTS.map { it.md5 }.toSet()

    /** EmojiInfo 必须齐备的字段，任一缺失都无法保证发出的素材完整。 */
    private val REQUIRED_FIELDS = arrayOf(
            "field_md5", "field_svrid", "field_catalog", "field_size", "field_name",
            "field_content", "field_reserved3", "field_reserved4", "field_groupId",
            "field_source", "field_designerID", "field_thumbUrl"
    )

    /** 骰子点数，0 表示未指定。 */
    fun diceOf(config: ConfigSource): Int =
            config.getString(XSettings.KEY_GAME_EMOJI_DICE, "").toIntOrNull()
                    ?.takeIf { it in 1..6 } ?: 0

    /** 猜拳结果，0 表示未指定。 */
    fun rpsOf(config: ConfigSource): Int =
            config.getString(XSettings.KEY_GAME_EMOJI_RPS, "").toIntOrNull()
                    ?.takeIf { it in 1..3 } ?: 0

    /** 控制模式。 */
    fun modeOf(config: ConfigSource): String =
            config.getString(XSettings.KEY_GAME_EMOJI_MODE, XSettings.GAME_EMOJI_MODE_FIXED)

    /** 发送拦截：重放时改写下游自己的 EmojiInfo；ask 模式拦下等用户选择后重放。 */
    fun handleSend(
            chain: XposedInterface.Chain,
            send: Method,
            emojiClass: Class<*>,
            fields: Map<String, Field>,
            config: ConfigSource,
            diagnostics: android.content.SharedPreferences?,
            id: String
    ): Any? {
        if (!FeatureSwitch.on(config, XConfig.KEY_GAME_EMOJI, XConfig.DEFAULT_GAME_EMOJI)) {
            return chain.proceed()
        }
        if (REPLAYING.get() == true) {
            val value = REPLAY_VALUE.get()
            if (value != null) {
                rewriteChainArgs(chain, emojiClass, fields, value)
            }
            return chain.proceed()
        }
        val args = chain.getArgs()
        val emoji = args.filterIsInstance(emojiClass).firstOrNull() ?: return chain.proceed()
        val type = detectGameType(emoji, fields) ?: return chain.proceed()
        probe(emoji, fields, send)
        val configured = if (type == GameType.DICE) diceOf(config) > 0 else rpsOf(config) > 0
        if (modeOf(config) != XSettings.GAME_EMOJI_MODE_ASK) {
            if (configured) {
                applyConfigured(config, emoji, type, fields, diagnostics, id)
            }
            return chain.proceed()
        }
        XLog.i(TAG, "进入发送前选择：type=$type 方法=${send.name}")
        askThenSend(send, chain.getThisObject(), args, emoji, type, fields, diagnostics, id)
        return null
    }

    /** 重放路径上的下游方法：把它自己那份 EmojiInfo 也改成选定结果。 */
    private fun rewriteChainArgs(
            chain: XposedInterface.Chain,
            emojiClass: Class<*>,
            fields: Map<String, Field>,
            value: Int
    ) {
        val emoji = chain.getArgs().filterIsInstance(emojiClass).firstOrNull() ?: return
        val type = detectGameType(emoji, fields) ?: return
        applyResult(emoji, type, value, fields)
    }

    private fun probe(emoji: Any, fields: Map<String, Field>, send: Method) {
        val count = PROBE_COUNT.incrementAndGet()
        if (count > 8) return
        XLog.i(
                TAG,
                "表情调用($count) " + send.name +
                        " name=" + readString(emoji, fields["field_name"]) +
                        ", md5=" + readString(emoji, fields["field_md5"])
        )
    }

    /** 发送前弹窗选结果；选完用同一份参数重放原发送方法。 */
    private fun askThenSend(
            send: Method,
            self: Any?,
            args: List<*>,
            emoji: Any,
            type: GameType,
            fields: Map<String, Field>,
            diagnostics: android.content.SharedPreferences?,
            id: String
    ) {
        val raw = args.toTypedArray()
        val results = if (type == GameType.DICE) DICE_RESULTS else RPS_RESULTS
        val labels = results.map { it.label }
        val title = if (type == GameType.DICE) "选择骰子点数" else "选择猜拳结果"
        MAIN.post {
            val activity = com.x.host.XActivity.current()
            if (activity == null) {
                XLog.w(TAG, "没有可用的 Activity，按原样发送")
                replay(send, self, raw, emoji, type, 0, fields, diagnostics, id)
                return@post
            }
            XChoiceOverlay.show(activity, title, labels, -1) { index ->
                if (index < 0) {
                    XLog.i(TAG, "发送前选择被取消，本条不发送")
                    return@show
                }
                replay(
                        send, self, raw, emoji, type,
                        results.getOrNull(index)?.value ?: 0, fields, diagnostics, id
                )
            }
        }
    }

    private fun replay(
            send: Method,
            self: Any?,
            args: Array<Any?>,
            emoji: Any,
            type: GameType,
            value: Int,
            fields: Map<String, Field>,
            diagnostics: android.content.SharedPreferences?,
            id: String
    ) {
        REPLAYING.set(true)
        REPLAY_VALUE.set(if (value > 0) value else null)
        try {
            if (value > 0 && !applyResult(emoji, type, value, fields)) {
                XLog.w(TAG, "改写游戏表情结果失败：type=$type 值=$value")
            }
            send.invoke(self, *args)
            XDiagnostics.hit(diagnostics, id)
        } catch (t: Throwable) {
            XLog.w(TAG, "重放发送失败：$t")
        } finally {
            REPLAY_VALUE.remove()
            REPLAYING.remove()
        }
    }

    private fun applyConfigured(
            config: ConfigSource,
            emoji: Any,
            type: GameType,
            fields: Map<String, Field>,
            diagnostics: android.content.SharedPreferences?,
            id: String
    ) {
        val value = if (type == GameType.DICE) diceOf(config) else rpsOf(config)
        if (value <= 0) return
        if (applyResult(emoji, type, value, fields)) {
            XDiagnostics.hit(diagnostics, id)
        } else {
            XLog.w(TAG, "改写游戏表情结果失败：type=$type 值=$value")
        }
    }

    /** 骰子/猜拳识别：文件名、协议内容、已知 md5 三重判断。 */
    private fun detectGameType(emoji: Any, fields: Map<String, Field>): GameType? {
        val name = readString(emoji, fields["field_name"]).lowercase()
        val content = readString(emoji, fields["field_content"])
        val md5 = readString(emoji, fields["field_md5"])
        if (name.startsWith("dice") || content.contains("type=\"2\"") || DICE_MD5.contains(md5)) {
            return GameType.DICE
        }
        if (name.startsWith("jsb") || content.contains("type=\"1\"") || RPS_MD5.contains(md5)) {
            return GameType.RPS
        }
        return null
    }

    /** 改写 EmojiInfo；任一字段写失败就整体算失败，避免发出一条半改的脏表情。 */
    private fun applyResult(
            emoji: Any,
            type: GameType,
            value: Int,
            fields: Map<String, Field>
    ): Boolean {
        val result = (if (type == GameType.DICE) DICE_RESULTS else RPS_RESULTS)
                .firstOrNull { it.value == value } ?: return false
        // 协议里的 content 序号与骰子点数差 3（1 点 = 4），猜拳直接用 1/2/3。
        val contentValue = if (type == GameType.DICE) value + 3 else value
        val values = linkedMapOf<String, Any?>(
                "field_md5" to result.md5,
                "field_size" to result.size,
                "field_content" to
                        "<gameext type=\"${type.protocolType}\" content=\"$contentValue\" ></gameext>",
                "field_name" to result.fileName,
                "field_svrid" to "",
                "field_catalog" to 50,
                "field_reserved3" to 0,
                "field_reserved4" to 0,
                "field_groupId" to "50",
                "field_source" to 0,
                "field_designerID" to null,
                "field_thumbUrl" to null
        )
        var success = true
        for ((key, fieldValue) in values) {
            val field = fields[key] ?: continue
            try {
                field.set(emoji, fieldValue)
            } catch (_: Throwable) {
                success = false
            }
        }
        return success
    }

    private fun readString(emoji: Any, field: Field?): String = try {
        field?.get(emoji) as? String ?: ""
    } catch (_: Throwable) {
        ""
    }

    /** EmojiInfo 字段表。 */
    fun resolveFields(emojiClass: Class<*>): Map<String, Field>? {
        val fields = linkedMapOf<String, Field>()
        for (name in REQUIRED_FIELDS) {
            val field = Reflect.field(emojiClass, name) ?: return null
            fields[name] = field
        }
        return fields
    }

    private enum class GameType(val protocolType: Int) {
        RPS(1),
        DICE(2)
    }
}
