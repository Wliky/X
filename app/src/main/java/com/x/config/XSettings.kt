package com.x.config

import android.content.SharedPreferences
import android.graphics.Color
import kotlin.math.abs

/** 宿主进程内的功能配置。 */
object XSettings {

    const val FILE_NAME = XConfig.PREFS_NAME
    const val KEY_ANTI_REVOKE = XConfig.KEY_ANTI_REVOKE
    const val KEY_ANTI_REVOKE_NOTICE = XConfig.KEY_ANTI_REVOKE_NOTICE
    const val KEY_ANTI_REVOKE_SHOW_NATIVE_NOTICE = "anti_revoke_show_native_notice"
    const val KEY_ANTI_REVOKE_SELF_CUSTOM_NOTICE = "anti_revoke_self_custom_notice"
    const val KEY_ANTI_REVOKE_NOTICE_TEXT = XConfig.KEY_ANTI_REVOKE_NOTICE_TEXT
    const val KEY_ANTI_REVOKE_TIME_FORMAT = XConfig.KEY_ANTI_REVOKE_TIME_FORMAT
    const val KEY_MOMENTS_SOURCE_LABEL = "moments_source_label"
    const val KEY_GROUP_ACTIVITY = "group_activity_policy"
    const val KEY_MOMENTS_SOURCE_RANDOM = "moments_source_random"
    const val KEY_MESSAGE_TAIL_SOURCE_LABEL = "message_tail_source_label"
    const val KEY_MESSAGE_TAIL_SOURCE_RANDOM = "message_tail_source_random"
    const val KEY_REAL_NAME_GROUP_NICKNAME = "real_name_group_nickname"
    const val KEY_REAL_NAME_MASK_REPLACEMENT = "real_name_mask_replacement"
    const val KEY_SWIPE_QUOTE = "chat_swipe_quote"
    const val KEY_SWIPE_REPEAT = "chat_swipe_repeat"
    const val KEY_CHAT_VOICE_FORWARD = "chat_voice_forward"
    const val KEY_CHAT_VOICE_SAVE = "chat_voice_save"
    const val KEY_FAVORITE_VOICE_FORWARD = "favorite_voice_forward"
    const val KEY_FAVORITE_VOICE_SAVE = "favorite_voice_save"
    const val KEY_FAKE_VOICE_DURATION_MS = "fake_voice_duration_ms"
    const val KEY_FAKE_VOICE_DURATION_APPLY_FORWARD = "fake_voice_duration_apply_forward"
    const val KEY_WECHAT_STEP_AUTO_STEP = XConfig.KEY_WECHAT_STEP_AUTO_STEP
    const val KEY_WECHAT_STEP_AUTO_STOP = XConfig.KEY_WECHAT_STEP_AUTO_STOP
    const val KEY_WECHAT_STEP_QUIET_START = XConfig.KEY_WECHAT_STEP_QUIET_START
    const val KEY_WECHAT_STEP_QUIET_END = XConfig.KEY_WECHAT_STEP_QUIET_END
    const val KEY_AUTO_ORIGINAL_SEND = "auto_original_send"
    const val KEY_AUTO_ORIGINAL_LIVE = "auto_original_live"
    const val KEY_AUTO_ORIGINAL_VIEW = "auto_original_view"
    const val KEY_TIME_POSITION = "message_time_position"
    const val KEY_MESSAGE_TIME_PATTERN = "message_time_pattern"
    const val KEY_MESSAGE_TIME_TEXT_COLOR = "message_time_text_color"
    const val KEY_MESSAGE_TIME_TEXT_COLOR_DARK = "message_time_text_color_dark"
    const val KEY_MESSAGE_TIME_TEXT_SIZE = "message_time_text_size"
    const val KEY_MESSAGE_TIME_MARGIN_H = "message_time_margin_h"
    const val KEY_MESSAGE_TIME_MARGIN_V = "message_time_margin_v"
    const val KEY_MOMENTS_DETAIL_TEXT_FORMAT = "moments_detail_text_format"
    const val KEY_MOMENTS_DETAIL_TIME_FORMAT = "moments_detail_time_format"
    const val KEY_MOMENTS_DETAIL_HIDE_GROUP = "moments_detail_hide_group"
    const val KEY_MOMENTS_DETAIL_DELETED_MARK = "moments_detail_deleted_mark"
    const val KEY_SNS_COMMENT_ANTI_RECALL = "sns_comment_anti_recall"
    const val KEY_SNS_COMMENT_DELETED_MARK = "sns_comment_deleted_mark"
    const val KEY_SEC_MSG_SEND = "sec_msg_send"
    const val KEY_SEC_MSG_ANTI = "sec_msg_anti"
    const val KEY_SNS_FAKE_LIKE_COUNT = "sns_fake_like_count"
    const val KEY_FAKE_LOCATION_LAT = "fake_location_lat"
    const val KEY_FAKE_LOCATION_LNG = "fake_location_lng"
    const val KEY_FAKE_LOCATION_NAME = "fake_location_name"
    const val KEY_FAKE_LOCATION_APPLET = "fake_location_applet"
    const val KEY_GAME_EMOJI_DICE = "game_emoji_dice"
    const val KEY_GAME_EMOJI_RPS = "game_emoji_rps"
    const val KEY_GAME_EMOJI_MODE = "game_emoji_mode"
    const val GAME_EMOJI_MODE_FIXED = "fixed"
    const val GAME_EMOJI_MODE_ASK = "ask"
    const val KEY_FAKE_BALANCE_AMOUNT = "fake_balance_amount"
    const val KEY_FAKE_BALANCE_MODE = "fake_balance_mode"
    const val FAKE_BALANCE_MODE_FIXED = "fixed"
    const val FAKE_BALANCE_MODE_INCREASE = "increase"
    const val FAKE_BALANCE_MODE_DECREASE = "decrease"
    const val KEY_EXT_LOGIN_SYNC_RECENT = "ext_login_sync_recent"
    const val KEY_EXT_LOGIN_AUTO_DEVICE = "ext_login_auto_device"
    const val KEY_RED_PACKET_FILTER_MODE = "red_packet_filter_mode"
    const val KEY_RED_PACKET_WHITELIST = "red_packet_whitelist"
    const val KEY_RED_PACKET_BLACKLIST = "red_packet_blacklist"
    const val KEY_RED_PACKET_DELAY_MS = "red_packet_delay_ms"
    const val KEY_RED_PACKET_GRAB_SELF = "red_packet_grab_self"
    const val KEY_TRANSFER_FILTER_MODE = "transfer_filter_mode"
    const val KEY_TRANSFER_WHITELIST = "transfer_whitelist"
    const val KEY_TRANSFER_BLACKLIST = "transfer_blacklist"
    const val KEY_TRANSFER_DELAY_MS = "transfer_delay_ms"
    const val KEY_THEME = "ui_theme"
    const val DEFAULT_FRIEND_CHECK_TAG_NAME = XConfig.DEFAULT_FRIEND_CHECK_TAG_NAME
    const val KEY_UI_FLOATING_NAV = "ui_floating_nav"
    const val KEY_UI_SWIPE_BACK = "ui_swipe_back"
    const val KEY_UI_NAV_BLUR = "ui_nav_blur"
    const val KEY_LOG_LEVEL = "log_level"

