package com.x.feature.wechat

import com.x.config.XConfig
import com.x.feature.FeatureProcess
import com.x.feature.FeatureSpec

/** 微信宿主功能清单。 */
object WeChatFeatures {

    /** 微信宿主编号。 */
    const val HOST_ID: String = "wechat"

    /** 启动诊断。 */
    val HOST_DIAGNOSTICS = FeatureSpec(
            id = "host_diagnostics",
            label = "启动诊断",
            summary = "记录启动和功能状态，供排查使用",
            defaultEnabled = true,
            hostId = HOST_ID,
            group = "OTHER",
            locked = true
    )

    /** 防撤回。 */
    val ANTI_REVOKE = FeatureSpec(
            id = "anti_revoke",
            label = "防撤回",
            summary = "保留撤回消息并显示提示",
            defaultEnabled = false,
            requiredTargets = listOf("revoke_entry"),
            hostId = HOST_ID,
            group = "CHAT",
            configKey = "anti_revoke",
            requiresHostApis = true
    )

    /** 消息时间。 */
    val MESSAGE_TIME = FeatureSpec(
            supportsLateInstall = true,
            id = "message_time",
            label = "消息时间",
            summary = "自定义时间随头像上下方显示",
            defaultEnabled = false,
            requiredTargets = listOf("chat_bind"),
            hostId = HOST_ID,
            group = "CHAT",
            configKey = "feature_message_time_enabled"
    )

    /** 消息小尾巴。 */
    val MESSAGE_TAIL = FeatureSpec(
            id = "message_tail",
            label = "消息小尾巴",
            summary = "发送文字消息时附带应用来源栏",
            defaultEnabled = false,
            requiredTargets = listOf("send_text_entry", "send_text_extract"),
            hostId = HOST_ID,
            group = "CHAT",
            configKey = XConfig.KEY_MESSAGE_TAIL
    )

    /** 显示原始 ID。 */
    val PROFILE_ID = FeatureSpec(
            id = "profile_id",
            label = "显示原始ID",
            summary = "显示原始 ID，点击复制",
            defaultEnabled = false,
            requiredTargets = listOf(
                    "profile_contact_init", "profile_contact_click",
                    "profile_chatroom_init", "profile_chatroom_click"
            ),
            hostId = HOST_ID,
            group = "OTHER",
            configKey = "feature_profile_id_enabled"
    )

    /** 实名校验。 */
    val REAL_NAME_TAIL = FeatureSpec(
            id = "real_name_tail",
            label = "实名校验",
            summary = "显示脱敏实名，点击可重查",
            defaultEnabled = false,
            requiredTargets = listOf("profile_contact_init", "profile_contact_click"),
            optionalTargets = listOf("group_nickname_bind", "ai_message_insert", "message_identity",
                    "before_transfer_scene", "net_scene_queue"),
            hostId = HOST_ID,
            group = "OTHER",
            configKey = "feature_real_name_tail_enabled"
    )

    /** 群成员邀请人。 */
    val GROUP_MEMBER_INVITER = FeatureSpec(
            id = "group_member_inviter",
            label = "群成员邀请人",
            summary = "显示邀请人，点击进入对方主页",
            defaultEnabled = XConfig.DEFAULT_GROUP_MEMBER_INVITER,
            requiredTargets = listOf("profile_contact_init", "profile_contact_click", "message_identity"),
            optionalTargets = listOf("display_name"),
            hostId = HOST_ID,
            group = "OTHER",
            configKey = XConfig.KEY_GROUP_MEMBER_INVITER
    )

    /** 群成员发言历史。 */
    val GROUP_MEMBER_HISTORY = FeatureSpec(
            id = "group_member_history",
            label = "群成员发言历史",
            summary = "查看该成员的发言历史",
            defaultEnabled = false,
            requiredTargets = listOf(
                    "profile_contact_init", "profile_contact_click", "group_member_record_page"
            ),
            hostId = HOST_ID,
            group = "OTHER",
            configKey = "feature_group_member_history_enabled"
    )

