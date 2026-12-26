package com.x.ui

/** 更新日志条目，用于设置页更新日志与站点文档同步。 */
internal data class ChangelogEntry(
        val version: String,
        val title: String,
        val summary: String,
        val changes: List<ChangelogItem>
)

internal data class ChangelogItem(
        val title: String,
        val summary: String
)

internal val changelogEntries = listOf(
        ChangelogEntry(
                version = "2.7.1",
                title = "适配判定修复",
                summary = "修复功能误判接口变化无法使用。",
                changes = listOf(
                        ChangelogItem("功能可用判定", "修复部分功能因接口检查误判而变化待适配、无法使用的问题，改为按实际适配结果判定。"),
                        ChangelogItem("入口适配检查", "修正部分入口的可用性检查，不再误报接口变化，入口在支持的宿主上可正常使用。")
                )
        ),
        ChangelogEntry(
                version = "2.7.0",
                title = "诊断修复与模块日志",
                summary = "新增安全消息与模块日志，优化诊断。",
                changes = listOf(
                        ChangelogItem("自动抢红包", "外部服务不可用只累计失败次数不再误报功能异常，成功命中后可恢复正常状态。"),
                        ChangelogItem("实名自动补查", "入站群消息触发实名自动补查按账号全局去重，未查到结果冷却一天，缓存命中跳过。"),
                        ChangelogItem("修改消息时间", "长按菜单仅在消息显示原生时间条时出现，未显示时间的消息不再显示该项。"),
                        ChangelogItem("模块日志", "新增模块日志页，按等级汇总各进程日志，支持筛选搜索、单击复制与保存分享。"),
                        ChangelogItem("小程序广告", "修复新版微信小程序脚本投递失效，激励视频与插屏广告跳过已恢复。"),
                        ChangelogItem("安全消息", "安全消息与反安全消息可分别开关，开启后发送文本会直接附带安全标记。"),
                        ChangelogItem("保存表情包", "自动适配新版微信保存入口，接口变化时提示待适配并保留可用限制。"),
                        ChangelogItem("聊天总结", "本地统计并入聊天总结并可切换统计方式，自定义总结按所选时间纯文字回答。"),
                        ChangelogItem("接口调用", "支持按关键词或 @我 自动触发并限定生效会话，使用时填写的参数不再保存默认值。")
                )
        ),
        ChangelogEntry(
                version = "2.6.0",
                title = "消息时间与朋友圈优化",
                summary = "时间可还原，朋友圈转发与防删增强。",
                changes = listOf(
                        ChangelogItem("修改消息时间", "沿用微信原生格式并跟随点击切换详情，各格式时间互不影响，可单条恢复。"),
                        ChangelogItem("转发朋友圈", "长按动态经微信原生转发页多选好友，视频可正常发送并精简提示仅留失败说明。"),
                        ChangelogItem("群聊实名尾字", "群聊昵称实名以半角括号追加并跟随昵称字号，任意前导星号统一替换。"),
                        ChangelogItem("评论防删除", "按已读评论补显缺失原文并追加自定义删除标记，留空灰字提示默认标记，可一键恢复。")
                )
        ),
        ChangelogEntry(
                version = "2.5.0",
                title = "红包收款与好友选择",
                summary = "红包名单、好友多选与伪互动优化。",
                changes = listOf(
                        ChangelogItem("自动抢红包", "自动抢红包新增领取自己红包的开关，沿用名单筛选与延迟设置，默认关闭。"),
                        ChangelogItem("联系人选择", "好友与群聊多选时已选项优先显示，搜索和分类仍然可用，取消选择更方便。"),
                        ChangelogItem("伪互动好友选择", "伪集赞与伪评论支持搜索并多选好友，重新打开保留已选结果，添加本地互动更方便。")
                )
        ),
        ChangelogEntry(
                version = "2.4.0",
                title = "定时发送与好友检测",
                summary = "定时发送、群动态、好友检测等新功能。",
                changes = listOf(
                        ChangelogItem("定时发送", "支持多会话与到秒定时，按计划发送文字、图片、视频和文件并提醒失败。"),
                        ChangelogItem("群成员动态", "文字与卡片模板独立编辑，卡片标题和副标题可分别自定义并显示成员、ID 与时间。"),
                        ChangelogItem("好友删除检测", "逐个检测单向好友并按结果分组显示，可一键添加标签或删除确认好友。"),
                        ChangelogItem("消息小尾巴", "发送文字消息时附带来源卡片和发送者头像，可设置或随机选择来源。")
                )
        ),
        ChangelogEntry(
                version = "2.3.0",
                title = "消息时间与搜索优化",
                summary = "消息时间贴近头像，功能搜索更简洁。",
                changes = listOf(
                        ChangelogItem("功能页搜索", "功能页顶栏搜索可匹配当前页全部功能，离开搜索恢复原分类并保留状态。"),
                        ChangelogItem("功能分组", "功能页「支付」分组更名为「钱包」，与零钱、红包和转账功能保持一致。"),
                        ChangelogItem("服务设置", "服务设置中的「选中服务」改为「默认服务」，当前服务标记统一为「默认」。"),
                        ChangelogItem("消息时间", "微信和 QQ 消息时间保持头像旁的设定位置与外观，连续滚动浏览聊天记录更流畅。"),
                        ChangelogItem("自动原图", "微信新版相册选图时可自动勾选原图，实况自动勾选独立开关，大图仍可请求原图。"),
                        ChangelogItem("组件样式", "用量进度条、分割线和功能图标统一使用官方组件样式，界面风格更一致。")
                )
        ),
        ChangelogEntry(
                version = "2.2.0",
                title = "自动适配与回复设置",
                summary = "更新后自动复查，优化自动回复。",
                changes = listOf(
                        ChangelogItem("自动适配", "宿主更新后自动复查并显示检查与通过时间，失败保留可用缓存，首页显示适配方式。"),
                        ChangelogItem("运行状态", "首页汇总异常功能，优先列出已开启项，并标明未开启项与待重启状态。"),
                        ChangelogItem("设置界面", "统一单选、滑杆和能力图标，功能页默认按分组展示并优化搜索与开关计数显示。"),
                        ChangelogItem("消息时间", "微信和 QQ 消息时间贴近头像显示，保持头像大小与设定字号，减少进入聊天时闪烁。"),
                        ChangelogItem("朋友圈小尾巴", "支持搜索应用预设和自定义来源，清空名称和应用 ID 后显示「未设置」提示。"),
                        ChangelogItem("引用复读", "滑动引用消息后直接显示原生引用内容，松手平滑回位，操作更顺手。"),
                        ChangelogItem("自动回复", "群聊按本次发言识别提及并合并重复问题，连续文字可合并，媒体按需附带配文。"),
                        ChangelogItem("聊天总结", "使用默认模型时也可由自动回复调用，按今天、昨天或最近生成总结长图并发送。"),
                        ChangelogItem("模型与工具", "显示实际模型并保留多服务选择，支持调整工具上限、按话题筛选背景与生成媒体。"),
                        ChangelogItem("用量与诊断", "用量卡片总 Token 同样使用 K/M/B 简写，最近失败记录支持一键复制。"),
                        ChangelogItem("配置与备份", "备份默认包含明文密钥，导入覆盖失败时会自动恢复原配置，避免数据丢失。")
                )
        ),
        ChangelogEntry(
                version = "2.1.0",
                title = "回复与总结优化",
                summary = "群聊 @ 触发，总结与回复更自然。",
                changes = listOf(
                        ChangelogItem("群聊 @ 触发", "群聊中复制或手打 @机器人 的文字消息也会触发回复，其他成员的 @ 不触发。"),
                        ChangelogItem("聊天总结", "模型输出达到上限时保留已生成内容继续完成，文字、引用、链接与文件等参与总结。"),
                        ChangelogItem("自动回复", "联网搜索与网页读取默认可用，单次回复最多调用八轮工具，回复改为口语并精简篇幅。"),
                        ChangelogItem("公众号文章", "网页读取支持压缩传输并放宽大页面限制，自动回复可获取公众号卡片文章正文并总结。"),
                        ChangelogItem("运行效率", "聊天总结可连续查看处理进度，长记录与多张图片的整理更顺畅，联网查询等待更少。"),
                        ChangelogItem("语音与视频生成", "自动回复可生成语音、视频并随回复发送，媒体生成成功后只发送媒体，不再附带正文。")
                )
        ),
        ChangelogEntry(
                version = "2.0.0",
                title = "适配 8.0.81",
                summary = "可查看群成员邀请人，步数自动刷新。",
                changes = listOf(
                        ChangelogItem("群成员邀请人", "群成员资料页新增邀请人并显示在右侧，点击可进入对方主页，默认关闭。"),
                        ChangelogItem("微信步数", "打开页面自动读取手机计步，今日步数卡片位于总开关下方，支持自动停止与静默时段。"),
                        ChangelogItem("自动回复", "限制上下文长度并自动清理失败状态，避免超长记录导致后续消息无法继续回复。"),
                        ChangelogItem("功能页", "搜索覆盖全部功能，功能副标题精简为单行，标签支持拖动切换，接口可直接配置。"),
                        ChangelogItem("设置界面", "统一标签和设置界面样式，退出设置页后正确恢复宿主系统栏，界面更整洁。"),
                        ChangelogItem("智能", "用量卡片和明细同步更新，聊天总结支持查看昨天与更早时间的聊天内容。"),
                        ChangelogItem("数据管理", "支持清理当前宿主的数据和缓存，释放存储空间，便于排查异常与重新开始。")
                )
        ),
        ChangelogEntry(
                version = "1.9.1",
                title = "备份与用量",
                summary = "备份更清晰，用量按天统计。",
                changes = listOf(
                        ChangelogItem("配置备份", "配置备份分为模块设置、AI 接口和通用接口三段，格式升级更清晰。"),
                        ChangelogItem("用量明细", "用量按天记录，点击柱状图可查看当天明细，卡片同步展示总量和当天用量。"),
                        ChangelogItem("界面联动", "关闭功能后相关设置同步置灰，隐藏无内容入口，运行详情可展开查看。"),
                        ChangelogItem("QQ 界面", "QQ 底栏去掉没有内容的智能页，设置页与备份只保留模块设置项。"),
                        ChangelogItem("用量重置", "清除 AI 缓存时同步清空用量记录，避免缓存与统计数据不一致。")
                )
        ),
        ChangelogEntry(
                version = "1.9.0",
                title = "看图与联网",
                summary = "自动回复支持看图和联网。",
                changes = listOf(
                        ChangelogItem("看图回复", "自动回复可读取上下文图片发给模型，图片缺失或接口不支持时明确提示。"),
                        ChangelogItem("默认联网搜索", "自动回复默认提供联网搜索和网页读取，无需密钥，模型可继续读取来源。"),
                        ChangelogItem("开放接口能力", "模型可从服务端列表选择，支持流式回复、工具调用与推理设置，接口能力展示更清晰。"),
                        ChangelogItem("通用接口工具", "模型可调用已启用接口并只接收动态参数，固定值与密钥留在模块内。"),
                        ChangelogItem("视频与音乐卡片", "接口返回的视频可发到原会话，带播放地址时支持按音乐卡片发送。"),
                        ChangelogItem("接口配置精简", "通用接口简化参数与结果设置，支持嵌套字段与模板，敏感参数加密保存。"),
                        ChangelogItem("删除入口统一", "AI 服务与通用接口删除统一收进管理分组，并说明清除范围与无法撤销。"),
                        ChangelogItem("媒体结果", "支持接口生图与图片、音频、视频和文件结果，发送前核对账号与原会话。"),
                        ChangelogItem("回复能力调整", "自动回复暂不支持语音识别与语音生成，收到的语音和视频不触发。"),
                        ChangelogItem("登录与收款响应", "修正登录确认复选项对应关系，红包与转账延迟从消息到达时开始计时。")
                )
        ),
        ChangelogEntry(
                version = "1.8.0",
                title = "总结海报与进度重做",
                summary = "总结海报重排，进度连续推进。",
                changes = listOf(
                        ChangelogItem("总结海报重排", "海报固定卡片宽高与两列排布，标题、指标、时间线和话题按中线对齐。"),
                        ChangelogItem("活跃成员与画像", "活跃成员取前十并标注，群画像展示人均、日均、高峰时段与峰值占比。"),
                        ChangelogItem("图表与对齐", "消息构成改为圆环图例，时段柱图加网格与峰值标注，左右列自动补高。"),
                        ChangelogItem("连续进度条", "总结与接口调用共用分阶段进度条，按已完成段数推进并显示阶段说明。"),
                        ChangelogItem("总结素材与重试", "聊天总结遇到临时失败时可自动重试，已有聊天素材继续参与整理，减少重复操作。"),
                        ChangelogItem("总结条目与要求", "聊天总结以摘要、话题、事项与观点分区展示，减少重复内容，重要信息更容易浏览。")
                )
        ),
        ChangelogEntry(
                version = "1.7.0",
                title = "通用接口统一入口",
                summary = "聊天加号调用自定义接口。",
                changes = listOf(
                        ChangelogItem("接口统一入口", "智能页接口统一管理地址、参数与返回处理，不再按用途拆分入口。"),
                        ChangelogItem("接口配置精简", "参数只保留名称、取值与提交位置，固定值自动加密，模板导出清空取值。"),
                        ChangelogItem("加号面板调用", "聊天加号长按打开智能助手，选接口填参数后可发送文字、图片、语音或文件。"),
                        ChangelogItem("缓存与临时文件", "清除 AI 缓存时同步清理接口媒体与收藏语音转存，并定时淘汰旧文件。"),
                        ChangelogItem("总结速度与要求", "聊天总结支持自定义要求，长记录整理更快，可直接生成简短结果，方便分享与阅读。")
                )
        ),
        ChangelogEntry(
                version = "1.6.0",
                title = "AI 与收款",
                summary = "独立 AI 入口与自动收款。",
                changes = listOf(
                        ChangelogItem("AI 底栏与用量", "集中 AI 配置、开关和用量，增加近七天趋势与输入输出占比。"),
                        ChangelogItem("聊天总结", "聊天总结支持选择时间范围、分段整理内容和生成图文总结，结果更直观。"),
                        ChangelogItem("自动回复", "自动回复支持按好友或群单独设置，可附带上下文和自定义提示词。"),
                        ChangelogItem("红包收款", "支持后台自动领取红包、确认转账收款和筛选名单，收款操作更省心。"),
                        ChangelogItem("消息总结与编辑", "长按单条消息可快速总结，设置类内容改用草稿编辑器编辑，修改更稳妥。"),
                        ChangelogItem("标签与显示名", "统一标签与好友选择界面，补全联系人显示名和功能图标，查找更清晰。")
                )
        ),
        ChangelogEntry(
                version = "1.5.2",
                title = "功能分类",
                summary = "按类别查找功能。",
                changes = listOf(
                        ChangelogItem("分类进入", "功能页按聊天、语音、朋友圈、广告和工具分类展示，查找入口更直接。"),
                        ChangelogItem("移除分组折叠", "功能页保留卡片、开关和单行摘要，移除分组折叠记忆，浏览更简洁。")
                )
        ),
        ChangelogEntry(
                version = "1.5.1",
                title = "界面升级",
                summary = "升级组件，整理功能与图标。",
                changes = listOf(
                        ChangelogItem("升级界面组件", "更新 Miuix 组件版本，补充模糊、玻璃效果和弹窗安全区域，界面更精致。"),
                        ChangelogItem("更新图标", "统一导航栏、功能页和设置页的图标风格，图标语义更清晰且一致。"),
                        ChangelogItem("调整更新日志", "更新日志的版本摘要改为单行显示，点开后可阅读本次完整变化内容。"),
                        ChangelogItem("整理功能列表", "功能分组支持展开与收起，搜索时直接展示匹配功能，查找更方便。")
                )
        ),
        ChangelogEntry(
                version = "1.5.0",
                title = "适配与体验",
                summary = "完善适配、诊断与消息恢复。",
                changes = listOf(
                        ChangelogItem("完善适配与诊断", "支持自动适配、缓存复用和手动重新适配流程，并完善启动诊断信息。"),
                        ChangelogItem("优化 QQ 消息与入口", "改善 QQ 冷启动与连续刷新时的撤回消息恢复效果，聊天记录更可靠。"),
                        ChangelogItem("整理数据管理", "数据管理加入配置导入导出、缓存清理和本地记录清理，管理更完整。"),
                        ChangelogItem("完善设置界面", "设置界面支持功能搜索、主题切换、悬浮底栏、模糊效果与侧滑返回。")
                )
        ),
        ChangelogEntry(
                version = "1.4.0",
                title = "实用工具",
                summary = "新增资料、登录和定位工具。",
                changes = listOf(
                        ChangelogItem("资料查询", "资料页显示并复制原始 ID，提供脱敏实名校验和群成员发言历史入口。"),
                        ChangelogItem("登录与定位", "加入平板模式、自动登录确认和虚拟定位，常用登录与定位操作更便捷。"),
                        ChangelogItem("显示与发送工具", "支持指定骰子猜拳结果、修改本机零钱显示和查看红包金额与领取详情。"),
                        ChangelogItem("扫码与更新控制", "支持将相册扫码伪装为相机扫码来源，并可屏蔽微信的热更新补丁。")
                )
        ),
        ChangelogEntry(
                version = "1.3.0",
                title = "广告处理",
                summary = "扩展小程序、公众号与 QQ 去广告。",
                changes = listOf(
                        ChangelogItem("小程序广告", "隐藏小程序开屏与插屏广告，跳过激励视频并清理页面标准广告位。"),
                        ChangelogItem("公众号广告", "清理公众号文章正文、订阅号消息和推荐列表中的各类标准广告位。"),
                        ChangelogItem("QQ 闪屏广告", "隐藏 QQ 启动闪屏广告，各类广告处理项目均可独立开关启用。")
                )
        ),
        ChangelogEntry(
                version = "1.2.0",
                title = "朋友圈增强",
                summary = "保留动态，增强详情与互动。",
                changes = listOf(
                        ChangelogItem("朋友圈防删除", "开启后在本机保留新删除的朋友圈动态，可随时继续查看已删除内容。"),
                        ChangelogItem("底部详情与去广告", "朋友圈底部显示完整时间和自定义模板，同时隐藏信息流中的广告内容。"),
                        ChangelogItem("伪集赞与伪评论", "为本机动态添加虚构点赞和评论，支持人数、昵称设置及单条清理。")
                )
        ),
        ChangelogEntry(
                version = "1.1.0",
                title = "语音与图片",
                summary = "扩展语音、原图与消息编辑。",
                changes = listOf(
                        ChangelogItem("语音转发保存", "转发聊天与收藏中的语音或保存为 MP3，并可设置语音显示时长。"),
                        ChangelogItem("图片与表情辅助", "支持保存聊天表情图片、自动勾选原图和查看大图时自动请求原图。"),
                        ChangelogItem("消息编辑", "长按修改聊天正文与引用内容，自动保存原文备份并支持随时恢复。"),
                        ChangelogItem("放宽发送限制", "通话中可发送语音和播放视频，并解除单次批量转发的会话数限制。")
                )
        ),
        ChangelogEntry(
                version = "1.0.0",
                title = "基础聊天",
                summary = "加入基础聊天增强与设置。",
                changes = listOf(
                        ChangelogItem("基础消息增强", "支持微信和 QQ 防撤回、消息时间与长按复读，样式可自定义。"),
                        ChangelogItem("聊天隐私设置", "微信可隐藏向对方发送的正在输入状态，让聊天隐私得到更好保护。"),
                        ChangelogItem("模块设置入口", "提供宿主内模块设置页、功能独立开关、启动诊断和加号菜单入口。")
                )
        )
)
