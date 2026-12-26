package com.x.config

/** 配置键与默认值。 */
object XConfig {
    const val PREFS_NAME = "x_module_config"
    const val AI_DATA_NAMESPACE = "ai"
    const val AI_USAGE_NAMESPACE = "ai_usage"
    const val KEY_ENABLED = "module_enabled"
    const val KEY_ANTI_REVOKE = "anti_revoke"
    const val KEY_ANTI_REVOKE_NOTICE = "anti_revoke_notice"
    const val KEY_ANTI_REVOKE_NOTICE_TEXT = "anti_revoke_notice_text"
    const val KEY_ANTI_REVOKE_TIME_FORMAT = "anti_revoke_time_format"
    const val KEY_ANTI_REVOKE_SHOW_NATIVE_NOTICE = "anti_revoke_show_native_notice"
    const val KEY_ANTI_REVOKE_SELF_CUSTOM_NOTICE = "anti_revoke_self_custom_notice"
    const val KEY_TYPING_REPORT_BLOCK = "feature_block_typing_report_enabled"
    const val KEY_FAKE_VOICE_DURATION = "feature_fake_voice_duration_enabled"
    const val KEY_FAKE_VOICE_DURATION_MS = "fake_voice_duration_ms"
    const val KEY_AUTO_ORIGINAL_IMAGE = "feature_auto_original_image_enabled"
    const val KEY_REMOVE_MOMENTS_ADS = "feature_remove_moments_ads_enabled"
    const val KEY_SKIP_MINI_PROGRAM_SPLASH_ADS = "feature_skip_mini_program_splash_ads_enabled"
    const val KEY_SKIP_MINI_PROGRAM_VIDEO_ADS = "feature_skip_mini_program_video_ads_enabled"
    const val KEY_QQ_SPLASH_AD = "feature_qq_splash_ad_removed"
    const val KEY_FAKE_SCAN_CAMERA = "feature_fake_scan_camera_enabled"
    const val KEY_RED_PACKET_DETAILS = "feature_red_packet_details_enabled"
    const val KEY_EXT_LOGIN = "feature_ext_device_login_enabled"
    const val KEY_FAKE_LOCATION = "feature_fake_location_enabled"
    const val KEY_MESSAGE_TIME = "feature_message_time_enabled"
    const val KEY_MESSAGE_TAIL = "feature_message_tail_enabled"
    const val KEY_PROFILE_ID = "feature_profile_id_enabled"
    const val KEY_REAL_NAME_TAIL = "feature_real_name_tail_enabled"
    const val KEY_GROUP_MEMBER_INVITER = "feature_group_member_inviter_enabled"
    const val KEY_GROUP_MEMBER_HISTORY = "feature_group_member_history_enabled"
    const val KEY_REPEAT_MESSAGE = "feature_repeat_message_enabled"
    const val KEY_VOICE_FORWARD = "feature_voice_forward_enabled"
    const val KEY_REMOVE_FORWARD_LIMIT = "feature_remove_forward_limit_enabled"
    const val KEY_EMOJI_SAVE = "feature_emoji_save_enabled"
    const val KEY_EDIT_MESSAGE = "feature_edit_message_enabled"
    const val KEY_EDIT_MESSAGE_TIME = "feature_edit_message_time_enabled"
    const val KEY_CALL_MEDIA_LIMIT = "feature_call_media_limit_enabled"
    const val KEY_MOMENTS_BOTTOM_DETAIL = "feature_moments_bottom_detail_enabled"
    const val KEY_SNS_ANTI_RECALL = "feature_sns_anti_recall_enabled"
    const val KEY_FAKE_SNS_LIKE = "feature_fake_sns_like_enabled"
    const val KEY_FAKE_SNS_COMMENT = "feature_fake_sns_comment_enabled"
    const val KEY_FAKE_SNS_FORWARD = "feature_fake_sns_forward_enabled"
    const val KEY_SEC_MSG = "feature_sec_msg_enabled"
    const val KEY_GAME_EMOJI = "feature_game_emoji_enabled"
    const val KEY_FAKE_BALANCE = "feature_fake_balance_enabled"
    const val KEY_DISABLE_HOT_UPDATE = "feature_disable_hot_update_enabled"
    const val KEY_TABLET_MODE = "feature_tablet_mode_enabled"
    const val KEY_WECHAT_STEP = "feature_wechat_step_enabled"
    const val KEY_WECHAT_STEP_AUTO_STEP = "wechat_step_auto_step"
    const val KEY_WECHAT_STEP_AUTO_STOP = "wechat_step_auto_stop"
    const val KEY_WECHAT_STEP_QUIET_START = "wechat_step_quiet_start"
    const val KEY_WECHAT_STEP_QUIET_END = "wechat_step_quiet_end"
    const val KEY_PLUS_MENU = "feature_plus_menu_enabled"
    const val KEY_FRIEND_CHECK = "feature_friend_check_enabled"
    const val KEY_SCHEDULED_SEND = "feature_scheduled_send_enabled"
    const val DEFAULT_ENABLED = true
    const val DEFAULT_TYPING_REPORT_BLOCK = false
    const val DEFAULT_FAKE_VOICE_DURATION = false
    const val DEFAULT_REMOVE_FORWARD_LIMIT = false
    const val DEFAULT_FAKE_VOICE_DURATION_MS = "1000"
    const val DEFAULT_AUTO_ORIGINAL_IMAGE = false
    const val DEFAULT_REMOVE_MOMENTS_ADS = false
    const val DEFAULT_SKIP_MINI_PROGRAM_SPLASH_ADS = false
    const val DEFAULT_FAKE_SCAN_CAMERA = false
    const val DEFAULT_RED_PACKET_DETAILS = false
    const val DEFAULT_EXT_LOGIN = false
    const val DEFAULT_FAKE_LOCATION = false
    const val DEFAULT_MESSAGE_TIME = false
    const val DEFAULT_MESSAGE_TAIL = false
    const val DEFAULT_PROFILE_ID = false
    const val DEFAULT_REAL_NAME_TAIL = false
    const val DEFAULT_GROUP_MEMBER_INVITER = false
    const val DEFAULT_GROUP_MEMBER_HISTORY = false
    const val DEFAULT_REPEAT_MESSAGE = false
    const val DEFAULT_VOICE_FORWARD = false
    const val DEFAULT_CALL_MEDIA_LIMIT = false
    const val DEFAULT_MOMENTS_BOTTOM_DETAIL = false
    const val DEFAULT_SNS_ANTI_RECALL = false
    const val DEFAULT_FAKE_SNS_LIKE = false
    const val DEFAULT_FAKE_SNS_COMMENT = false
    const val DEFAULT_FAKE_SNS_FORWARD = false
    const val DEFAULT_SEC_MSG = false
    const val DEFAULT_GAME_EMOJI = false
    const val DEFAULT_FAKE_BALANCE = false
    const val DEFAULT_EDIT_MESSAGE_TIME = false
    const val DEFAULT_DISABLE_HOT_UPDATE = false
    const val DEFAULT_WECHAT_STEP = false
    const val DEFAULT_FRIEND_CHECK = false
    const val DEFAULT_SCHEDULED_SEND = false
    const val DEFAULT_FRIEND_CHECK_TAG_NAME = "已删除"
    const val DEFAULT_WECHAT_STEP_AUTO_STEP = "0"
    const val DEFAULT_WECHAT_STEP_AUTO_STOP = "100000"
    const val MAX_WECHAT_STEP_BOOST = 100000
    const val MAX_WECHAT_STEP_AUTO_STEP = 1000
    const val MIN_WECHAT_STEP_AUTO_STOP = 10000
    const val MAX_WECHAT_STEP_AUTO_STOP = 100000

    const val DEFAULT_TABLET_MODE = false
    const val DEFAULT_PLUS_MENU = true
    const val DEFAULT_ANTI_REVOKE = false
    const val DEFAULT_ANTI_REVOKE_NOTICE = true
    const val DEFAULT_ANTI_REVOKE_NOTICE_TEXT = "{name}撤回了一条消息:{content}"
    const val DEFAULT_ANTI_REVOKE_TIME_FORMAT = "HH:mm:ss"
    const val DEFAULT_ANTI_REVOKE_SHOW_NATIVE_NOTICE = true
    const val DEFAULT_ANTI_REVOKE_SELF_CUSTOM_NOTICE = false
}

/** 配置读取来源。 */
interface ConfigSource {
    val origin: String
    fun getBoolean(key: String, default: Boolean): Boolean
    fun getString(key: String, default: String): String
}