    /** 群成员动态。 */
    val GROUP_ACTIVITY = FeatureSpec(
            id = "group_activity",
            label = "群成员动态",
            summary = "提醒群昵称变化和成员退群",
            defaultEnabled = false,
            requiredTargets = listOf(
                    "chatroom_memberlist_write", "chatroom_roomdata_write", "system_notice_insert",
                    "group_activity_link", "message_identity", "message_insert"
            ),
            optionalTargets = listOf(
                    "display_name", "ai_text_scene", "net_scene_queue",
                    "ai_contact_exclusions", "ai_contact_invisible", "chat_bind"
            ),
            hostId = HOST_ID,
            group = "OTHER",
            configKey = "feature_group_activity_enabled"
    )

    val MOMENTS_SOURCE = FeatureSpec(
            id = "moments_source", label = "朋友圈小尾巴", summary = "发布朋友圈时附带应用来源",
            defaultEnabled = false, requiredTargets = listOf("source_commit", "source_sdk_id", "source_sdk_name"),
            hostId = HOST_ID, group = "MOMENTS", configKey = "feature_moments_source_enabled"
    )

    /** 引用复读。 */
    val REPEAT_MESSAGE = FeatureSpec(
            id = "repeat_message",
            label = "引用复读",
            summary = "左滑引用，右滑或长按复读",
            defaultEnabled = false,
            requiredTargets = listOf("chat_bind", "message_menu_create", "message_menu_click"),
            optionalTargets = listOf("voice_info_remove", "voice_send_fail", "chat_quote_input", "chat_quote_render", "ai_chat_talker"),
            hostId = HOST_ID,
            group = "CHAT",
            configKey = "feature_repeat_message_enabled"
    )

    /** 语音转发保存。 */
    val VOICE_FORWARD = FeatureSpec(
            id = "voice_forward",
            label = "语音转发保存",
            summary = "长按语音转发或保存为 MP3",
            defaultEnabled = false,
            requiredTargets = listOf("chat_bind", "message_menu_create", "message_menu_click"),
            optionalTargets = listOf("voice_info_remove", "voice_send_fail"),
            hostId = HOST_ID,
            group = "CHAT",
            configKey = "feature_voice_forward_enabled"
    )

    /** 保存表情包。 */
    val EMOJI_SAVE = FeatureSpec(
            id = "emoji_save",
            label = "保存表情包",
            summary = "长按表情保存为图片",
            defaultEnabled = false,
            requiredTargets = listOf("chat_bind", "message_menu_create", "message_menu_click"),
            hostId = HOST_ID,
            group = "CHAT",
            configKey = "feature_emoji_save_enabled"
    )

    /** 伪造语音时长。 */
    val FAKE_VOICE_DURATION = FeatureSpec(
            id = "fake_voice_duration",
            label = "伪造语音时长",
            summary = "修改语音时长显示，不改音频",
            defaultEnabled = false,
            requiredTargets = listOf("voice_recorder_duration"),
            hostId = HOST_ID,
            group = "CHAT",
            configKey = "feature_fake_voice_duration_enabled"
    )

    /** 修改消息时间。 */
    val EDIT_MESSAGE = FeatureSpec(
            id = "edit_message",
            label = "修改消息时间",
            summary = "长按改消息，可还原",
            defaultEnabled = false,
            requiredTargets = listOf("chat_bind", "message_menu_create", "message_menu_click",
                    "message_identity", "message_change_notify"),
            optionalTargets = listOf("chat_time_format"),
            hostId = HOST_ID,
            group = "CHAT",
            configKey = XConfig.KEY_EDIT_MESSAGE
    )

