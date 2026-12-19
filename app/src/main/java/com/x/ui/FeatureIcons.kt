package com.x.ui

import androidx.compose.ui.graphics.vector.ImageVector

/** 功能入口、搜索结果与详情主开关的图标。 */
internal fun FeatureUi.listIcon(): ImageVector = when (id) {
    "anti_revoke", "qq_anti_recall" -> XIcons.Shield
    "message_time", "qq_message_time" -> XIcons.Clock
    "repeat_message", "qq_repeat" -> XIcons.Repeat
    "voice_forward" -> XIcons.Audio
    "api_message" -> XIcons.Link
    "emoji_save" -> XIcons.Emoji
    "fake_voice_duration" -> XIcons.Stopwatch
    "edit_message" -> XIcons.Edit
    "call_media_limit" -> XIcons.Phone
    "block_typing_report" -> XIcons.TypingOff
    "remove_forward_limit" -> XIcons.Forward
    "auto_original_image" -> XIcons.Image
    "remove_moments_ads" -> XIcons.AdsOff
    "moments_bottom_detail" -> XIcons.Clock
    "sns_anti_recall" -> XIcons.Shield
    "fake_sns_like" -> XIcons.Heart
    "fake_sns_comment" -> XIcons.Messages
    "mini_program_splash_ads", "qq_splash_ad",
    "mini_program_video_ads", "mini_program_embedded_ads",
    "article_ads", "official_feed_ads" -> XIcons.AdsOff
    "profile_id" -> XIcons.IdCard
    "real_name_tail" -> XIcons.AuthenticityCheck
    "moments_source" -> XIcons.Link
    "group_member_inviter", "group_member_history" -> XIcons.Members
    "tablet_mode" -> XIcons.Tablet
    "ext_device_login" -> XIcons.DeviceCheck
    "fake_location" -> XIcons.Location
    "wechat_step" -> XIcons.Steps
    "game_emoji" -> XIcons.Dice
    "fake_balance" -> XIcons.Wallet
    "red_packet_details", "auto_red_packet" -> XIcons.RedPacket
    "auto_receive_transfer" -> XIcons.Wallet
    "fake_scan_camera" -> XIcons.Scan
    "disable_hot_update" -> XIcons.UpdateOff
    "plus_menu" -> XIcons.AddCircle
    "settings_entry", "qq_settings_entry" -> XIcons.Settings
    "host_diagnostics", "qq_host_diagnostics" -> XIcons.Diagnostics
    "ai_chat_summary" -> XIcons.Notes
    "ai_auto_reply" -> XIcons.Send
    else -> group.icon()
}

internal fun FeatureGroup.icon(): ImageVector = when (this) {
    FeatureGroup.CHAT -> XIcons.Messages
    FeatureGroup.MOMENTS -> XIcons.Image
    FeatureGroup.ADS -> XIcons.AdsOff
    FeatureGroup.PAYMENT -> XIcons.Wallet
    FeatureGroup.OTHER -> XIcons.Settings
    FeatureGroup.AI -> XIcons.Ai
}