    const val DEFAULT_ANTI_REVOKE_NOTICE_TEXT = XConfig.DEFAULT_ANTI_REVOKE_NOTICE_TEXT
    const val DEFAULT_ANTI_REVOKE_TIME_FORMAT = XConfig.DEFAULT_ANTI_REVOKE_TIME_FORMAT
    const val DEFAULT_MESSAGE_TIME_PATTERN = "HH:mm:ss"
    const val DEFAULT_MESSAGE_TIME_TEXT_COLOR = "#888888"
    const val DEFAULT_MESSAGE_TIME_TEXT_COLOR_DARK = "#888888"
    const val DEFAULT_MESSAGE_TIME_TEXT_SIZE = 10f
    const val DEFAULT_MESSAGE_TIME_MARGIN_H = 0f
    const val DEFAULT_MESSAGE_TIME_MARGIN_V = 0f

    fun messageTimeDimension(key: String, value: String): Float? = value.trim().toFloatOrNull()?.takeIf {
        when (key) {
            KEY_MESSAGE_TIME_TEXT_SIZE -> it in 1f..100f
            KEY_MESSAGE_TIME_MARGIN_H, KEY_MESSAGE_TIME_MARGIN_V -> it in 0f..500f
            else -> false
        }
    }
    const val DEFAULT_MOMENTS_DETAIL_TEXT_FORMAT = "\${originalText} \${time} \${deleted}"
    const val DEFAULT_MOMENTS_DETAIL_TIME_FORMAT = "HH:mm:ss"
    const val DEFAULT_MOMENTS_DETAIL_DELETED_MARK = "已删除"
    const val DEFAULT_SNS_COMMENT_ANTI_RECALL = true
    const val DEFAULT_SNS_COMMENT_DELETED_MARK = "已删除"
    const val MAX_SNS_COMMENT_DELETED_MARK_LENGTH = 12
    const val DEFAULT_REAL_NAME_GROUP_NICKNAME = true
    const val MAX_REAL_NAME_MASK_LENGTH = 8
    const val DEFAULT_SEC_MSG_ANTI = true
    const val DEFAULT_SEC_MSG_SEND = true
    const val DEFAULT_RED_PACKET_GRAB_SELF = true
    const val DEFAULT_FAKE_VOICE_DURATION_MS = 1000
    const val MIN_FAKE_VOICE_DURATION_MS = 1000
    const val MAX_FAKE_VOICE_DURATION_MS = 60000
    const val MAX_PAYMENT_DELAY_MS = 60000
    const val DEFAULT_AUTO_ORIGINAL_SEND = true
    const val DEFAULT_AUTO_ORIGINAL_LIVE = true
    const val DEFAULT_AUTO_ORIGINAL_VIEW = true
    const val DEFAULT_FAKE_BALANCE_AMOUNT = "0.00"
    const val DEFAULT_UI_FLOATING_NAV = false
    const val DEFAULT_UI_SWIPE_BACK = false
    const val DEFAULT_UI_NAV_BLUR = false
    const val DEFAULT_LOG_LEVEL = "info"