    /** 解除通话限制。 */
    val CALL_MEDIA_LIMIT = FeatureSpec(
            id = "call_media_limit",
            label = "解除通话限制",
            summary = "通话中允许发送语音和播放视频",
            defaultEnabled = false,
            requiredTargets = listOf("call_media_voice_occupied", "call_media_multitalk_occupied"),
            optionalTargets = listOf("call_media_voice_guard", "call_media_record_guard", "call_media_video_guard",
                    "call_media_appbrand_occupied", "call_media_phone_occupied"),
            hostId = HOST_ID,
            group = "CHAT",
            configKey = "feature_call_media_limit_enabled"
    )

    /** 不显示正在输入。 */
    val TYPING_REPORT_BLOCK = FeatureSpec(
            id = "block_typing_report",
            label = "不显示正在输入",
            summary = "不向对方发送正在输入状态",
            defaultEnabled = false,
            requiredTargets = listOf("block_typing_report"),
            hostId = HOST_ID,
            group = "CHAT",
            configKey = "feature_block_typing_report_enabled"
    )

    /** 移除转发限制。 */
    val REMOVE_FORWARD_LIMIT = FeatureSpec(
            id = "remove_forward_limit",
            label = "移除转发限制",
            summary = "解除单次转发会话数限制",
            defaultEnabled = false,
            requiredTargets = listOf(
                    "forward_limit_check",
                    "forward_limit_page",
                    "forward_limit_mvvm_contact",
                    "forward_limit_uic",
                    "forward_limit_uic_contact"
            ),
            hostId = HOST_ID,
            group = "CHAT",
            configKey = "feature_remove_forward_limit_enabled"
    )

    /** 朋友圈去广告。 */
    val REMOVE_MOMENTS_ADS = FeatureSpec(
            id = "remove_moments_ads",
            label = "朋友圈去广告",
            summary = "隐藏朋友圈信息流广告",
            defaultEnabled = false,
            hostId = HOST_ID,
            group = "ADS",
            configKey = "feature_remove_moments_ads_enabled"
    )

    /** 小程序开屏广告。 */
    val MINI_PROGRAM_SPLASH_ADS = FeatureSpec(
            id = "mini_program_splash_ads",
            label = "小程序开屏广告",
            summary = "隐藏小程序开屏广告",
            defaultEnabled = false,
            requiredTargets = listOf("appbrand_splash_ad_gate", "appbrand_splash_ad_request"),
            hostId = HOST_ID,
            group = "ADS",
            configKey = "feature_skip_mini_program_splash_ads_enabled",
            processes = setOf(FeatureProcess.MAIN, FeatureProcess.WEB)
    )

    /** 小程序广告：激励视频直接判定看完，插屏广告不再展示。 */
    val MINI_PROGRAM_VIDEO_ADS = FeatureSpec(
            id = "mini_program_video_ads",
            label = "小程序广告",
            summary = "跳过小程序激励视频和插屏广告",
            defaultEnabled = false,
            hostId = HOST_ID,
            group = "ADS",
            configKey = "feature_skip_mini_program_video_ads_enabled",
            processes = setOf(FeatureProcess.MAIN, FeatureProcess.WEB),
            optionalTargets = listOf("channels_reward_receiver", "playable_status_new",
                    "playable_status_old", "appbrand_js_runtime")
    )

    /** 小程序嵌入广告。 */
    val MINI_PROGRAM_EMBEDDED_ADS = FeatureSpec(
            id = "mini_program_embedded_ads",
            label = "小程序嵌入广告",
            summary = "清理小程序页面中的标准广告位",
            defaultEnabled = false,
            requiredTargets = listOf("mini_ad_request", "brand_ad_transfer"),
            hostId = HOST_ID,
            group = "ADS",
            configKey = "feature_mini_program_embedded_ads_enabled",
            processes = setOf(FeatureProcess.MAIN, FeatureProcess.WEB)
    )

    /** 公众号正文广告。 */
    val ARTICLE_ADS = FeatureSpec(
            id = "article_ads",
            label = "公众号正文广告",
            summary = "清理公众号文章的标准广告位",
            defaultEnabled = false,
            requiredTargets = listOf("net_scene_dispatch"),
            hostId = HOST_ID,
            group = "ADS",
            configKey = "feature_article_ads_enabled"
    )

