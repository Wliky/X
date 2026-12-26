package com.x.api

import com.x.ai.AiCancellation
import com.x.ai.AiUserAgent
import kotlinx.serialization.json.*
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.Base64
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** 接口返回内容分类，调用方按分类提供对应动作。 */
internal enum class ApiKind { AUDIO, IMAGE, VIDEO, FILE, TEXT, CARD }

/** 接口返回的音乐卡片，只有播放地址是必填的。 */
internal class ApiCard(
        val title: String, val singer: String, val playUrl: String,
        val pageUrl: String = "", val coverUrl: String = "", val lyric: String = "",
        val durationMs: Long = 0L
)

/** 一次接口请求得到的文件、分类与响应类型；图片可能有多张。 */
internal class ApiMedia(val file: File, val kind: ApiKind, val text: String = "", val card: ApiCard? = null,
                       val files: List<File> = emptyList()) {
    /** 全部结果文件：图片多张时返回全部，其余返回单个。 */
    fun allFiles(): List<File> = if (files.isNotEmpty()) files else listOf(file)
}

/** 接口调用的阶段文案与可测进度，分数为空表示这一阶段无法算出比例。 */
internal class ApiStage(val text: String, val fraction: Float? = null)

/** 可取消的通用 HTTP 请求，返回接口生成的任意媒体或文本。 */
internal class ApiCall : AiCancellation {
    private val stopped = AtomicBoolean()
    private val connections = ConcurrentHashMap.newKeySet<HttpURLConnection>()
    /** 接口把地址重定向到音频时记录目标地址，交给卡片播放，不再下载音频本体。 */
    private var redirected = ""
    override fun cancel() {
        stopped.set(true)
        connections.toList().forEach { connection -> try { connection.disconnect() } catch (_: Exception) { } }
    }
    fun check() { if (stopped.get() || Thread.currentThread().isInterrupted) throw CancellationException() }

    /** 请求接口并解析出文件或文本，按响应内容分类，不预设接口用途。 */
    fun result(profile: ApiProfile, inputs: Map<String, String>, directory: File,
               progress: (ApiStage) -> Unit = {}): ApiMedia {
        val request = ApiRequest.build(profile, inputs)
        check()
        redirected = ""
        require(directory.mkdirs() || directory.isDirectory) { "缓存目录无法创建" }
        val received = File(directory, "response.bin")
        try {
            progress(ApiStage(if (request.body == null) "正在连接接口" else "正在发送请求", 0.02f))
            val mime = transfer(request.url, request.headers, request.body, request.contentType, received) { read, total ->
                progress(transferStage("正在接收返回内容", read, total, 0.05f, 0.52f))
            }
            check()
            progress(ApiStage("正在识别返回内容", 0.55f))
            if (redirected.isNotEmpty()) {
                return ApiMedia(received, ApiKind.CARD, card = ApiCard(profile.name, "", redirected))
            }
            val media = binaryKind(received, mime)?.let { progress(ApiStage("正在保存结果", 0.96f)); ApiMedia(received, it) }
                    ?: resolve(profile, request, received, directory, progress)
            limitVideo(profile, media)
            return media
        } catch (error: Exception) {
            received.delete()
            check()
            if (error is CancellationException) throw error
            if (error is java.net.SocketTimeoutException) error("接口响应超时，请稍后重试")
            if (error is IllegalArgumentException || error is IllegalStateException) throw IllegalStateException(safe(error.message.orEmpty(), profile), error)
            throw IllegalStateException("接口请求失败（${error.javaClass.simpleName}）")
        }
    }

    /** 按接口设置校验视频时长；超限直接拒绝，避免把过长的视频发进会话。 */
    private fun limitVideo(profile: ApiProfile, media: ApiMedia): ApiMedia {
        if (media.kind != ApiKind.VIDEO || profile.maxVideoSeconds <= 0) return media
        val seconds = videoSeconds(media.file)
        require(seconds <= profile.maxVideoSeconds) { "视频 ${seconds} 秒，超过接口允许的 ${profile.maxVideoSeconds} 秒" }
        return media
    }

