package com.x.ui

import android.media.AudioAttributes
import android.media.MediaPlayer
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import com.x.api.ApiKind
import com.x.api.ApiProfile
import com.x.api.ApiRequest
import com.x.feature.wechat.ApiAudioCodec
import com.x.feature.wechat.ApiMediaResult
import com.x.feature.wechat.ApiMediaRuntime
import com.x.feature.wechat.MediaSave
import com.x.feature.wechat.UiSupport
import com.x.ui.components.*
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private enum class ApiQuickStep { EDIT, GENERATING, CONVERTING, RESULT, SENDING, SENT }

/** 按预览用途采样解码，避免大图整张读入内存。 */
private fun decodePreview(file: File): ImageBitmap? {
    val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
    android.graphics.BitmapFactory.decodeFile(file.absolutePath, bounds)
    var sample = 1
    while (bounds.outWidth / sample > 720 || bounds.outHeight / sample > 720) sample *= 2
    val options = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
    return android.graphics.BitmapFactory.decodeFile(file.absolutePath, options)?.asImageBitmap()
}

/** 加号面板里的接口调用：选接口、填参数、生成并按结果发送或保存。 */
@Composable
internal fun ApiQuickPanel(talker: String, enabled: Boolean,
                           onClose: () -> Unit,
                           initial: Pair<List<ApiProfile>, String>? = null,
                           onLoaded: (Pair<List<ApiProfile>, String>) -> Unit = {}) {
    val context = LocalContext.current
    val dialogs = remember { XUiDialogs() }
    val service = remember { ApiMediaRuntime.current }
    val owner = remember(service) { service?.account().orEmpty() }
    val operation = remember { AiUiOperation() }
    val startRows = initial?.first.orEmpty()
    var profiles by remember { mutableStateOf(startRows) }
    var profileId by remember {
        mutableStateOf(initial?.second?.takeIf { id -> startRows.any { it.id == id && it.enabled } }
                ?: startRows.firstOrNull { it.enabled }?.id.orEmpty())
    }
    var inputs by remember { mutableStateOf(emptyMap<String, String>()) }
    var step by remember { mutableStateOf(ApiQuickStep.EDIT) }
    var loaded by remember { mutableStateOf(initial != null) }
    var media by remember { mutableStateOf<ApiMediaResult?>(null) }
    var audio by remember { mutableStateOf<ApiAudioCodec.Result?>(null) }
    var message by remember { mutableStateOf("") }
    var stage by remember { mutableStateOf("") }
    var fraction by remember { mutableFloatStateOf(0f) }
    var player by remember { mutableStateOf<MediaPlayer?>(null) }
    var playing by remember { mutableStateOf(false) }
    val usable = profiles.filter { it.enabled }
    val profile = usable.firstOrNull { it.id == profileId }
    val busy = operation.busy

    fun stopPreview() {
        player?.let { media -> try { media.release() } catch (_: Exception) {} }
        player = null
        playing = false
    }

    fun reset() {
        stopPreview(); operation.cancel(); audio = null
        service?.release(media); media = null; step = ApiQuickStep.EDIT; message = ""
    }

    fun apply(rows: List<ApiProfile>, selected: String) {
        profiles = rows
        val usableRows = rows.filter { it.enabled }
        profileId = selected.takeIf { id -> usableRows.any { it.id == id } } ?: usableRows.firstOrNull()?.id.orEmpty()
        inputs = emptyMap()
        message = when {
            rows.isEmpty() -> "请先在「智能 → 接口」添加接口"
            usableRows.isEmpty() -> "没有启用的接口，请先在「智能 → 接口」中启用"
            else -> ""
        }
    }

    fun load() {
        if (service == null) { message = "接口通道未就绪"; loaded = true; return }
        operation.start("正在读取接口", { done -> service.profiles(done) }) { response ->
            response.onSuccess { value -> apply(value.first, value.second); onLoaded(value) }
                    .onFailure { message = it.message ?: "接口读取失败" }
            loaded = true
        }
    }

    fun convert(current: ApiMediaResult) {
        val channel = service ?: return
        step = ApiQuickStep.CONVERTING; stage = "正在解码音频"; fraction = 0.25f; message = ""
        operation.start("正在转换", { done -> channel.convert(owner, current, { value ->
            if (step == ApiQuickStep.CONVERTING) { stage = value.text; value.fraction?.let { fraction = it } }
        }, done) }) { response ->
            response.onSuccess { audio = it; step = ApiQuickStep.RESULT }
                    .onFailure { message = it.message ?: "音频转换失败"; step = ApiQuickStep.RESULT }
        }
    }

    fun generate() {
        val selected = profile ?: return
        val channel = service ?: run { message = "接口通道未就绪"; return }
        runCatching { ApiRequest.build(selected, inputs) }.exceptionOrNull()?.let {
            message = it.message ?: "请检查请求参数"; return
        }
        step = ApiQuickStep.GENERATING; stage = "正在连接接口"; fraction = 0.02f; message = ""
        operation.start("正在请求接口", { done -> channel.download(owner, selected, inputs, { value ->
            if (step == ApiQuickStep.GENERATING) { stage = value.text; value.fraction?.let { fraction = it } }
        }, done) }) { response ->
            response.onSuccess { value ->
                media = value
                if (value.media.kind == ApiKind.AUDIO) convert(value) else step = ApiQuickStep.RESULT
            }.onFailure { message = it.message ?: "接口请求失败"; step = ApiQuickStep.EDIT }
        }
    }

    fun preview() {
        if (playing) { stopPreview(); return }
        val file = audio?.preview ?: return
        stopPreview()
        val next = MediaPlayer()
        player = next
        try {
            next.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            next.setDataSource(file.absolutePath)
            next.setOnPreparedListener { if (player === it) { it.start(); playing = true } }
            next.setOnCompletionListener { if (player === it) stopPreview() }
            next.setOnErrorListener { _, _, _ -> stopPreview(); message = "试听失败，可重试或直接发送"; true }
            next.prepareAsync()
        } catch (_: Exception) { stopPreview(); message = "试听失败" }
    }

    fun submitResult() {
        val current = media ?: return
        if (talker.isBlank()) { message = "原会话不可用，无法发送"; return }
        val channel = service ?: run { message = "接口通道未就绪"; return }
        val kind = current.media.kind
        val count = current.media.allFiles().size
        stopPreview(); step = ApiQuickStep.SENDING; message = ""
        operation.start("正在提交", { done ->
            channel.sendResult(owner, talker, current, if (kind == ApiKind.AUDIO) audio else null, done)
        }) { response ->
            response.onSuccess {
                step = ApiQuickStep.SENT
                message = when (kind) {
                    ApiKind.IMAGE -> if (count > 1) "已交给微信发送 $count 张图片，请在原会话核对" else "已交给微信发送图片，请在原会话核对"
                    ApiKind.VIDEO -> "已交给微信发送视频，请在原会话核对"
                    ApiKind.CARD -> "已交给微信发送卡片，请在原会话核对"
                    else -> "已提交给微信，请在原会话核对发送状态"
                }
            }.onFailure {
                step = ApiQuickStep.RESULT
                message = it.message ?: "未提交，可重试发送"
            }
        }
    }

    fun saveFile() {
        val current = media?.media ?: return
        if (busy) return
        operation.start("正在保存文件", { done ->
            AiUiWork.run(block = {
                val bytes = current.file.readBytes()
                MediaSave.save(context, "接口", bytes, MediaSave.extOf(bytes))
            }, callback = done)
        }) { response ->
            val saved = response.getOrNull()
            if (saved != null) { step = ApiQuickStep.SENT; message = "已保存到 ${saved.absolutePath}" }
            else message = response.exceptionOrNull()?.message ?: "保存失败，可重试"
        }
    }

    fun copyResult() {
        val current = media?.media?.text.orEmpty()
        if (current.isBlank()) { message = "没有可复制的文本"; return }
        message = if (UiSupport.copy(context, "接口结果", current)) "已复制" else "复制失败"
    }

    LaunchedEffect(Unit) { if (!loaded) load() }
    DisposableEffect(Unit) { onDispose { operation.cancel(); stopPreview(); service?.release(media) } }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        when (step) {
            ApiQuickStep.EDIT -> if (!loaded) {
                AiSupportingText(operation.label.ifBlank { "正在读取接口" }, Modifier.padding(horizontal = 16.dp))
            } else profile?.let { selected ->
                XArrowRow("接口", value = selected.name, icon = XIcons.Link, enabled = enabled && !busy) {
                    dialogs.choose("选择接口", usable.map { XChoiceOverlay.Choice(it.id, it.name, it.method.title) }, profileId) { id ->
                        if (id != profileId) { reset(); profileId = id; inputs = emptyMap() }
                    }
                }
                ApiInvocationFields(selected, inputs, dialogs, enabled && !busy) { id, value -> inputs = inputs + (id to value) }
            }
            ApiQuickStep.GENERATING, ApiQuickStep.CONVERTING -> XProgressCard(stage,
                    description = if (step == ApiQuickStep.GENERATING) "请求已按接口配置发出，返回内容会自动识别。"
                    else "音频将在本机转换为微信语音格式。", progress = fraction)
            ApiQuickStep.RESULT, ApiQuickStep.SENDING, ApiQuickStep.SENT -> {
                val shown = media?.media
                XTextRow(when (shown?.kind) {
                    ApiKind.AUDIO -> "语音已生成"
                    ApiKind.IMAGE -> "图片已获取"
                    ApiKind.VIDEO -> "视频已获取"
                    ApiKind.CARD -> "音乐卡片已获取"
                    ApiKind.FILE -> "文件已获取"
                    else -> "文字已获取"
                }, when (shown?.kind) {
                    ApiKind.AUDIO -> audio?.let { "${"%.1f".format(it.duration / 1000.0)} 秒 · 将发送至原会话" } ?: "音频转换未完成"
                    ApiKind.IMAGE -> {
                        val count = shown.allFiles().size
                        val size = shown.allFiles().sumOf { it.length() } / 1024
                        if (count > 1) "$count 张 · ${size} KB · 将发送至原会话" else "${size} KB · 将发送至原会话"
                    }
                    ApiKind.VIDEO -> "${shown.file.length() / 1024} KB · 将发送至原会话"
                    ApiKind.CARD -> listOfNotNull(shown.card?.title, shown.card?.singer?.takeIf { it.isNotBlank() })
                            .joinToString(" · ").ifBlank { "将发送至原会话" }
                    ApiKind.FILE -> "${shown.file.length() / 1024} KB · 保存后可自行使用"
                    else -> "可发送至原会话或复制"
                }, icon = when (shown?.kind) {
                    ApiKind.AUDIO, ApiKind.CARD -> XIcons.Audio
                    ApiKind.IMAGE -> XIcons.Image
                    ApiKind.VIDEO -> XIcons.Video
                    ApiKind.FILE -> XIcons.Document
                    else -> XIcons.Notes
                })
                if (shown?.kind == ApiKind.TEXT && !shown.text.isNullOrBlank()) {
                    SelectionContainer {
                        Text(shown.text, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                                style = MiuixTheme.textStyles.body2, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                    }
                }
                if (shown?.kind == ApiKind.IMAGE) {
                    val previews by produceState(emptyList<ImageBitmap>(), shown) {
                        value = withContext(Dispatchers.IO) {
                            shown.allFiles().take(4).mapNotNull { file ->
                                runCatching { decodePreview(file) }.getOrNull()
                            }
                        }
                    }
                    if (previews.isNotEmpty()) Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        previews.chunked(2).forEach { row ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                row.forEach { bitmap ->
                                    Image(bitmap = bitmap, contentDescription = "接口返回的图片", contentScale = ContentScale.Fit,
                                            modifier = Modifier.weight(1f).heightIn(max = 160.dp))
                                }
                                if (row.size == 1) Spacer(Modifier.weight(1f))
                            }
                        }
                        val total = shown.allFiles().size
                        if (total > 4) AiSupportingText("另有 ${total - 4} 张图片")
                    }
                }
            }
        }
        if (message.isNotBlank()) AiSupportingText(message, Modifier.padding(horizontal = 16.dp))
        when (step) {
            ApiQuickStep.EDIT -> XDialogActions("生成", onPrimary = ::generate, onClose = onClose, closeText = "返回",
                    enabled = enabled && !busy && profile != null)
            ApiQuickStep.GENERATING, ApiQuickStep.CONVERTING -> XDialogSingleAction("取消", onClick = {
                operation.cancel(); step = ApiQuickStep.EDIT; message = "已取消"
            })
            ApiQuickStep.SENDING -> XDialogSingleAction("正在提交", enabled = false, onClick = {})
            ApiQuickStep.SENT -> XDialogSingleAction("完成", onClick = onClose)
            ApiQuickStep.RESULT -> when (media?.media?.kind) {
                ApiKind.TEXT -> XDialogActions("发送", onPrimary = ::submitResult, onClose = { step = ApiQuickStep.EDIT },
                        closeText = "返回", secondaryText = "复制", onSecondary = ::copyResult)
                ApiKind.IMAGE -> XDialogActions("发送图片", onPrimary = ::submitResult, onClose = { step = ApiQuickStep.EDIT }, closeText = "返回")
                ApiKind.VIDEO -> XDialogActions("发送视频", onPrimary = ::submitResult, onClose = { step = ApiQuickStep.EDIT }, closeText = "返回")
                ApiKind.CARD -> XDialogActions("发送卡片", onPrimary = ::submitResult, onClose = { step = ApiQuickStep.EDIT }, closeText = "返回")
                ApiKind.FILE -> XDialogActions("保存文件", onPrimary = ::saveFile, onClose = { step = ApiQuickStep.EDIT }, closeText = "返回")
                else -> XDialogActions("发送语音", onPrimary = ::submitResult, onClose = { step = ApiQuickStep.EDIT }, closeText = "返回",
                        secondaryText = if (playing) "停止试听" else "试听", onSecondary = ::preview, enabled = audio != null)
            }
        }
    }
    dialogs.Render()
}