    /** 公众号信息流广告。 */
    val OFFICIAL_FEED_ADS = FeatureSpec(
            id = "official_feed_ads",
            label = "公众号信息流广告",
            summary = "清理订阅号与推荐列表中的广告",
            defaultEnabled = false,
            requiredTargets = listOf("net_scene_dispatch"),
            hostId = HOST_ID,
            group = "ADS",
            configKey = "feature_official_feed_ads_enabled"
    )

    /** 朋友圈底部详情。 */
    val MOMENTS_BOTTOM_DETAIL = FeatureSpec(
            id = "moments_bottom_detail",
            label = "朋友圈底部详情",
            summary = "将朋友圈相对时间改为完整时间",
            defaultEnabled = false,
            requiredTargets = listOf("moments_detail_time"),
            hostId = HOST_ID,
            group = "MOMENTS",
            configKey = "feature_moments_bottom_detail_enabled"
    )

    /** 朋友圈防删除。 */
    val SNS_ANTI_RECALL = FeatureSpec(
            id = "sns_anti_recall",
            label = "朋友圈防删除",
            summary = "在本机保留被删动态与评论",
            defaultEnabled = false,
            requiredTargets = listOf("sns_delete"),
            optionalTargets = listOf("sns_comment_read", "sns_comment_improve_read",
                    "sns_comment_bind", "sns_comment_format", "sns_comment_delete"),
            hostId = HOST_ID,
            group = "MOMENTS",
            configKey = "feature_sns_anti_recall_enabled"
    )

    /** 朋友圈伪集赞。 */
    val FAKE_SNS_LIKE = FeatureSpec(
            id = "fake_sns_like",
            label = "朋友圈伪集赞",
            summary = "在本机动态添加虚构点赞",
            defaultEnabled = false,
            requiredTargets = listOf("sns_menu_create", "sns_delete"),
            optionalTargets = listOf("message_identity", "ai_contact_exclusions", "ai_contact_invisible",
                    "display_name", "sns_like_tuple"),
            hostId = HOST_ID,
            group = "MOMENTS",
            configKey = "feature_fake_sns_like_enabled"
    )

    /** 朋友圈伪评论。 */
    val FAKE_SNS_COMMENT = FeatureSpec(
            id = "fake_sns_comment",
            label = "朋友圈伪评论",
            summary = "在本机动态添加虚构评论",
            defaultEnabled = false,
            requiredTargets = listOf("sns_menu_create", "sns_delete"),
            optionalTargets = listOf("message_identity", "ai_contact_exclusions", "ai_contact_invisible",
                    "display_name", "sns_like_tuple"),
            hostId = HOST_ID,
            group = "MOMENTS",
            configKey = "feature_fake_sns_comment_enabled"
    )

    /** 安全消息。 */
    val SEC_MSG = FeatureSpec(
            id = "sec_msg",
            label = "安全消息",
            summary = "发送文本带标记或屏蔽本机效果",
            defaultEnabled = XConfig.DEFAULT_SEC_MSG,
            requiredTargets = listOf(
                    "ai_message_insert", "message_identity", "sec_msg_merge", "sec_msg_raw_sfn"
            ),
            optionalTargets = listOf("sec_msg_full_check"),
            hostId = HOST_ID,
            group = "CHAT",
            configKey = XConfig.KEY_SEC_MSG
    )

    /** 转发朋友圈。 */
    val FAKE_SNS_FORWARD = FeatureSpec(
            id = "fake_sns_forward",
            label = "转发朋友圈",
            summary = "长按动态转发到聊天或朋友圈",
            defaultEnabled = false,
            requiredTargets = listOf("sns_menu_create", "sns_delete"),
            optionalTargets = listOf(
                    "sns_core_down_manager", "sns_core_video_service", "sns_core_acc_path",
                    "sns_image_download", "sns_video_download", "sns_video_cdn_media_id",
                    "sns_video_full_path", "sns_video_finished_path", "sns_video_path",
                    "sns_video_thumb_path", "sns_media_file_path",
                    "sns_big_name", "sns_thumb_name", "sns_string_id", "sns_forward_done",
                    "sns_like_tuple",
                    "sns_music_share_xml", "sns_appmsg_xml_serialize", "sns_finder_card_xml", "sns_finder_feed_xml"
            ),
            hostId = HOST_ID,
            group = "MOMENTS",
            configKey = XConfig.KEY_FAKE_SNS_FORWARD
    )

