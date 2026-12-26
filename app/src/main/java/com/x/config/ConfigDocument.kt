package com.x.config

import com.x.feature.FeatureRegistry
import kotlinx.serialization.json.*

/** 配置文档包含模块设置与可选的接口配置。 */
internal data class ConfigContent(
        val settings: Map<String, Any>,
        val ai: JsonObject?,
        val api: JsonObject?
)

/** 可交换的用户配置文档。 */
internal object ConfigDocument {
    const val MAX_BYTES = 256 * 1024
    private const val MAX_STRING = 16 * 1024
    private val commonBooleans = setOf(XConfig.KEY_ENABLED,
            XSettings.KEY_ANTI_REVOKE_NOTICE, XSettings.KEY_ANTI_REVOKE_SHOW_NATIVE_NOTICE,
            XSettings.KEY_ANTI_REVOKE_SELF_CUSTOM_NOTICE, XSettings.KEY_UI_FLOATING_NAV,
            XSettings.KEY_UI_SWIPE_BACK, XSettings.KEY_UI_NAV_BLUR)
    private val commonStrings = setOf(XSettings.KEY_ANTI_REVOKE_NOTICE_TEXT, XSettings.KEY_ANTI_REVOKE_TIME_FORMAT,
            XSettings.KEY_TIME_POSITION, XSettings.KEY_MESSAGE_TIME_PATTERN, XSettings.KEY_MESSAGE_TIME_TEXT_COLOR,
            XSettings.KEY_MESSAGE_TIME_TEXT_COLOR_DARK, XSettings.KEY_MESSAGE_TIME_TEXT_SIZE,
            XSettings.KEY_MESSAGE_TIME_MARGIN_H, XSettings.KEY_MESSAGE_TIME_MARGIN_V,
            XSettings.KEY_THEME, XSettings.KEY_LOG_LEVEL)
    private val wechatBooleans = setOf(
            XSettings.KEY_SWIPE_QUOTE, XSettings.KEY_SWIPE_REPEAT,
            XSettings.KEY_CHAT_VOICE_FORWARD, XSettings.KEY_CHAT_VOICE_SAVE,
            XSettings.KEY_FAVORITE_VOICE_FORWARD, XSettings.KEY_FAVORITE_VOICE_SAVE,
            XSettings.KEY_FAKE_VOICE_DURATION_APPLY_FORWARD, XSettings.KEY_AUTO_ORIGINAL_SEND,
            XSettings.KEY_AUTO_ORIGINAL_LIVE, XSettings.KEY_AUTO_ORIGINAL_VIEW, XSettings.KEY_MOMENTS_DETAIL_HIDE_GROUP,
            XSettings.KEY_FAKE_LOCATION_APPLET, XSettings.KEY_EXT_LOGIN_SYNC_RECENT,
            XSettings.KEY_EXT_LOGIN_AUTO_DEVICE, XSettings.KEY_MOMENTS_SOURCE_RANDOM,
            XSettings.KEY_MESSAGE_TAIL_SOURCE_RANDOM, XSettings.KEY_REAL_NAME_GROUP_NICKNAME,
            XSettings.KEY_RED_PACKET_GRAB_SELF, XSettings.KEY_SNS_COMMENT_ANTI_RECALL,
            XSettings.KEY_SEC_MSG_SEND, XSettings.KEY_SEC_MSG_ANTI,
            XConfig.KEY_EDIT_MESSAGE_TIME)
    private val wechatStrings = setOf(XSettings.KEY_GROUP_ACTIVITY, XSettings.KEY_MOMENTS_SOURCE_LABEL,
            XSettings.KEY_MESSAGE_TAIL_SOURCE_LABEL, XSettings.KEY_FAKE_VOICE_DURATION_MS,
            XSettings.KEY_REAL_NAME_MASK_REPLACEMENT,
            XSettings.KEY_MOMENTS_DETAIL_TEXT_FORMAT, XSettings.KEY_MOMENTS_DETAIL_TIME_FORMAT,
            XSettings.KEY_MOMENTS_DETAIL_DELETED_MARK, XSettings.KEY_SNS_FAKE_LIKE_COUNT,
            XSettings.KEY_SNS_COMMENT_DELETED_MARK,
            XSettings.KEY_FAKE_LOCATION_LAT, XSettings.KEY_FAKE_LOCATION_LNG, XSettings.KEY_FAKE_LOCATION_NAME,
            XSettings.KEY_GAME_EMOJI_DICE, XSettings.KEY_GAME_EMOJI_RPS, XSettings.KEY_GAME_EMOJI_MODE,
            XSettings.KEY_FAKE_BALANCE_AMOUNT, XSettings.KEY_FAKE_BALANCE_MODE,
            XSettings.KEY_RED_PACKET_FILTER_MODE, XSettings.KEY_RED_PACKET_WHITELIST,
            XSettings.KEY_RED_PACKET_BLACKLIST, XSettings.KEY_RED_PACKET_DELAY_MS,
            XSettings.KEY_TRANSFER_FILTER_MODE, XSettings.KEY_TRANSFER_WHITELIST,
            XSettings.KEY_TRANSFER_BLACKLIST, XSettings.KEY_TRANSFER_DELAY_MS,
            XSettings.KEY_WECHAT_STEP_AUTO_STEP, XSettings.KEY_WECHAT_STEP_AUTO_STOP,
            XSettings.KEY_WECHAT_STEP_QUIET_START, XSettings.KEY_WECHAT_STEP_QUIET_END)