    /** 读取视频时长，单位秒；读不到按 0 处理，不因此拦下请求。 */
    private fun videoSeconds(file: File): Long {
        val retriever = android.media.MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            (retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) / 1000
        } catch (_: Throwable) {
            0L
        } finally {
            runCatching { retriever.release() }
        }
    }

    /** 把接口返回的 JSON、文本或链接解析为文件或文本结果。 */
    private fun resolve(profile: ApiProfile, request: ApiRequest, received: File, directory: File, progress: (ApiStage) -> Unit): ApiMedia {
        require(received.length() <= MAX_JSON) { "接口响应过大" }
        val response = received.readText(Charsets.UTF_8).trim()
        val structured = response.startsWith("{") || response.startsWith("[")
        val root = if (structured) runCatching { Json.parseToJsonElement(response) }.getOrNull() else null
        failure(root)?.let { throw IllegalStateException(it) }
        require(root !is JsonArray || root.isNotEmpty()) { "接口没有返回任何结果，请换一个关键词或检查接口参数" }
        autoCard(root)?.takeIf { it.title.isNotEmpty() }?.let { hint ->
            return ApiMedia(received, ApiKind.CARD, text = response, card = ApiCard(
                    hint.title.ifBlank { profile.name }, hint.singer, hint.playUrl, hint.pageUrl,
                    hint.coverUrl, hint.lyric, hint.durationMs))
        }
        val value = if (response.startsWith("https://") || response.startsWith("http://")) response
        else {
            val paths = listOf("url", "audio_url", "data.url", "data.audio_url", "data.audio", "data", "audio",
                    "image_url", "img", "data.image_url", "data.image", "video_url", "video", "data.video_url",
                    "data.video", "play_url", "data.play_url",
                    "b64_json", "data.b64_json", "data.0.b64_json", "data.0.url")
            paths.firstNotNullOfOrNull { path -> (root?.let { ApiJson.get(it, path) } as? JsonPrimitive)?.contentOrNull?.takeIf {
                it.isNotBlank() && it.length <= MAX_RESULT_TEXT
            } } ?: run {
                val images = autoImages(root)
                if (images.isNotEmpty()) {
                    return downloadImages(images, request, received, directory, progress)
                }
                val audio = autoMedia(root)
                val hint = autoCard(root)
                if (audio != null && audio.second == ApiKind.AUDIO) {
                    return ApiMedia(received, ApiKind.CARD, text = response, card = ApiCard(
                            hint?.title.orEmpty().ifEmpty { profile.name }, hint?.singer.orEmpty(), audio.first,
                            pageUrl = hint?.pageUrl.orEmpty(), coverUrl = hint?.coverUrl.orEmpty(),
                            lyric = hint?.lyric.orEmpty(), durationMs = hint?.durationMs ?: 0L))
                }
                if (hint != null && hint.pageUrl.isNotEmpty()) {
                    return ApiMedia(received, ApiKind.CARD, text = response, card = ApiCard(
                            hint.title, hint.singer, "", hint.pageUrl, hint.coverUrl, hint.lyric, hint.durationMs))
                }
                audio?.first
            } ?: run {
                require(response.isNotBlank() && response.length <= MAX_RESULT_TEXT) { "接口未返回可用的结果" }
                val masked = maskSecrets(profile, response)
                val textFile = File(directory, "result.txt")
                progress(ApiStage("正在保存返回文字", 0.9f))
                textFile.writeText(masked, Charsets.UTF_8)
                return ApiMedia(textFile, ApiKind.TEXT, masked, card = autoCard(root))
            }
        }
        val target = File(directory, "result.bin")
        if (!value.startsWith("http://") && !value.startsWith("https://")) {
            progress(ApiStage("正在还原返回数据", 0.58f))
            val encoded = if (value.startsWith("data:")) value.substringAfter(',', "") else value
            val bytes = runCatching { Base64.getDecoder().decode(encoded.filterNot(Char::isWhitespace)) }.getOrNull()
            val explicit = value.startsWith("data:") || listOf("b64_json", "data.b64_json", "data.0.b64_json").any {
                (root?.let { node -> ApiJson.get(node, it) } as? JsonPrimitive)?.contentOrNull == value
            }
            if (bytes == null) {
                require(!explicit) { "接口返回的 Base64 无效" }
                return textResult(profile, response, directory)
            }
            require(bytes.isNotEmpty() && bytes.size <= MAX_FILE) { "结果为空或超过大小限制" }
            check(); target.writeBytes(bytes)
            if (!explicit && binaryKind(target, "") !in setOf(ApiKind.IMAGE, ApiKind.AUDIO, ApiKind.VIDEO)) {
                target.delete()
                return textResult(profile, response, directory)
            }
            received.delete()
            return ApiMedia(target, fileKind(target))
        }
        val url = value.trim()
        ApiRequest.address(url)
        progress(ApiStage("正在连接结果地址", 0.58f))
        val headers = if (origin(request.url) == origin(url)) request.headers.filterNot { it.first.equals("Content-Type", true) } else emptyList()
        val mime = transfer(url, headers, null, null, target) { read, total ->
            progress(transferStage("正在下载结果", read, total, 0.6f, 0.94f))
        }
        check()
        require(target.length() > 0) { "接口返回的结果为空" }
        received.delete()
        progress(ApiStage("正在保存结果", 0.96f))
        return ApiMedia(target, binaryKind(target, mime) ?: ApiKind.FILE)
    }

    /** 从响应里识别图片地址列表：支持 images 等数组与单张 cover/图片字段，保持出现顺序去重。 */
    private fun autoImages(root: JsonElement?): List<String> {
        root ?: return emptyList()
        val arrays = ArrayList<String>()
        val singles = ArrayList<String>()
        val imageKeys = setOf("images", "image_list", "imagelist", "image_urls", "imageurls", "pics", "pictures",
                "photos", "pic_list", "img_list", "image_url", "image", "img", "pic", "picture")
        val coverKeys = setOf("cover", "cover_url", "coverurl")
        fun isHttp(value: String): Boolean =
                (value.startsWith("http://") || value.startsWith("https://")) && value.length <= 2048 &&
                        runCatching { ApiRequest.address(value) }.isSuccess
        fun urlOf(node: JsonElement): String? = when (node) {
            is JsonPrimitive -> if (node.isString) node.content.trim().takeIf(::isHttp) else null
            is JsonObject -> listOf("url", "src", "image_url", "img", "pic", "cover").firstNotNullOfOrNull { key ->
                (node[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(::isHttp)
            }
            else -> null
        }
        fun visitArrays(node: JsonElement, depth: Int) {
            if (depth > 6) return
            when (node) {
                is JsonObject -> node.forEach { (key, child) ->
                    val name = key.lowercase()
                    if (child is JsonArray && name in imageKeys) {
                        child.forEach { item -> urlOf(item)?.let(arrays::add) }
                    }
                    visitArrays(child, depth + 1)
                }
                is JsonArray -> node.forEach { visitArrays(it, depth + 1) }
                else -> Unit
            }
        }
        fun visitSingles(node: JsonElement, depth: Int) {
            if (depth > 6) return
            when (node) {
                is JsonObject -> node.forEach { (key, child) ->
                    val name = key.lowercase()
                    if (child is JsonPrimitive && child.isString && (name in imageKeys || name in coverKeys)) {
                        child.content.trim().takeIf(::isHttp)?.let { singles.add(it) }
                    }
                    visitSingles(child, depth + 1)
                }
                is JsonArray -> node.forEach { visitSingles(it, depth + 1) }
                else -> Unit
            }
        }
        visitArrays(root, 0)
        val fromArrays = arrays.distinct().take(MAX_IMAGES)
        if (fromArrays.isNotEmpty()) return fromArrays
        visitSingles(root, 0)
        return singles.distinct().take(MAX_IMAGES)
    }

    /** 下载返回的全部图片到结果目录，任一张失败则整体失败。 */
    private fun downloadImages(urls: List<String>, request: ApiRequest, received: File, directory: File,
                               progress: (ApiStage) -> Unit): ApiMedia {
        val headers = { url: String ->
            if (origin(request.url) == origin(url)) request.headers.filterNot { it.first.equals("Content-Type", true) } else emptyList()
        }
        val files = ArrayList<File>(urls.size)
        val total = urls.size
        for ((index, url) in urls.withIndex()) {
            check()
            val target = File(directory, "image_${index + 1}.bin")
            progress(ApiStage("正在下载第 ${index + 1}/$total 张图片", 0.58f + 0.36f * index / total))
            val mime = transfer(url, headers(url), null, null, target) { read, length ->
                val part = if (length > 0) (read.toFloat() / length).coerceIn(0f, 1f) else 0f
                progress(transferStage("正在下载第 ${index + 1}/$total 张图片", read, length, 0.58f + 0.36f * index / total,
                        0.58f + 0.36f * (index + part) / total))
            }
            check()
            if (target.length() <= 0 || binaryKind(target, mime) != ApiKind.IMAGE) {
                target.delete()
                error("第 ${index + 1} 张图片无法识别")
            }
            files.add(target)
        }
        received.delete()
        progress(ApiStage("正在保存结果", 0.96f))
        return ApiMedia(files.first(), ApiKind.IMAGE, files = files)
    }

    /** 没命中常用字段时，按地址特征从响应任意字段里找一个音视频地址。 */
    private fun autoMedia(root: JsonElement?): Pair<String, ApiKind>? {
        root ?: return null
        val found = ArrayList<Pair<String, ApiKind>>()
        fun visit(node: JsonElement, depth: Int) {
            if (depth > 24 || found.size >= 64) return
            when (node) {
                is JsonObject -> node.values.forEach { visit(it, depth + 1) }
                is JsonArray -> node.forEach { visit(it, depth + 1) }
                is JsonPrimitive -> if (node.isString) mediaUrl(node.content)?.let(found::add)
                else -> Unit
            }
        }
        visit(root, 0)
        return found.firstOrNull { it.second == ApiKind.VIDEO } ?: found.firstOrNull()
    }

    /** 只认同时带歌曲名与歌手的对象，避免把专辑名、歌单名当成歌名。 */
    private fun autoCard(root: JsonElement?): ApiCard? {
        root ?: return null
        val titleKeys = listOf("songname", "songname_s", "song", "title", "musicname", "trackname", "name")
        val strongKeys = listOf("songname", "songname_s", "song", "title", "musicname", "trackname")
        val singerKeys = listOf("singername", "singer", "singers", "artist", "artists")
        val weakSingerKeys = listOf("author", "authorname", "creator")
        val coverKeys = listOf("cover", "coverurl", "cover_url", "picurl", "pic_url", "albumurl", "thumburl", "thumb", "img", "pic")
        val pageKeys = listOf("link", "pageurl", "page_url", "page", "shareurl", "share_url")
        val mediaKeys = listOf("url", "audio", "audio_url", "musicurl", "music_url", "play_url", "src")
        val durationKeys = listOf("musiclength", "duration", "interval", "timelength")
        val lyricKeys = listOf("songlyric", "lyric", "lrc")
        var best: ApiCard? = null
        var bestScore = Int.MIN_VALUE
        fun firstKey(node: JsonObject, keys: List<String>): String? =
                keys.firstNotNullOfOrNull { want -> node.keys.firstOrNull { it.equals(want, true) } }
        fun rawOf(node: JsonElement?): String =
                (node as? JsonPrimitive)?.content?.trim().orEmpty()
        fun textOf(node: JsonElement?, depth: Int): String {
            if (node == null || depth > 2) return ""
            return when (node) {
                is JsonPrimitive -> if (node.isString) node.content.trim() else ""
                is JsonArray -> node.firstNotNullOfOrNull { textOf(it, depth + 1).takeIf(String::isNotEmpty) }.orEmpty()
                is JsonObject -> {
                    val key = firstKey(node, listOf("name", "title", "nickname", "singername", "artist"))
                    if (key == null) "" else textOf(node[key], depth + 1)
                }
                else -> ""
            }
        }
        fun scan(node: JsonElement, depth: Int) {
            if (depth > 16) return
            when (node) {
                is JsonObject -> {
                    val titleKey = firstKey(node, titleKeys)
                    if (titleKey != null) {
                        val title = textOf(node[titleKey], depth).take(200)
                        if (title.isNotEmpty()) {
                            val singerKey = firstKey(node, singerKeys)
                            val weakKey = if (singerKey == null) firstKey(node, weakSingerKeys) else null
                            val singer = when {
                                singerKey != null -> textOf(node[singerKey], depth).take(100)
                                weakKey != null -> textOf(node[weakKey], depth).take(100)
                                else -> ""
                            }
                            val lyricKey = firstKey(node, lyricKeys)
                            val coverKey = firstKey(node, coverKeys)
                            val trio = lyricKey != null && coverKey != null
                            val score = (if (strongKeys.any { titleKey.equals(it, true) }) 2 else 0) +
                                    (if (singerKey != null) 4 else if (weakKey != null) 1 else 0) +
                                    (if (trio) 8 else 0) - depth
                            if (score > bestScore) {
                                val cover = if (coverKey == null) "" else textOf(node[coverKey], depth)
                                val pageKey = firstKey(node, pageKeys)
                                val link = if (pageKey == null) "" else textOf(node[pageKey], depth)
                                val mediaKey = firstKey(node, mediaKeys)
                                val media = if (mediaKey == null) "" else textOf(node[mediaKey], depth)
                                val durationKey = firstKey(node, durationKeys)
                                val duration = if (durationKey == null) 0L else durationOf(rawOf(node[durationKey]))
                                val lyric = if (lyricKey == null) "" else textOf(node[lyricKey], depth).take(2000)
                                        .takeIf { !it.startsWith("http") }.orEmpty()
                                val audio = media.takeIf { mediaUrl(it)?.second == ApiKind.AUDIO }.orEmpty()
                                val page = link.takeIf { it.startsWith("http") }.orEmpty()
                                bestScore = score
                                best = ApiCard(title, singer, audio, page,
                                        coverUrl = cover.takeIf { it.startsWith("http") }.orEmpty(),
                                        lyric = lyric, durationMs = duration)
                            }
                        }
                    }
                    node.entries.forEach { (_, child) -> scan(child, depth + 1) }
                }
                is JsonArray -> node.forEachIndexed { index, child -> if (index < 4) scan(child, depth + 1) }
                else -> Unit
            }
        }
        scan(root, 0)
        return best.takeIf { bestScore >= 6 }
    }

    /** 把时长字段换算成毫秒，支持 269000、4分29秒、04:29 三种写法。 */
    private fun durationOf(raw: String): Long {
        val text = raw.trim()
        if (text.isEmpty()) return 0L
        text.toLongOrNull()?.let { return if (it > 10_000L) it else it * 1000 }
        Regex("(?:(\\d+)\\s*分)?\\s*(\\d+)\\s*秒").find(text)?.let { match ->
            val minutes = match.groupValues[1].toLongOrNull() ?: 0L
            val seconds = match.groupValues[2].toLongOrNull() ?: 0L
            return (minutes * 60 + seconds) * 1000
        }
        Regex("(\\d+):(\\d+)").find(text)?.let { match ->
            val minutes = match.groupValues[1].toLongOrNull() ?: 0L
            val seconds = match.groupValues[2].toLongOrNull() ?: 0L
            return (minutes * 60 + seconds) * 1000
        }
        return 0L
    }

    /** 按扩展名判断地址是否指向音视频，图片与网页返回 null。 */
    private fun mediaUrl(value: String): Pair<String, ApiKind>? {
        val url = value.trim()
        if (url.length > 2_048 || (!url.startsWith("http://") && !url.startsWith("https://"))) return null
        if (runCatching { ApiRequest.address(url) }.isFailure) return null
        val path = url.substringBefore('?').lowercase()
        return when {
            VIDEO_SUFFIXES.any(path::endsWith) -> url to ApiKind.VIDEO
            AUDIO_SUFFIXES.any(path::endsWith) -> url to ApiKind.AUDIO
            playEndpoint(url) -> url to ApiKind.AUDIO
            else -> null
        }
    }

    /** 认出以查询参数取音频的播放端点，这类地址本身没有音频后缀，播放器访问时会跳转到音频。 */
    private fun playEndpoint(url: String): Boolean {
        val query = url.substringAfter('?', "").lowercase()
        return query.split('&').any { part ->
            val name = part.substringBefore('=')
            val value = part.substringAfter('=', "")
            name == "type" && value in setOf("url", "mp3", "audio")
        }
    }

    private fun textResult(profile: ApiProfile, text: String, directory: File): ApiMedia {
        val masked = maskSecrets(profile, text)
        return ApiMedia(File(directory, "result.txt").apply { writeText(masked, Charsets.UTF_8) }, ApiKind.TEXT, masked)
    }

    private fun transfer(initial: String, initialHeaders: List<Pair<String, String>>, body: ByteArray?, contentType: String?, target: File,
                         onRead: (Long, Long) -> Unit = { _, _ -> }): String {
        var address = initial
        var headers = initialHeaders
        repeat(6) { hop ->
            check()
            val http = URL(address).openConnection() as HttpURLConnection
            http.instanceFollowRedirects = false
            http.connectTimeout = 15_000
            http.readTimeout = 180_000
            http.requestMethod = if (body == null) "GET" else "POST"
            http.setRequestProperty("User-Agent", AiUserAgent.default)
            contentType?.let { http.setRequestProperty("Content-Type", it) }
            headers.forEach { http.setRequestProperty(it.first, it.second) }
            connections.add(http)
            try {
                check()
                if (body != null) {
                    http.doOutput = true
                    http.setFixedLengthStreamingMode(body.size)
                    http.outputStream.use { it.write(body) }
                }
                val status = http.responseCode
                if (status in 300..399) {
                    require(body == null) { "接口发生重定向，请填写最终地址" }
                    val next = URL(URL(address), http.getHeaderField("Location") ?: error("重定向缺少地址")).toString()
                    ApiRequest.address(next)
                    if (mediaUrl(next)?.second == ApiKind.AUDIO) {
                        redirected = next
                        return ""
                    }
                    require(hop < 5) { "重定向次数过多" }
                    require(!(address.startsWith("https://") && !next.startsWith("https://"))) { "结果地址不能降为 HTTP" }
                    if (origin(address) != origin(next)) headers = emptyList()
                    address = next
                } else {
                    if (status !in 200..299) throw IllegalStateException(describe(status, http))
                    val expected = http.contentLengthLong
                    require(expected <= MAX_FILE) { "响应超过大小限制" }
                    http.inputStream.use { input -> target.outputStream().use { output ->
                        val buffer = ByteArray(16_384)
                        var total = 0L
                        var reported = 0L
                        while (true) {
                            check()
                            val count = input.read(buffer)
                            if (count < 0) break
                            total += count
                            require(total <= MAX_FILE) { "响应超过大小限制" }
                            output.write(buffer, 0, count)
                            if (total - reported >= 65_536 || total == expected) { reported = total; onRead(total, expected) }
                        }
                        require(total > 0) { "接口返回空内容" }
                        onRead(total, expected)
                    } }
                    return http.contentType.orEmpty()
                }
            } finally { connections.remove(http); http.disconnect() }
        }
        error("重定向次数过多")
    }

    /** 把已读字节换算成带百分比的阶段文案；总长度未知时只报已读大小。 */
    private fun transferStage(label: String, read: Long, total: Long, from: Float, to: Float): ApiStage {
        if (total <= 0) return ApiStage("$label ${read / 1024} KB")
        val ratio = (read.toFloat() / total).coerceIn(0f, 1f)
        return ApiStage("$label ${(ratio * 100).toInt()}%", from + (to - from) * ratio)
    }

    /** 按文件头判断是否为视频；AVI 与 WAV 同为 RIFF，靠第 9-12 字节区分。 */
    private fun isVideoFile(head: ByteArray, size: Int): Boolean {
        if (size >= 12 && String(head, 4, 4, Charsets.ISO_8859_1) == "ftyp") return true
        if (size >= 4 && head[0].toInt() and 255 == 0x1A && head[1].toInt() and 255 == 0x45 &&
                head[2].toInt() and 255 == 0xDF && head[3].toInt() and 255 == 0xA3) return true
        return size >= 12 && String(head, 0, 4, Charsets.ISO_8859_1) == "RIFF" &&
                String(head, 8, 4, Charsets.ISO_8859_1) == "AVI "
    }

    /** 按文件头判断是否为音频。 */
    private fun isAudioFile(file: File): Boolean {
        val head = ByteArray(8)
        val size = file.inputStream().use { it.read(head) }
        if (size < 3) return false
        val prefix = String(head, 0, size, Charsets.ISO_8859_1)
        return prefix.startsWith("ID3") || prefix.startsWith("RIFF") || prefix.contains("#!SILK") ||
                head[0].toInt() and 255 == 255 && head[1].toInt() and 0xE0 == 0xE0
    }

    /** 二进制内容按文件头与 MIME 分类；文本、JSON 或 HTML 返回 null 交由解析。 */
    private fun binaryKind(file: File, mime: String): ApiKind? {
        val head = ByteArray(16)
        val size = file.inputStream().use { it.read(head) }
        if (size <= 0) return null
        val prefix = String(head, 0, size, Charsets.ISO_8859_1).trimStart()
        if (prefix.startsWith("{") || prefix.startsWith("[") || prefix.startsWith("<") ||
                prefix.startsWith("data:")) return null
        if (imageKind(head, size)) return ApiKind.IMAGE
        if (isVideoFile(head, size)) return ApiKind.VIDEO
        if (isAudioFile(file)) return ApiKind.AUDIO
        if (mime.startsWith("audio/")) return ApiKind.AUDIO
        if (mime.startsWith("image/")) return ApiKind.IMAGE
        if (mime.startsWith("video/")) return ApiKind.VIDEO
        if (mime.startsWith("text/") || isText(head, size)) return null
        return ApiKind.FILE
    }

    private fun fileKind(file: File): ApiKind = binaryKind(file, "") ?: ApiKind.FILE

    private fun imageKind(head: ByteArray, size: Int): Boolean {
        if (size >= 8 && head[0].toInt() and 255 == 0x89 && head[1] == 0x50.toByte() &&
                head[2] == 0x4E.toByte() && head[3] == 0x47.toByte()) return true
        if (size >= 3 && head[0].toInt() and 255 == 0xFF && head[1].toInt() and 255 == 0xD8) return true
        val prefix = String(head, 0, minOf(size, 6), Charsets.ISO_8859_1)
        if (prefix.startsWith("GIF8")) return true
        return size >= 12 && prefix.startsWith("RIFF") && String(head, 8, 4, Charsets.ISO_8859_1) == "WEBP"
    }

    private fun isText(head: ByteArray, size: Int): Boolean = (0 until size).all {
        val byte = head[it].toInt() and 255
        byte == 9 || byte == 10 || byte == 13 || byte in 32..126 || byte >= 0xC2
    }

    private fun origin(value: String): String = URI(value).let { "${it.scheme.lowercase()}://${it.host.lowercase()}:${if (it.port >= 0) it.port else if (it.scheme == "https") 443 else 80}" }

    /** 结构化响应里的失败说明，成功响应返回 null。 */
    private fun failure(root: JsonElement?): String? {
        val body = root as? JsonObject ?: return null
        listOfNotNull(body, body["base_resp"] as? JsonObject, body["baseResp"] as? JsonObject,
                body["error"] as? JsonObject).forEach { node -> reason(node)?.let { return it } }
        return (body["error"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() && it.lowercase() != "false" }
    }

    /** 单个对象里的失败标记：成功标记为假、错误标记为真，或非成功结果码，并优先带出服务端说明。 */
    private fun reason(node: JsonObject): String? {
        fun text(vararg keys: String): String? = keys.firstNotNullOfOrNull { key ->
            (node[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty)
        }
        val message = text("message", "msg", "errmsg", "status_msg", "error_message", "detail", "error")
                ?.takeUnless { it.lowercase() in BOOLEAN_WORDS }
        if (text("success")?.lowercase() == "false" || text("ok")?.lowercase() == "false" ||
                text("error")?.lowercase() == "true") return message ?: "接口返回失败"
        val code = text("code", "status_code", "errno", "errcode", "error_code")
        val value = code?.toDoubleOrNull() ?: return null
        if (value in SUCCESS_CODES) return null
        if (message == null && value < 400) return null
        return message ?: "接口返回错误码 $code"
    }

    /** 用服务端返回的说明拼出失败原因，读不到时只给状态码。 */
    private fun describe(status: Int, http: HttpURLConnection): String {
        val head = when (status) {
            401, 403 -> "接口鉴权失败（HTTP $status），请检查密钥和权限"
            429 -> "接口限流或额度不足（HTTP 429）"
            else -> "接口请求失败（HTTP $status）"
        }
        val detail = try {
            http.errorStream?.use { input ->
                val buffer = ByteArray(2_048)
                val size = input.read(buffer)
                if (size > 0) String(buffer, 0, size, Charsets.UTF_8) else ""
            }.orEmpty()
        } catch (_: Exception) { "" }
        val message = detailMessage(detail)
        return if (message.isEmpty()) head else "$head：$message"
    }

    /** 从错误响应体里取出可读说明，压缩空白并截到 120 字。 */
    private fun detailMessage(body: String): String {
        val text = body.trim()
        if (text.isEmpty()) return ""
        val root = runCatching { Json.parseToJsonElement(text) }.getOrNull()
        val value = if (root is JsonObject) {
            listOfNotNull(root, root["error"] as? JsonObject).firstNotNullOfOrNull { node ->
                listOf("message", "msg", "errmsg", "status_msg", "error_message", "detail", "error").firstNotNullOfOrNull { key ->
                    (node[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty)
                }
            }
        } else null
        val raw = value ?: if (text.startsWith("<")) "" else text
        return raw.replace(Regex("\\s+"), " ").take(120)
    }
    /** 用密钥对应的固定值替换文字里的敏感内容。 */
    private fun maskSecrets(profile: ApiProfile, text: String): String {
        var result = text
        profile.parameters.filter { it.secret && it.value.isNotEmpty() }.forEach { result = result.replace(it.value, "[已隐藏]") }
        return result
    }

    private fun safe(message: String, profile: ApiProfile): String {
        val masked = maskSecrets(profile, com.x.core.SecretMask.mask(message.replace(Regex("https?://\\S+"), "[接口地址]")))
        return masked.replace(Regex("[\\r\\n\\t]"), " ").take(240)
    }

    companion object {
        private val VIDEO_SUFFIXES = listOf(".mp4", ".m3u8", ".mov", ".flv", ".m4v", ".avi")
        private val AUDIO_SUFFIXES = listOf(".mp3", ".m4a", ".aac", ".ogg", ".flac", ".wav", ".opus")

        private val SUCCESS_CODES = setOf(0.0, 200.0, 10_000.0)
        private val BOOLEAN_WORDS = setOf("true", "false", "null")
        private const val MAX_FILE = 24L * 1024 * 1024
        private const val MAX_JSON = 20L * 1024 * 1024
        private const val MAX_RESULT_TEXT = 400_000
        private const val MAX_IMAGES = 18
    }
}