    /** 平板模式。 */
    val TABLET_MODE = FeatureSpec(
            id = "tablet_mode",
            label = "平板模式",
            summary = "以平板设备信息登录微信",
            defaultEnabled = false,
            requiredTargets = listOf("tablet_pad_check"),
            hostId = HOST_ID,
            group = "OTHER",
            configKey = "feature_tablet_mode_enabled"
    )

    /** 自动登录确认。 */
    val EXT_LOGIN = FeatureSpec(
            id = "ext_device_login",
            label = "自动登录确认",
            summary = "自动确认手机上的新设备登录",
            defaultEnabled = false,
            hostId = HOST_ID,
            group = "OTHER",
            configKey = "feature_ext_device_login_enabled"
    )

    /** 虚拟定位。 */
    val FAKE_LOCATION = FeatureSpec(
            id = "fake_location",
            label = "虚拟定位",
            summary = "使用设定的虚拟坐标",
            defaultEnabled = false,
            hostId = HOST_ID,
            group = "OTHER",
            configKey = "feature_fake_location_enabled"
    )

    /** 指定骰子猜拳。 */
    val GAME_EMOJI = FeatureSpec(
            id = "game_emoji",
            label = "指定骰子猜拳",
            summary = "指定骰子和猜拳的结果",
            defaultEnabled = false,
            requiredTargets = listOf("game_emoji_send"),
            hostId = HOST_ID,
            group = "OTHER",
            configKey = "feature_game_emoji_enabled"
    )

    /** 伪造零钱。 */
    val FAKE_BALANCE = FeatureSpec(
            id = "fake_balance",
            label = "伪造零钱",
            summary = "仅在本机显示设定的零钱金额",
            defaultEnabled = false,
            hostId = HOST_ID,
            group = "PAYMENT",
            configKey = "feature_fake_balance_enabled"
    )

    /** 红包详情增强。 */
    val RED_PACKET_DETAILS = FeatureSpec(
            id = "red_packet_details",
            label = "红包详情增强",
            summary = "金额、人数、领取时间",
            defaultEnabled = false,
            requiredTargets = listOf("red_packet_time"),
            hostId = HOST_ID,
            group = "PAYMENT",
            configKey = "feature_red_packet_details_enabled"
    )

    /** 后台自动领取红包。 */
    val AUTO_RED_PACKET = FeatureSpec(
            id = "auto_red_packet", label = "自动抢红包", summary = "后台领取普通与企业红包",
            defaultEnabled = false, hostId = HOST_ID, group = "PAYMENT",
            configKey = "feature_auto_red_packet_enabled",
            requiredTargets = listOf("message_identity", "ai_message_insert", "net_scene_queue",
                    "red_packet_receive_scene", "red_packet_receive_callback", "red_packet_open"),
            optionalTargets = listOf("red_packet_receive_union_scene", "red_packet_receive_union_callback",
                    "red_packet_open_union_callback", "ai_contact_exclusions", "ai_contact_invisible", "display_name")
    )

    /** 自动接收待领取转账。 */
    val AUTO_RECEIVE_TRANSFER = FeatureSpec(
            id = "auto_receive_transfer", label = "自动接收转账", summary = "自动接收发给当前账号的转账",
            defaultEnabled = false, hostId = HOST_ID, group = "PAYMENT",
            configKey = "feature_auto_receive_transfer_enabled",
            requiredTargets = listOf("message_identity", "ai_message_insert", "net_scene_queue",
                    "transfer_operation_scene", "transfer_operation_callback"),
            optionalTargets = listOf("ai_contact_exclusions", "ai_contact_invisible", "display_name")
    )