    private fun schema(host: String): Map<String, Boolean> {
        require(host in setOf("wechat", "qq")) { "未知宿主" }
        return buildMap {
            commonBooleans.forEach { put(it, true) }
            commonStrings.forEach { put(it, false) }
            FeatureRegistry.of(host).filter { it.toggleable && !it.locked }.forEach { put(it.configKey, true) }
            if (host == "wechat") {
                wechatBooleans.forEach { put(it, true) }
                wechatStrings.forEach { put(it, false) }
            }
        }
    }

    fun encode(values: Map<String, *>, host: String, ai: JsonObject? = null, api: JsonObject? = null): ByteArray {
        val allowed = schema(host)
        val settings = buildJsonObject {
            for ((key, value) in values) {
                val boolean = allowed[key] ?: continue
                if (boolean && value is Boolean) put(key, value)
                else if (!boolean && value is String) {
                    require(value.length <= MAX_STRING) { "配置值过长" }
                    put(key, value)
                }
            }
        }
        val bytes = buildJsonObject {
            put("version", 3); put("host", host); put("settings", settings)
            if (host == FeatureRegistry.WECHAT) {
                ai?.let { put("ai", it) }
                api?.let { put("api", it) }
            }
        }.toString().toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_BYTES) { "配置文件过大" }
        return bytes
    }

    fun read(bytes: ByteArray, host: String): ConfigContent {
        require(bytes.size <= MAX_BYTES) { "配置文件过大" }
        val root = Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)) as? JsonObject
                ?: error("配置格式错误")
        val version = (root["version"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
        require(version == 3) { "不支持的配置版本" }
        val source = (root["host"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error("缺少宿主标识")
        require(source == host) { "配置所属宿主不匹配" }
        val allowed = schema(host)
        val settings = root["settings"] as? JsonObject ?: error("缺少配置项")
        require(settings.size <= 256) { "配置项过多" }
        val values = buildMap {
            for ((key, value) in settings) {
                val boolean = allowed[key] ?: error("不支持的配置项：$key")
                val primitive = value as? JsonPrimitive ?: error("配置类型错误：$key")
                if (boolean) {
                    require(!primitive.isString) { "配置类型错误：$key" }
                    put(key, primitive.booleanOrNull ?: error("配置类型错误：$key"))
                } else {
                    require(primitive.isString && primitive.content.length <= MAX_STRING) { "配置类型或长度错误：$key" }
                    val text = primitive.content
                    if (key == XSettings.KEY_GROUP_ACTIVITY) com.x.feature.wechat.GroupActivityPolicy.validate(text)
                    val valid = when (key) {
                        XSettings.KEY_TIME_POSITION -> text in setOf("above", "below")
                        XSettings.KEY_MOMENTS_SOURCE_LABEL, XSettings.KEY_MESSAGE_TAIL_SOURCE_LABEL ->
                                com.x.feature.wechat.SourceLabel.parse(text) != null
                        XSettings.KEY_REAL_NAME_MASK_REPLACEMENT ->
                                text.length <= XSettings.MAX_REAL_NAME_MASK_LENGTH
                        XSettings.KEY_SNS_COMMENT_DELETED_MARK ->
                                text.length <= XSettings.MAX_SNS_COMMENT_DELETED_MARK_LENGTH
                        XSettings.KEY_MESSAGE_TIME_TEXT_SIZE, XSettings.KEY_MESSAGE_TIME_MARGIN_H,
                        XSettings.KEY_MESSAGE_TIME_MARGIN_V -> XSettings.messageTimeDimension(key, text) != null
                        XSettings.KEY_WECHAT_STEP_AUTO_STEP -> text.toIntOrNull()?.let { it in 0..XConfig.MAX_WECHAT_STEP_AUTO_STEP } == true
                        XSettings.KEY_WECHAT_STEP_AUTO_STOP -> text.toIntOrNull()?.let {
                            it in XConfig.MIN_WECHAT_STEP_AUTO_STOP..XConfig.MAX_WECHAT_STEP_AUTO_STOP
                        } == true
                        XSettings.KEY_WECHAT_STEP_QUIET_START, XSettings.KEY_WECHAT_STEP_QUIET_END ->
                                com.x.feature.wechat.StepQuietWindow.parseMinute(text) != null
                        else -> true
                    }
                    require(text.isBlank() || valid) { "配置值无效：$key" }
                    put(key, text)
                }
            }
        }
        require(host == FeatureRegistry.WECHAT || ("ai" !in root && "api" !in root)) { "当前宿主不支持接口配置" }
        val ai = root["ai"]?.let { it as? JsonObject ?: error("AI 接口配置格式错误") }
        val api = root["api"]?.let { it as? JsonObject ?: error("通用接口配置格式错误") }
        return ConfigContent(values, ai, api)
    }

    fun decode(bytes: ByteArray, host: String): Map<String, Any> = read(bytes, host).settings
}
