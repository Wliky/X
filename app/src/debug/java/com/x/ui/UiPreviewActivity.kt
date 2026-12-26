package com.x.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.luminance
import com.x.ai.*
import com.x.diagnostics.HealthState
import com.x.ui.components.XTopBar
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** Debug中的真实组件示例页面。 */
class UiPreviewActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val initial = intent.getStringExtra("screen") ?: "features"
        if (initial == "finish") { finish(); return }
        val mode = if (intent.getBooleanExtra("dark", false)) ThemeMode.DARK else ThemeMode.LIGHT
        setContent {
            XTheme(mode) {
                var screen by remember { mutableStateOf(initial) }
                val scroll = MiuixScrollBehavior()
                val features = remember { previewFeatures() }
                val dialogs = remember { XUiDialogs() }
                if (initial == "image-probe") {
                    val colors = MiuixTheme.colorScheme
                    val palette = AiReportColors(colors.surface.toArgb(), colors.surfaceContainer.toArgb(), colors.onSurface.toArgb(),
                            colors.onSurfaceVariantSummary.toArgb(), colors.primary.toArgb())
                    val probeId = intent.getStringExtra("probeId").orEmpty()
                    if ((colors.surface.luminance() < .5f) == (mode == ThemeMode.DARK)) DisposableEffect(palette, probeId) {
                        val call = AiCall()
                        val job = AiUiWork.run(call, block = {
                            listOf("short", "overflow", "long", "long-name").map { scenario ->
                                val body = when (scenario) {
                                    "short" -> "本次讨论围绕川西环线路线安排展开，最终确定自驾两天、稻城亚丁住一晚，人均预算 2200 元。\n\n" +
                                            "【核心摘要】\n" +
                                            "路线定为两天自驾：成都—新都桥—稻城，稻城住一晚。\n" +
                                            "住宿落在县城 260 元/晚，含早餐，比景区门口省 200 元。\n" +
                                            "不自驾改包车会多花 800 元，最终按自驾执行。\n" +
                                            "费用人均 2200 元，出发前统一收，回来多退少补。\n\n" +
                                            "【主要话题】\n" +
                                            "路线规划与节奏 约 68 条消息\n住宿比价 约 52 条消息\n包车与自驾 约 36 条消息\n" +
                                            "装备与高反 约 28 条消息\n费用分摊 约 21 条消息\n\n" +
                                            "【重要事项】\n" +
                                            "已达成的共识：自驾两天、稻城住一晚，人均 2200 元均已确认。\n" +
                                            "待办与后续：周四前订好住宿，出发前一天加油并检查轮胎。\n" +
                                            "分歧与待确认：是否加一天新都桥还没统一，赞成与反对接近。\n\n" +
                                            "【精彩观点】\n" +
                                            "住宿我查了三家，县城那家 260 一晚还含早，比景区门口划算不少。（小林）\n" +
                                            "高反药我上次就吃过亏，这次一定提前两天吃。（阿宁）\n" +
                                            "新都桥那段路晚上没有路灯，尽量别赶夜路。（陈同学）"
                                    "overflow" -> "【约定与后续】\n" + (1..47).joinToString("\n") { "事项 $it：备好饮用水，留意天气，出发前确认。😀" }
                                    "long-name" -> "【完整长段落】\n" + "这是一段完整保留人物、金额、时间与地点的虚构说明😀。".repeat(140)
                                    else -> "【主要话题】\n周末计划去郊外散步，集合时间已确认。\n\n【时间线】\n10:00 小林建议周六出发。\n10:12 大家确认上午九点集合。\n\n【约定与后续】\n" +
                                            (1..80).joinToString("\n") { "事项 $it：备好饮用水，留意天气；具体路线出发前确认。😀" }
                                }
                                val title = if (scenario == "long-name") "带有很长群名称和完整中文表情的示例群聊😀".repeat(5) else "周末出行 · 虚构示例"
                                val report = AiSummaryReport(title, AiTimeRange.recent(24), body, previewSummaryStats())
                                scenario to AiReportImage.generate(this@UiPreviewActivity, report.document(), palette, call::check)
                            }
                        }) { response ->
                            val record = org.json.JSONObject().put("fictional", true).put("probeId", probeId)
                                    .put("dark", mode == ThemeMode.DARK)
                            response.onSuccess { images ->
                                record.put("complete", true).put("images", org.json.JSONArray().apply {
                                    val directory = getExternalFilesDir("probe")?.apply { mkdirs() }
                                    images.forEach { (scenario, image) ->
                                        val target = directory?.let { image.file.copyTo(java.io.File(it, "$scenario.png"), overwrite = true) }
                                        put(org.json.JSONObject().put("case", scenario)
                                                .put("file", target?.absolutePath ?: image.file.absolutePath)
                                                .put("width", image.width).put("height", image.height)
                                                .put("columnHeights", org.json.JSONArray(image.columnHeights))
                                                .put("pixelBudget", image.pixelBudget))
                                    }
                                })
                            }.onFailure { record.put("complete", false).put("error", it.toString()) }
                            java.io.File(filesDir, "ui-image-probe.json").writeText(record.toString())
                            android.util.Log.i("X-ReportProbe", "complete:$probeId")
                        }
                        onDispose { job.cancel() }
                    }
                }
                Scaffold(topBar = { XTopBar(when (screen) { "features" -> "功能"; "api-service" -> "编辑接口"; "api" -> "接口"; else -> "智能" }, scroll) }) { padding ->
                    when (screen) {
                        "api" -> ApiConfigScreen(scroll, padding.calculateTopPadding(), padding.calculateBottomPadding(),
                                onOpenService = { screen = "api-service" })
                        "api-service" -> ApiServiceScreen(null, scroll, padding.calculateTopPadding(), padding.calculateBottomPadding()) { screen = "api" }
                        "config" -> AiConfigScreen(scroll, padding.calculateTopPadding(), padding.calculateBottomPadding(),
                                onOpenService = { screen = "service" }) { screen = "ai" }
                        "service" -> AiServiceScreen(null, scroll, padding.calculateTopPadding(), padding.calculateBottomPadding()) { screen = "config" }
                        "ai" -> AiHomeScreen(features, scroll,
                                padding.calculateTopPadding(), padding.calculateBottomPadding(),
                                onOpen = { feature -> screen = when (feature.id) { "ai_auto_reply" -> "reply"; else -> "summary" } },
                                onOpenSettings = { screen = "config" }, onToggle = { _, _ -> }, onOpenApi = { screen = "api" })
                        "reply", "summary" -> {
                            val id = when (screen) { "reply" -> "ai_auto_reply"; else -> "ai_chat_summary" }
                            AiFeatureScreen(features.first { it.id == id }, scroll, padding.calculateTopPadding(), padding.calculateBottomPadding(), {}, { screen = "ai" })
                        }
                        else -> FeaturesScreen(features, scroll, padding.calculateTopPadding(), padding.calculateBottomPadding(),
                                searching = false, query = "", onQueryChange = {}, category = "", onCategoryChange = {}, onLeaveSearch = {},
                                onOpen = { }, onToggle = { _, _ -> })
                    }
                }
                if (initial in listOf("picker", "multiple")) {
                    var show by remember { mutableStateOf(true) }
                    val choices = remember { (1..25).map {
                        val group = initial == "multiple" && it % 2 == 0
                        XChoiceOverlay.Choice(if (group) "example_$it@chatroom" else "wxid_example_$it",
                                if (initial == "picker") "模型 $it" else if (group) "示例群聊 $it" else "示例好友 $it",
                                group = if (initial == "picker") "" else if (group) "群聊" else "好友")
                    } }
                    XSelectionDialog(show, if (initial == "picker") "选择模型" else "回复对象", choices, setOf("wxid_example_2"),
                            multiple = initial == "multiple", onSelect = {}, onDismiss = { show = false }, onDismissFinished = { finish() })
                }
                if (initial in listOf("chat", "range", "result", "empty", "progress")) {
                    var show by remember { mutableStateOf(true) }
                    AiConversationDialog(show, if (initial == "chat") null else if (initial in listOf("range", "empty", "progress")) AiTask.SUMMARY else AiTask.READ,
                            "示例会话", true, true, false, false,
                            observe = { it(null); AiCancellation {} },
                            generate = { _, _, _, progress, _, callback ->
                                if (initial == "progress") progress("正在生成总结，等待模型返回")
                                else callback(if (initial == "empty") Result.failure(IllegalArgumentException("所选时间内没有可读取的文字消息"))
                                        else Result.success(AiSummaryResult("【主要话题】\n周末出行，讨论了地点和集合时间。\n\n【约定与后续】\n周六上午九点在地铁口集合，具体路线待确认。",
                                                if (initial == "range") previewSummaryStats() else null)))
                                AiCancellation {}
                            },
                            send = { _, callback -> callback(Result.success(true)); AiCancellation {} },
                            toggleReply = { value, callback -> callback(Result.success(value)); AiCancellation {} },
                            onDismiss = { show = false }, onDismissFinished = { finish() })
                }
                if (initial.startsWith("connection-")) {
                    var show by remember { mutableStateOf(true) }
                    val request = remember { AiConnectionRequest(if (initial == "connection-models") AiConnectionKind.MODELS else AiConnectionKind.TEST,
                            AiOptions("https://example.invalid", "preview", "示例模型")) }
                    AiConnectionDialog(show, request, onSelect = {}, onDismiss = { show = false }, onDismissFinished = { finish() }, persist = false,
                            execute = { call, _ ->
                                when (initial) {
                                    "connection-progress" -> {
                                        val wait = java.util.concurrent.CountDownLatch(1)
                                        while (!wait.await(100, java.util.concurrent.TimeUnit.MILLISECONDS)) call.check()
                                        emptyList()
                                    }
                                    "connection-error" -> error("接口拒绝访问（403），请检查模型权限与服务要求的 User-Agent")
                                    "connection-models" -> (1..25).map { "示例模型 $it" }
                                    else -> emptyList()
                                }
                            })
                }
                if (initial == "editor") {
                    LaunchedEffect(Unit) { dialogs.edit("回复要求", "", AiText.DEFAULT_REPLY_PROMPT, multiline = true) {} }
                    dialogs.Render()
                }
            }
        }
    }
}