    /** 相册扫码伪装。 */
    val FAKE_SCAN_CAMERA = FeatureSpec(
            id = "fake_scan_camera",
            label = "相册扫码伪装",
            summary = "将相册扫码来源标记为相机",
            defaultEnabled = false,
            requiredTargets = listOf("scan_camera_handler"),
            hostId = HOST_ID,
            group = "OTHER",
            configKey = "feature_fake_scan_camera_enabled"
    )

    /** 屏蔽热更新。 */
    val DISABLE_HOT_UPDATE = FeatureSpec(
            id = "disable_hot_update",
            label = "屏蔽热更新",
            summary = "阻止微信加载热更新补丁",
            defaultEnabled = false,
            hostId = HOST_ID,
            group = "OTHER",
            configKey = "feature_disable_hot_update_enabled"
    )

    /** 加号菜单入口。 */
    val PLUS_MENU = FeatureSpec(
            id = "plus_menu",
            label = "加号菜单入口",
            summary = "在加号菜单添加模块设置入口",
            defaultEnabled = true,
            requiredTargets = listOf("plus_menu_on_item_click"),
            hostId = HOST_ID,
            group = "OTHER",
            configKey = "feature_plus_menu_enabled"
    )

    /** 自动原图。 */
    val AUTO_ORIGINAL_IMAGE = FeatureSpec(
            id = "auto_original_image",
            label = "自动原图",
            summary = "发送或查看图片时优先使用原图",
            defaultEnabled = false,
            requiredTargets = listOf("gallery_send_page", "chat_gallery_send", "chat_gallery_resume"),
            hostId = HOST_ID,
            group = "CHAT",
            configKey = "feature_auto_original_image_enabled"
    )

    /** 设置页入口。 */
    val SETTINGS_ENTRY = FeatureSpec(
            id = "settings_entry",
            label = "设置页入口",
            summary = "在「我-设置」添加模块入口",
            defaultEnabled = true,
            hostId = HOST_ID,
            group = "OTHER",
            configKey = "feature_settings_entry_enabled",
            locked = true
    )

    /** 聊天总结。 */
    val AI_SUMMARY = FeatureSpec(
            id = "ai_chat_summary", label = "聊天总结", summary = "按时间整理聊天要点",
            defaultEnabled = false, hostId = HOST_ID, group = "AI", configKey = "feature_ai_chat_summary_enabled",
            requiredTargets = listOf("message_identity", "ai_text_scene", "net_scene_queue", "ai_chat_plus_bind", "ai_chat_talker"),
            optionalTargets = listOf("ai_contact_exclusions", "ai_contact_invisible", "display_name")
    )

    val AI_REPLY = FeatureSpec(
            id = "ai_auto_reply", label = "自动回复", summary = "好友私聊与群内 @我",
            defaultEnabled = false, hostId = HOST_ID, group = "AI", configKey = "feature_ai_auto_reply_enabled",
            requiredTargets = listOf("message_identity", "ai_message_insert", "net_scene_queue", "ai_text_scene", "ai_message_mentions", "ai_contact_exclusions", "ai_contact_invisible", "ai_account_ready", "ai_account_release"),
            optionalTargets = listOf("ai_chat_plus_bind", "ai_chat_talker", "display_name", "voice_info_remove", "voice_send_fail",
                    "ai_image_thumbnail_path", "ai_image_original_path")
    )

    val API_MESSAGE = FeatureSpec(
            id = "api_message", label = "接口调用", summary = "自定义接口，支持关键词触发",
            defaultEnabled = false, hostId = HOST_ID, group = "CHAT", configKey = "feature_api_message_enabled",
            optionalTargets = listOf("voice_info_remove", "voice_send_fail", "ai_message_insert", "message_identity",
                    "ai_message_mentions", "ai_text_scene", "net_scene_queue", "ai_chat_plus_bind", "ai_chat_talker",
                    "display_name")
    )