    val SNS_FAKE_LIKE_COUNTS = intArrayOf(10, 20, 50, 100)

    /** 伪集赞弹窗默认人数。 */
    const val DEFAULT_SNS_FAKE_LIKE_COUNT = 10

    /** 伪集赞人数，历史值吸附到最近的一档。 */
    fun snsFakeLikeCount(prefs: SharedPreferences?): Int {
        val value = prefs?.getString(KEY_SNS_FAKE_LIKE_COUNT, "") ?: ""
        if (value.trim().isEmpty()) return DEFAULT_SNS_FAKE_LIKE_COUNT
        val parsed = try {
            value.trim().toDouble()
        } catch (_: NumberFormatException) {
            return DEFAULT_SNS_FAKE_LIKE_COUNT
        }.toInt()
        var best = SNS_FAKE_LIKE_COUNTS[0]
        for (option in SNS_FAKE_LIKE_COUNTS) {
            if (abs(option - parsed) < abs(best - parsed)) best = option
        }
        return best
    }

    /** 写一条字符串配置。 */
    fun setStringValue(prefs: SharedPreferences?, key: String?, value: String?): Boolean {
        if (prefs == null || key == null || value == null) return false
        return try {
            prefs.edit().putString(key, value).apply()
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** 解析颜色配置。 */
    fun parseColor(value: String, fallback: Int): Int = try {
        Color.parseColor(value)
    } catch (t: Throwable) {
        fallback
    }
}