/** 按权重铺开再确定性打散，让示例的成员、类型和时段都有明显层次。 */
private fun <T> previewSlots(values: List<T>, weights: List<Int>, count: Int): List<T> {
    val out = ArrayList<T>(count)
    var index = 0
    while (out.size < count) {
        val weight = weights[index % weights.size]
        repeat(weight) { if (out.size < count) out.add(values[index % values.size]) }
        index++
    }
    for (i in out.indices) {
        val j = (i * 37 + 11) % out.size
        val swap = out[i]; out[i] = out[j]; out[j] = swap
    }
    return out
}

private fun previewSummaryStats(): AiSummaryStats {
    val collector = AiSummaryCollector("self", "example@chatroom", { id, _ ->
        val names = listOf("我", "小林", "阿宁", "陈同学", "周老师", "小周", "老王", "阿杰", "小鹿", "大熊")
        names[id.removePrefix("member").toInt()]
    })
    val start = AiTimeRange.recent(24).start.let { it - it % 3_600_000L }
    val senders = previewSlots(listOf("member0", "member1", "member2", "member3", "member4",
            "member5", "member6", "member7", "member8", "member9"),
            listOf(40, 22, 16, 12, 10, 8, 7, 6, 5, 2), 128)
    val bodies = previewSlots(listOf(
            1 to "路线我看过了，走雅安那边更稳",
            1 to "住宿我查了三家，县城那家 260 一晚还含早",
            1 to "高反药提前两天吃，别临时抱佛脚",
            1 to "明天九点出发可以吗",
            47 to "<emoji/>",
            3 to "<img/>",
            34 to "<voicemsg/>",
            43 to "<videomsg/>",
            49 to "<appmsg><type>6</type><title>行程文件</title></appmsg>",
            49 to "<appmsg><type>5</type><title>路线链接</title><url>https://example.invalid</url></appmsg>",
            49 to "<appmsg><type>2001</type><title>拼车红包</title></appmsg>",
            50 to "<voipmsg/>"),
            listOf(12, 8, 6, 5, 12, 10, 6, 4, 3, 3, 2, 1), 128)
    val hourWeights = intArrayOf(0, 0, 0, 0, 0, 1, 2, 3, 4, 6, 8, 9, 7, 4, 5, 6, 7, 9, 12, 14, 11, 7, 4, 2)
    val hours = ArrayList<Int>(128)
    var cursor = 0
    while (hours.size < 128) {
        repeat(hourWeights[cursor % 24]) { if (hours.size < 128) hours.add(cursor % 24) }
        cursor++
    }
    hours.sort()
    hours.forEachIndexed { index, hour ->
        val (type, body) = bodies[index]
        val at = start + hour * 3_600_000L + (index * 17 % 60) * 60_000L
        collector.add(AiMessage(index.toLong() + 1, at, false, "${senders[index]}:\n$body", type))
    }
    return collector.snapshot()
}

private fun previewFeatures(): List<FeatureUi> {
    val rows = listOf(
            Triple("anti_revoke", "消息防撤回", FeatureGroup.CHAT),
            Triple("message_time", "消息时间", FeatureGroup.CHAT),
            Triple("voice_forward", "语音转发", FeatureGroup.CHAT),
            Triple("sns_detail", "底部详情", FeatureGroup.MOMENTS),
            Triple("ads", "朋友圈广告", FeatureGroup.ADS),
            Triple("tools", "实用工具", FeatureGroup.OTHER),
            Triple("ai_chat_summary", "聊天总结", FeatureGroup.AI),
            Triple("ai_auto_reply", "自动回复", FeatureGroup.AI),
            Triple("api_message", "接口", FeatureGroup.AI)
    )
    return rows.map { (id, title, group) -> FeatureUi(id, title, when (id) {
        "ai_chat_summary" -> "按时间整理聊天要点"
        "ai_auto_reply" -> "好友私聊与群内 @我"
        else -> "设置功能与使用方式"
    }, true, true, "已开启", HealthState.READY, emptyList(), group = group,
            kind = if (group == FeatureGroup.AI) FeatureKind.AI else FeatureKind.GENERIC) }
}