    /** 微信运动步数。 */
    val WECHAT_STEP = FeatureSpec(
            id = "wechat_step",
            label = "微信步数",
            summary = "读取手机计步，支持手动与自动",
            defaultEnabled = false,
            requiredTargets = listOf("wechat_step_upload"),
            optionalTargets = listOf("wechat_step_today", "wechat_step_service", "wechat_step_scene", "net_scene_queue"),
            hostId = HOST_ID,
            group = "OTHER",
            configKey = "feature_wechat_step_enabled"
    )

    /** 好友删除检测。 */
    val FRIEND_CHECK = FeatureSpec(
            id = "friend_check",
            label = "好友删除检测",
            summary = "检测单向好友，可打标或删除",
            defaultEnabled = XConfig.DEFAULT_FRIEND_CHECK,
            requiredTargets = listOf(
                    "remittance_scene", "remittance_callback", "contact_delete",
                    "contact_label_list", "contact_label_add", "contact_label_apply",
                    "profile_contact_init", "net_scene_queue"
            ),
            hostId = HOST_ID,
            group = "OTHER",
            configKey = XConfig.KEY_FRIEND_CHECK
    )

    /** 定时发送。 */
    val SCHEDULED_SEND = FeatureSpec(
            id = "scheduled_send",
            label = "定时发送",
            summary = "按设定时间自动发送聊天内容",
            defaultEnabled = XConfig.DEFAULT_SCHEDULED_SEND,
            requiredTargets = listOf(
                    "ai_text_scene", "net_scene_queue",
                    "scheduled_send_image", "scheduled_send_video",
                    "scheduled_send_file"
            ),
            hostId = HOST_ID,
            group = "AI",
            configKey = XConfig.KEY_SCHEDULED_SEND
    )

    /** 全部功能。 */
    val all: List<FeatureSpec> = listOf(
            HOST_DIAGNOSTICS, ANTI_REVOKE, MESSAGE_TIME, MESSAGE_TAIL,
            PROFILE_ID, REAL_NAME_TAIL, GROUP_MEMBER_INVITER, GROUP_MEMBER_HISTORY,
            GROUP_ACTIVITY,
            FRIEND_CHECK,
            MOMENTS_SOURCE, REPEAT_MESSAGE, EMOJI_SAVE, VOICE_FORWARD,
            FAKE_VOICE_DURATION, EDIT_MESSAGE, CALL_MEDIA_LIMIT, TYPING_REPORT_BLOCK,
            REMOVE_FORWARD_LIMIT,
            REMOVE_MOMENTS_ADS, MINI_PROGRAM_SPLASH_ADS, MINI_PROGRAM_VIDEO_ADS,
            MINI_PROGRAM_EMBEDDED_ADS, ARTICLE_ADS, OFFICIAL_FEED_ADS,
            MOMENTS_BOTTOM_DETAIL,
            SNS_ANTI_RECALL,
            SEC_MSG,
            FAKE_SNS_LIKE, FAKE_SNS_COMMENT, FAKE_SNS_FORWARD,
            TABLET_MODE, EXT_LOGIN, FAKE_LOCATION, GAME_EMOJI,
            WECHAT_STEP,
            FAKE_BALANCE, RED_PACKET_DETAILS, AUTO_RED_PACKET, AUTO_RECEIVE_TRANSFER,
            FAKE_SCAN_CAMERA, DISABLE_HOT_UPDATE,
            AUTO_ORIGINAL_IMAGE,
            PLUS_MENU, SETTINGS_ENTRY, AI_SUMMARY, AI_REPLY, API_MESSAGE, SCHEDULED_SEND
    )

    init {
        check(all.size == all.map { it.id }.toSet().size) { "微信功能编号重复" }
        all.forEach { check(it.hostId == HOST_ID) { "微信功能宿主不符: ${it.id}" } }
    }
}
