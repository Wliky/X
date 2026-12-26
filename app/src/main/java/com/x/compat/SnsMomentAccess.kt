package com.x.compat

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Bundle
import android.os.Parcelable
import android.os.SystemClock
import com.x.adapt.wechat.WeChatSymbols
import com.x.core.XLog
import com.x.feature.FeatureContext
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "X/SnsForward"

/** 朋友圈单条动态的转发快照。 */
internal data class SnsSnapshot(
        val id: String,
        val text: String,
        val type: Int,
        val media: List<SnsMedia>,
        val link: String = "",
        val coverUrl: String = "",
        val title: String = "",
        val contentUrl: String = "",
        val nativeContentObj: Any? = null,
        val musicDataUrl: String = "",
        val caption: String = "",
        val desc: String = "",
        val appId: String = "",
        val appName: String = ""
) {
    val isLive: Boolean get() = type == LIVE_PHOTO || isImage && media.any { it.liveVideo != null }
    val isImage: Boolean get() = type == IMAGE || type == LIVE_PHOTO
    val isVideo: Boolean get() = type == VIDEO || type == VIDEO_ALT
    val isCard: Boolean get() = !isImage && !isVideo
    val hasCard: Boolean get() = isCard && type in CARD_TYPES && nativeContentObj != null
    val unsupported: Boolean get() = isCard && !hasCard && text.isBlank() && link.isBlank() && coverUrl.isBlank()
    val hasMedia: Boolean get() = (isImage || isVideo) && media.isNotEmpty()

    companion object {
        const val IMAGE = 1
        const val VIDEO = 5
        const val VIDEO_ALT = 15
        const val LIVE_PHOTO = 54
        const val LINK_CARD = 3
        const val FINDER_VIDEO = 28
        const val FINDER_MEGA = 36
        val CARD_TYPES = setOf(3, 4, 42, 47, 14, 18, 19, 28, 36)
        val MUSIC_CARD_TYPES = setOf(4, 42, 47)
        val FINDER_CARD_TYPES = setOf(FINDER_VIDEO, FINDER_MEGA)
    }
}

/** 卡片转发的宿主入口。 */
internal enum class SnsCardRoute { LINK, FINDER, MUSIC, UNSUPPORTED }

/** 卡片类型对应的宿主转发入口。 */
internal fun SnsSnapshot.cardRoute(): SnsCardRoute = when (type) {
    SnsSnapshot.LINK_CARD -> SnsCardRoute.LINK
    in SnsSnapshot.MUSIC_CARD_TYPES -> SnsCardRoute.MUSIC
    in SnsSnapshot.FINDER_CARD_TYPES -> SnsCardRoute.FINDER
    else -> SnsCardRoute.UNSUPPORTED
}

/** 朋友圈媒体对象。 */
internal data class SnsMedia(
        val id: String,
        val type: Int,
        val native: Any?,
        val liveVideo: SnsMedia? = null,
        val url: String = "",
        val thumbUrl: String = "",
        val dataUrl: String = ""
)

/** 原生朋友圈媒体项及其图片视频关联。 */
internal object SnsMomentMediaParser {
    fun parse(media: Any, timelineType: Int): SnsMedia = parseMedia(media,
            timelineType == SnsSnapshot.IMAGE || timelineType == SnsSnapshot.LIVE_PHOTO)

    private fun parseMedia(media: Any, includeLive: Boolean, asLiveVideo: Boolean = false): SnsMedia {
        val fields = generateSequence<Class<*>>(media.javaClass) { it.superclass }
                .takeWhile { it != Any::class.java }
                .flatMap { it.declaredFields.asSequence() }
                .filterNot { Modifier.isStatic(it.modifiers) || it.isSynthetic }.toList()
        fun value(field: Field): Any? {
            field.isAccessible = true
            return field.get(media)
        }
        val sourceId = (fields.firstOrNull { it.name == "d" }?.let(::value) as? String)?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: fields.asSequence().filter { it.type == String::class.java }
                        .mapNotNull { (value(it) as? String)?.trim() }
                        .firstOrNull { it.isNotBlank() && !it.startsWith("https://", true) && !it.startsWith("http://", true) }
        val type = (fields.firstOrNull { it.name == "e" }?.let(::value) as? Number)?.toInt() ?: 0
        require(!asLiveVideo || sourceId != null && type > 0) { "实况视频关联无效，不会降为普通图片" }
        val id = sourceId ?: Integer.toHexString(System.identityHashCode(media))
        val live = if (includeLive) {
            val associated = fields.filter { it.type == media.javaClass }.mapNotNull(::value)
            require(associated.size <= 1) { "实况视频关联不明确，不会降为普通图片" }
            associated.singleOrNull()?.let {
                require(it !== media) { "实况视频关联无效，不会降为普通图片" }
                parseMedia(it, false, asLiveVideo = true)
            }
        } else null
        val dataUrl = (fields.firstOrNull { it.name == "g" }?.let(::value) as? String)?.trim().orEmpty()
        val urls = fields.filter { it.type == String::class.java && it.name != "g" }
                .mapNotNull { (value(it) as? String)?.trim() }
                .filter { isMediaHttpUrl(it) }
                .distinct()
        return SnsMedia(
                id = id,
                type = type,
                native = media,
                liveVideo = live,
                url = urls.firstOrNull().orEmpty(),
                thumbUrl = urls.drop(1).firstOrNull().orEmpty(),
                dataUrl = dataUrl
        )
    }
}

private fun isMediaHttpUrl(value: String): Boolean =
        value.startsWith("https://", true) || value.startsWith("http://", true)

/** 将 TimeLineObject 转为转发快照，媒体类型保持原样，其余类型降级为文本、链接与封面。 */
internal object SnsTimelineSnapshotParser {
    fun parse(timeline: Any): SnsSnapshot? {
        val contentObj = readField(timeline, field(timeline.javaClass, "ContentObj"))
        val type = intOf(contentObj?.let { readField(it, field(it.javaClass, "e")) }) ?: 0
        val desc = (readField(timeline, field(timeline.javaClass, "ContentDesc")) as? String)?.trim().orEmpty()
        val id = (readField(timeline, field(timeline.javaClass, "Id")) as? String)?.trim().orEmpty()
        val media = if (contentObj != null) {
            firstMediaCollection(contentObj).map { SnsMomentMediaParser.parse(it, type) }
        } else {
            emptyList()
        }
        if (usesMedia(type)) {
            if (desc.isEmpty() && media.isEmpty()) return null
            return SnsSnapshot(id, desc, type, media, caption = desc)
        }
        val texts = if (contentObj != null) contentTexts(contentObj) else emptyList()
        val link = findLink(contentObj, timeline)
        val cover = findCover(media, contentObj, link)
        val body = buildList {
            if (desc.isNotEmpty()) add(desc)
            for (text in texts) if (text != desc && none { it == text }) add(text)
        }
        val text = buildList {
            addAll(body)
            if (link.isNotEmpty() && none { it == link }) add(link)
        }.joinToString("\n")
        val title = chunkText(contentObj, "f")
        val contentUrl = chunkText(contentObj, "g")
        val cardDesc = chunkText(contentObj, "d")
        val native = contentObj?.takeIf { hasNativePayload(it) }
        if (text.isEmpty() && cover.isEmpty() && native == null) return null
        return SnsSnapshot(id, text, type, media, link, cover, title, contentUrl, native,
                media.firstOrNull()?.dataUrl.orEmpty(), desc, cardDesc)
    }

    private fun chunkText(contentObj: Any?, name: String): String {
        if (contentObj == null) return ""
        return (readField(contentObj, field(contentObj.javaClass, name)) as? String)?.trim().orEmpty()
    }

    private fun hasNativePayload(contentObj: Any): Boolean {
        for (field in instanceFields(contentObj.javaClass)) {
            if (field.name == "d" || field.name == "e") continue
            val value = readField(contentObj, field) ?: continue
            when (value) {
                is CharSequence -> if (value.isNotBlank()) return true
                is Number -> if (value.toLong() != 0L) return true
                is Boolean -> if (value) return true
                is Collection<*> -> if (value.isNotEmpty()) return true
                is Array<*> -> if (value.isNotEmpty()) return true
                else -> return true
            }
        }
        return false
    }

    private fun usesMedia(type: Int): Boolean = type == SnsSnapshot.IMAGE || type == SnsSnapshot.LIVE_PHOTO ||
            type == SnsSnapshot.VIDEO || type == SnsSnapshot.VIDEO_ALT

    private fun contentTexts(contentObj: Any): List<String> =
            instanceFields(contentObj.javaClass)
                    .filter { it.type == String::class.java && it.name != "d" && it.name != "m" }
                    .mapNotNull { (readField(contentObj, it) as? String)?.trim() }
                    .filter { it.isNotEmpty() && !isHttpUrl(it) }
                    .distinct()

    private fun firstMediaCollection(contentObj: Any): List<Any> {
        for (field in instanceFields(contentObj.javaClass)) {
            if (!Collection::class.java.isAssignableFrom(field.type)) continue
            val values = (readField(contentObj, field) as? Collection<*>)?.filterNotNull().orEmpty()
            if (values.isNotEmpty() && values.all { looksLikeMedia(it) }) return values
        }
        return emptyList()
    }

    private fun looksLikeMedia(value: Any): Boolean {
        val fields = instanceFields(value.javaClass)
        return fields.any { it.type == String::class.java } &&
                fields.any { it.type == Int::class.javaPrimitiveType || it.type == Int::class.javaObjectType }
    }

    private fun findLink(contentObj: Any?, timeline: Any): String {
        if (contentObj != null) {
            for (field in instanceFields(contentObj.javaClass)) {
                if (field.type != String::class.java) continue
                val value = (readField(contentObj, field) as? String)?.trim().orEmpty()
                if (isHttpUrl(value)) return value
            }
            for (field in instanceFields(contentObj.javaClass)) {
                if (field.type == String::class.java) continue
                val value = readField(contentObj, field) ?: continue
                nestedUrl(value, 1, newIdentitySet(), includeCollections = false) { true }
                        ?.let { return it }
            }
        }
        val excerpt = (readField(timeline, field(timeline.javaClass, "snsExcerptUrl")) as? String)?.trim().orEmpty()
        return excerpt.takeIf { isHttpUrl(it) }.orEmpty()
    }

    private fun findCover(media: List<SnsMedia>, contentObj: Any?, link: String): String {
        for (item in media) {
            for (url in listOf(item.thumbUrl, item.url)) {
                val value = url.trim()
                if (isCoverUrl(value) && value != link) return value
            }
        }
        if (contentObj != null) {
            for (field in instanceFields(contentObj.javaClass)) {
                if (field.type == String::class.java) {
                    val value = (readField(contentObj, field) as? String)?.trim().orEmpty()
                    if (isCoverUrl(value) && value != link) return value
                    continue
                }
                val value = readField(contentObj, field) ?: continue
                nestedUrl(value, 1, newIdentitySet(), includeCollections = true) {
                    isCoverUrl(it) && it != link
                }?.let { return it }
            }
        }
        return ""
    }

    private fun nestedUrl(
            source: Any,
            depth: Int,
            visited: MutableSet<Any>,
            includeCollections: Boolean,
            accept: (String) -> Boolean
    ): String? {
        if (source is String) {
            val value = source.trim()
            return value.takeIf { isHttpUrl(it) && accept(it) }
        }
        if (depth > MAX_CARD_URL_DEPTH || !visited.add(source)) return null
        if (source is Array<*> || source is Collection<*>) {
            if (!includeCollections) return null
            val items: Iterable<*> = if (source is Array<*>) source.asIterable() else source as Collection<*>
            for (item in items) {
                if (item == null) continue
                nestedUrl(item, depth + 1, visited, includeCollections, accept)?.let { return it }
            }
            return null
        }
        if (!isProtoModel(source.javaClass.name)) return null
        for (field in instanceFields(source.javaClass)) {
            val value = readField(source, field) ?: continue
            if (value is Number || value is Boolean) continue
            nestedUrl(value, depth + 1, visited, includeCollections, accept)?.let { return it }
        }
        return null
    }

    private fun isProtoModel(name: String): Boolean =
            name.startsWith("ci5.") || name.startsWith("com.tencent.mm.protocal.protobuf.")

    private fun isCoverUrl(value: String): Boolean {
        if (!isHttpUrl(value)) return false
        val lower = value.lowercase()
        if (lower.contains("snsvideodownload") || lower.contains(".mp4")) return false
        return lower.contains("qpic.cn") || lower.contains("mmbiz") || lower.contains("qlogo") ||
                IMAGE_EXTENSION.containsMatchIn(lower)
    }

    private fun isHttpUrl(value: String): Boolean =
            value.startsWith("https://", true) || value.startsWith("http://", true)

    private fun intOf(value: Any?): Int? = (value as? Number)?.toInt()

    private fun field(clazz: Class<*>, name: String): Field? {
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            try {
                return current.getDeclaredField(name).also { it.isAccessible = true }
            } catch (_: Throwable) {
                current = current.superclass
            }
        }
        return null
    }

    private fun readField(target: Any?, field: Field?): Any? {
        if (field == null) return null
        return try {
            field.isAccessible = true
            field.get(target)
        } catch (_: Throwable) {
            null
        }
    }

    private fun instanceFields(clazz: Class<*>): List<Field> {
        val result = ArrayList<Field>()
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            for (field in current.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.isSynthetic) continue
                result.add(field)
            }
            current = current.superclass
        }
        return result
    }

    private fun newIdentitySet(): MutableSet<Any> = Collections.newSetFromMap(IdentityHashMap())

    private const val MAX_CARD_URL_DEPTH = 2
    private val IMAGE_EXTENSION = Regex("""\.(jpg|jpeg|png|webp|gif)(\?|&|$)""")
}

/** 落盘后的图片或实况封面。 */
internal data class PreparedImage(
        val imagePath: String,
        val liveVideoPath: String = "",
        val durationMs: Int = 0,
        val width: Int = 0,
        val height: Int = 0,
        val sizeBytes: Long = 0L,
        val coverTimeMs: Long = 0L
) {
    val isLivePhoto: Boolean get() = liveVideoPath.isNotEmpty() && durationMs > 0
}

/** 准备完成的朋友圈转发内容。 */
internal data class PreparedForward(
        val text: String,
        val images: List<PreparedImage> = emptyList(),
        val video: String = "",
        val videoThumb: String = "",
        val videoDurationMs: Long = 0L
)

/** 朋友圈动态解析、原图/视频/实况准备与编辑页启动。 */
internal class SnsMomentAccess(
        private val context: FeatureContext,
        private val appContext: Context
) {
    private val loader = context.loader
    private val tempDir = File(appContext.cacheDir, "x_sns_forward")
    private val nonce = java.lang.Long.toString(System.nanoTime(), 36)
    private val created = Collections.synchronizedList(ArrayList<File>())
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private val downManager: Method? by lazy { accessible(context.target("sns_core_down_manager")) }
    private val videoService: Method? by lazy { accessible(context.target("sns_core_video_service")) }
    private val accPath: Method? by lazy { accessible(context.target("sns_core_acc_path")) }
    private val imageDownload: Method? by lazy { accessible(context.target("sns_image_download")) }
    private val videoDownload: Method? by lazy { accessible(context.target("sns_video_download")) }
    private val videoFullPath: Method? by lazy { accessible(context.target("sns_video_full_path")) }
    private val videoFinishedPath: Method? by lazy { accessible(context.target("sns_video_finished_path")) }
    private val videoPath: Method? by lazy { accessible(context.target("sns_video_path")) }
    private val videoThumbPath: Method? by lazy { accessible(context.target("sns_video_thumb_path")) }
    private val mediaFilePath: Method? by lazy { accessible(context.target("sns_media_file_path")) }
    private val bigName: Method? by lazy { accessible(context.target("sns_big_name")) }
    private val thumbName: Method? by lazy { accessible(context.target("sns_thumb_name")) }
    private val snsStringId: Method? by lazy { accessible(context.target("sns_string_id")) }
    private val cdnMediaId: Method? by lazy { accessible(context.target("sns_video_cdn_media_id")) }
    private val musicShareXml: Method? by lazy { accessible(context.target("sns_music_share_xml")) }
    private val appmsgXml: Method? by lazy { accessible(context.target("sns_appmsg_xml_serialize")) }
    private val finderCardXml: Method? by lazy { accessible(context.target("sns_finder_card_xml")) }
    private val finderFeedSerializer: Method? by lazy { accessible(context.target("sns_finder_feed_xml")) }
    private val musicPluginClass: Class<*>? by lazy {
        runCatching { Class.forName("com.tencent.mm.pluginsdk.ui.tools.i0", false, loader) }.getOrNull()
    }

    /** 解析动态：优先读 SnsInfo 的 TimeLineObject，解析不到时沿视图对象图查找。 */
    fun snapshot(info: Any?, anchor: Any?): SnsSnapshot? {
        val timeline = timelineOf(info) ?: findTimeline(anchor, newIdentitySet(), 0) ?: return null
        val base = SnsTimelineSnapshotParser.parse(timeline) ?: return null
        val appInfo = readField(timeline, field(timeline.javaClass, "AppInfo"))
        val appId = (appInfo?.let { readField(it, field(it.javaClass, "d")) } as? String)?.trim().orEmpty()
        val appName = (appInfo?.let { readField(it, field(it.javaClass, "f")) } as? String)?.trim().orEmpty()
        val enriched = base.copy(appId = appId, appName = appName)
        if (enriched.id.isNotBlank() || info == null) return enriched
        val stringId = try {
            (snsStringId?.invoke(null, info) as? String)?.trim().orEmpty()
        } catch (_: Throwable) {
            ""
        }
        return if (stringId.isEmpty()) enriched else enriched.copy(id = stringId)
    }

    /** 动态是否具备可转发内容。 */
    fun unsupportedReason(snapshot: SnsSnapshot): String? = when {
        snapshot.isImage && snapshot.media.isEmpty() -> "未找到朋友圈图片"
        snapshot.isVideo && snapshot.media.isEmpty() -> "未找到朋友圈视频"
        snapshot.isImage || snapshot.isVideo -> null
        snapshot.hasCard -> null
        snapshot.unsupported -> "这条动态没有可转发的内容"
        else -> null
    }

    /** 准备媒体文件；取消或失败时抛出异常，调用方清理临时文件。 */
    fun prepare(snapshot: SnsSnapshot, canceled: AtomicBoolean): PreparedForward {
        checkCanceled(canceled)
        return when {
            snapshot.isImage -> prepareImages(snapshot, canceled)
            snapshot.isVideo -> prepareVideo(snapshot, canceled)
            else -> PreparedForward(snapshot.text)
        }
    }

    private fun prepareImages(snapshot: SnsSnapshot, canceled: AtomicBoolean): PreparedForward {
        if (snapshot.media.isEmpty()) throw IllegalStateException("未找到朋友圈图片")
        if (snapshot.media.size > MAX_IMAGES) throw IllegalStateException("图片超过 $MAX_IMAGES 张，无法转发")
        if (snapshot.isLive && snapshot.media.none { it.liveVideo != null }) {
            throw IllegalStateException("无法读取实况视频，不会降为静态图片")
        }
        val items = ArrayList<PreparedImage>(snapshot.media.size)
        snapshot.media.forEachIndexed { index, media ->
            checkCanceled(canceled)
            val imagePath = resolveOrDownloadImage(media, index, canceled)
            val live = media.liveVideo
            if (live == null) {
                items.add(PreparedImage(imagePath))
                return@forEachIndexed
            }
            val video = resolveOrDownloadVideo(snapshot.id, live, index, canceled)
            val meta = videoMeta(video)
            if (meta == null || meta.durationMs <= 0 || meta.width <= 0 || meta.height <= 0) {
                throw IllegalStateException("第${index + 1}张实况视频无效")
            }
            items.add(
                    PreparedImage(
                            imagePath = imagePath,
                            liveVideoPath = video,
                            durationMs = meta.durationMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                            width = meta.width,
                            height = meta.height,
                            sizeBytes = File(video).length()
                    )
            )
        }
        return PreparedForward(snapshot.text, images = items)
    }

    private fun prepareVideo(snapshot: SnsSnapshot, canceled: AtomicBoolean): PreparedForward {
        val media = snapshot.media.firstOrNull() ?: throw IllegalStateException("未找到朋友圈视频")
        checkCanceled(canceled)
        val video = resolveOrDownloadVideo(snapshot.id, media, 0, canceled)
        val meta = videoMeta(video)
        if (meta == null || meta.durationMs <= 0L || meta.width <= 0 || meta.height <= 0) {
            throw IllegalStateException("朋友圈视频无效")
        }
        val thumb = resolveLocalVideoThumb(media, canceled)
                ?: generateVideoThumb(video, media.id, canceled)
                ?: throw IllegalStateException("朋友圈视频封面生成失败")
        return PreparedForward(snapshot.text, video = video, videoThumb = thumb, videoDurationMs = meta.durationMs)
    }

    private fun resolveOrDownloadImage(media: SnsMedia, index: Int, canceled: AtomicBoolean): String =
            SnsForwardDownload.awaitFile(
                    "第${index + 1}张图片", IMAGE_TIMEOUT_MS,
                    local = { resolveLocalImage(media, index, canceled) },
                    trigger = { triggerImageDownload(media) },
                    canceled = { canceled.get() },
                    now = SystemClock::elapsedRealtime,
                    pause = { SystemClock.sleep(POLL_INTERVAL_MS) }
            )

    private fun resolveOrDownloadVideo(
            snsId: String,
            media: SnsMedia,
            index: Int,
            canceled: AtomicBoolean
    ): String = SnsForwardDownload.awaitFile(
            "第${index + 1}个视频", VIDEO_TIMEOUT_MS,
            local = { resolveLocalVideo(snsId, media, canceled) },
            trigger = { triggerVideoDownload(snsId, media) },
            canceled = { canceled.get() },
            now = SystemClock::elapsedRealtime,
            pause = { SystemClock.sleep(POLL_INTERVAL_MS) }
    )

    private fun resolveLocalImage(media: SnsMedia, index: Int, canceled: AtomicBoolean): String? {
        val nativeObj = media.native ?: return null
        val rootMethod = accPath ?: return null
        val dirMethod = mediaFilePath ?: return null
        val nameMethod = bigName ?: return null
        if (rootMethod.parameterTypes.isNotEmpty() || dirMethod.parameterTypes.size != 2 ||
                nameMethod.parameterTypes.size != 1 || !nameMethod.parameterTypes[0].isInstance(nativeObj)) {
            return null
        }
        return try {
            val root = rootMethod.invoke(null) as? String ?: return null
            val dir = dirMethod.invoke(null, root, media.id) as? String ?: return null
            val name = nameMethod.invoke(null, nativeObj) as? String ?: return null
            val local = materialize(dir + name, "${media.id}_img_$index", "jpg", MAX_IMAGE_BYTES, canceled)
            if (local != null && isUsableImage(local)) return local
            if (local != null) delete(local)
            null
        } catch (t: Throwable) {
            if (t is InterruptedException) throw t
            XLog.w(TAG, "读取朋友圈本地原图失败：${t.message}")
            null
        }
    }

    private fun triggerImageDownload(media: SnsMedia): Boolean {
        val nativeObj = media.native ?: return false
        val getter = downManager ?: return false
        val download = imageDownload ?: return false
        val types = download.parameterTypes
        if (types.size != 4 || !types[0].isInstance(nativeObj)) return false
        val scene = SnsForwardDownload.timelineScene(types[3]) ?: return false
        return invokeOnMain {
            try {
                val manager = getter.invoke(null) ?: return@invokeOnMain false
                if (!download.declaringClass.isInstance(manager)) return@invokeOnMain false
                download.invoke(manager, nativeObj, ORIGINAL_IMAGE_DOWNLOAD_TYPE, null, scene) == true
            } catch (t: Throwable) {
                XLog.w(TAG, "发起朋友圈原图下载失败：${t.message}")
                false
            }
        }
    }

    private fun resolveLocalVideo(snsId: String, media: SnsMedia, canceled: AtomicBoolean): String? {
        val nativeObj = media.native ?: return null
        val paths = ArrayList<String>(3)
        for (method in listOf(videoFinishedPath, videoFullPath)) {
            if (method == null) continue
            val types = method.parameterTypes
            if (types.size != 2 || types[0] != String::class.java || !types[1].isInstance(nativeObj)) continue
            try {
                (method.invoke(null, snsId, nativeObj) as? String)
                        ?.takeIf { it.isNotBlank() }?.let(paths::add)
            } catch (t: Throwable) {
                XLog.w(TAG, "读取朋友圈视频路径失败：${t.message}")
            }
        }
        videoPath?.let { method ->
            if (method.parameterTypes.size == 1 && method.parameterTypes[0].isInstance(nativeObj)) {
                try {
                    (method.invoke(null, nativeObj) as? String)
                            ?.takeIf { it.isNotBlank() }?.let(paths::add)
                } catch (t: Throwable) {
                    XLog.w(TAG, "读取朋友圈视频缓存路径失败：${t.message}")
                }
            }
        }
        for (path in paths.distinct()) {
            checkCanceled(canceled)
            val local = materialize(path, "${media.id}_video", "mp4", MAX_VIDEO_BYTES, canceled) ?: continue
            if (isUsableVideo(local)) return local
            delete(local)
        }
        return null
    }

    private fun triggerVideoDownload(snsId: String, media: SnsMedia): Boolean {
        val nativeObj = media.native ?: return false
        val getter = videoService ?: return false
        val download = videoDownload ?: return false
        val types = download.parameterTypes
        if (types.size != 7 || !types[0].isInstance(nativeObj)) return false
        return invokeOnMain {
            try {
                val service = getter.invoke(null) ?: return@invokeOnMain false
                if (!download.declaringClass.isInstance(service)) return@invokeOnMain false
                download.invoke(
                        service,
                        nativeObj,
                        VIDEO_DOWNLOAD_TYPE,
                        snsId.ifBlank { mediaId(media) },
                        false,
                        true,
                        VIDEO_SOURCE_SCENE,
                        mediaId(media)
                ) == true
            } catch (t: Throwable) {
                XLog.w(TAG, "发起朋友圈视频下载失败：${t.message}")
                false
            }
        }
    }

    private fun mediaId(media: SnsMedia): String {
        if (media.id.isNotBlank()) return media.id
        val method = cdnMediaId ?: return ""
        val nativeObj = media.native ?: return ""
        if (!Modifier.isStatic(method.modifiers) || method.parameterTypes.size < 2) return ""
        return try {
            (method.invoke(null, media.type, nativeObj) as? String).orEmpty()
        } catch (_: Throwable) {
            ""
        }
    }

    private fun resolveLocalVideoThumb(media: SnsMedia, canceled: AtomicBoolean): String? {
        val nativeObj = media.native ?: return null
        val method = videoThumbPath ?: return null
        if (method.parameterTypes.size != 1 || !method.parameterTypes[0].isInstance(nativeObj)) return null
        return try {
            val source = method.invoke(null, nativeObj) as? String
            if (source.isNullOrBlank()) return null
            val local = materialize(source, "${media.id}_vthumb", "jpg", MAX_IMAGE_BYTES, canceled) ?: return null
            if (isUsableImage(local)) return local
            delete(local)
            null
        } catch (t: Throwable) {
            if (t is InterruptedException) throw t
            XLog.w(TAG, "读取朋友圈视频封面失败：${t.message}")
            null
        }
    }

    private fun generateVideoThumb(videoPath: String, key: String, canceled: AtomicBoolean): String? {
        checkCanceled(canceled)
        ensureTempDir()
        val target = File(tempDir, "thumb_${fileName(key, "jpg")}")
        val retriever = MediaMetadataRetriever()
        var bitmap: Bitmap? = null
        return try {
            retriever.setDataSource(videoPath)
            val frame = retriever.frameAtTime ?: return null
            bitmap = frame
            FileOutputStream(target, false).use { output ->
                if (!frame.compress(Bitmap.CompressFormat.JPEG, 90, output)) return null
            }
            if (isUsableImage(target.absolutePath)) {
                created.add(target)
                target.absolutePath
            } else {
                target.delete()
                null
            }
        } catch (t: Throwable) {
            if (t is InterruptedException) throw t
            target.delete()
            XLog.w(TAG, "生成朋友圈视频封面失败：${t.message}")
            null
        } finally {
            bitmap?.recycle()
            try {
                retriever.release()
            } catch (_: Throwable) {
            }
        }
    }

    private fun materialize(
            sourcePath: String,
            key: String,
            extension: String,
            maxBytes: Long,
            canceled: AtomicBoolean
    ): String? {
        if (sourcePath.isBlank()) return null
        checkCanceled(canceled)
        val input = openSource(sourcePath) ?: return null
        ensureTempDir()
        val target = File(tempDir, fileName(key, extension))
        val part = File(tempDir, target.name + ".part")
        created.add(part)
        return try {
            input.use { source ->
                FileOutputStream(part, false).use { output ->
                    copyLimited(source, output, maxBytes, canceled)
                }
            }
            if (!part.isFile || part.length() !in 1..maxBytes) {
                part.delete()
                return null
            }
            if (target.exists()) target.delete()
            if (!part.renameTo(target)) {
                part.copyTo(target, overwrite = true)
                part.delete()
            }
            if (target.isFile && target.length() in 1..maxBytes) {
                created.add(target)
                target.absolutePath
            } else {
                target.delete()
                null
            }
        } catch (t: Throwable) {
            part.delete()
            target.delete()
            if (t is InterruptedException) throw t
            XLog.w(TAG, "写入朋友圈临时文件失败：${t.message}")
            null
        }
    }

    private fun openSource(path: String): InputStream? {
        try {
            val direct = File(path)
            if (direct.isFile && direct.length() > 0L) return direct.inputStream()
        } catch (_: Throwable) {
        }
        val resolved = resolveVfsPath(path) ?: return null
        return try {
            File(resolved).takeIf { it.isFile && it.length() > 0L }?.inputStream()
        } catch (_: Throwable) {
            null
        }
    }

    private fun resolveVfsPath(path: String): String? {
        return try {
            val serviceClass = Class.forName(WeChatSymbols.VFS_SERVICE, false, loader)
            val service = WeChatSymbols.pluginService(loader, serviceClass) ?: return null
            val owner = Class.forName(WeChatSymbols.VFS_PATH, false, loader)
            val contextClass = Class.forName(WeChatSymbols.VFS_CONTEXT, false, loader)
            val vfsContext = staticField(contextClass, "j") ?: return null
            val method = findMethod(
                    owner,
                    WeChatSymbols.VFS_PATH_SOURCE,
                    contextClass,
                    String::class.java,
                    Boolean::class.javaPrimitiveType!!
            ) ?: return null
            method.invoke(service, vfsContext, path, false) as? String
        } catch (t: Throwable) {
            XLog.w(TAG, "解析朋友圈缓存路径失败：${t.message}")
            null
        }
    }

    private fun copyLimited(input: InputStream, output: FileOutputStream, maxBytes: Long, canceled: AtomicBoolean) {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0L
        while (true) {
            checkCanceled(canceled)
            val read = input.read(buffer)
            if (read <= 0) break
            total += read
            if (total > maxBytes) throw IllegalStateException("媒体文件过大")
            output.write(buffer, 0, read)
        }
    }

    private fun fileName(key: String, extension: String): String =
            "f_${Integer.toHexString((nonce + key).hashCode())}.$extension"

    private fun ensureTempDir() {
        if (!tempDir.isDirectory) tempDir.mkdirs()
    }

    /** 删除本次任务落盘的临时文件与中断残留。 */
    fun cleanup() {
        synchronized(created) {
            for (file in created) {
                try {
                    file.delete()
                } catch (_: Throwable) {
                }
            }
            created.clear()
        }
    }

    /** 启动朋友圈编辑页。 */
    fun startEditor(
            activity: Activity,
            prepared: PreparedForward,
            text: String,
            withMedia: Boolean
    ) {
        if (!withMedia) {
            startTextEditor(activity, text)
            return
        }
        val intent = Intent()
        intent.setClassName(activity.packageName, SNS_UPLOAD_UI)
        if (prepared.video.isNotEmpty()) {
            intent.putExtra("Ksnsupload_type", 14)
            intent.putExtra("KSightPath", prepared.video)
            intent.putExtra("KSightThumbPath", prepared.videoThumb)
            intent.putExtra("Kdescription", text)
            activity.startActivity(intent)
            return
        }
        val paths = prepared.images.map { it.imagePath }
        if (paths.isEmpty()) throw IllegalStateException("没有可预览的图片")
        if (prepared.images.any { it.isLivePhoto }) {
            val items = buildMediaItems(prepared.images)
            intent.putExtra("KSnsFrom", 14)
            intent.putExtra("KSnsPostManu", true)
            intent.putExtra("KTouchCameraTime", (System.currentTimeMillis() / 1000L).toInt())
            intent.putExtra("KFilterId", 0)
            intent.putExtra("Kdescription", text)
            intent.putExtra("Kis_take_photo", false)
            intent.putStringArrayListExtra("sns_kemdia_path_list", ArrayList(paths))
            intent.putStringArrayListExtra("sns_media_latlong_list", ArrayList())
            intent.putParcelableArrayListExtra("KMulti_Pic_Item_List", items)
            activity.startActivityForResult(intent, LIVE_PHOTO_REQUEST_CODE)
            return
        }
        intent.putStringArrayListExtra("sns_kemdia_path_list", ArrayList(paths))
        intent.putExtra("Kdescription", text)
        activity.startActivity(intent)
    }

    private fun startTextEditor(activity: Activity, text: String) {
        val intent = Intent()
        intent.setClassName(activity.packageName, SNS_UPLOAD_UI)
        intent.putExtra("Ksnsupload_type", 9)
        intent.putExtra("Kdescription", text)
        activity.startActivity(intent)
    }

    private fun cardEditorIntent(activity: Activity): Intent = Intent().setClassName(activity.packageName, SNS_UPLOAD_UI)

    /** 读取卡片封面本地缓存图字节，优先原图再缩略图；没有缓存返回 null。 */
    fun cardCoverBytes(snapshot: SnsSnapshot): ByteArray? {
        val media = snapshot.media.firstOrNull() ?: return null
        val nativeObj = media.native ?: return null
        val rootMethod = accPath ?: return null
        val dirMethod = mediaFilePath ?: return null
        if (rootMethod.parameterTypes.isNotEmpty() || dirMethod.parameterTypes.size != 2) return null
        return try {
            val root = rootMethod.invoke(null) as? String ?: return null
            val dir = dirMethod.invoke(null, root, media.id) as? String ?: return null
            val names = ArrayList<String>(2)
            for (method in listOf(bigName, thumbName)) {
                if (method == null) continue
                if (method.parameterTypes.size != 1 || !method.parameterTypes[0].isInstance(nativeObj)) continue
                (method.invoke(null, nativeObj) as? String)
                        ?.takeIf { it.isNotBlank() }?.let(names::add)
            }
            for (name in names) {
                val bytes = readSmallFile(dir + name) ?: continue
                if (bytes.isNotEmpty()) return bytes
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun readSmallFile(path: String): ByteArray? {
        val input = openSource(path) ?: return null
        return try {
            input.use { it.readBytes() }
        } catch (_: Throwable) {
            null
        }
    }

    /** 卡片好友转发参数：链接走原生选人页，其余按类型生成原生应用消息。 */
    fun cardForwardExtras(snapshot: SnsSnapshot): Map<String, Any>? = when (snapshot.cardRoute()) {
        SnsCardRoute.LINK -> linkCardSelectionExtras(snapshot)
        SnsCardRoute.MUSIC -> musicCardForward(snapshot)
        SnsCardRoute.FINDER -> finderCardForward(snapshot)
        else -> null
    }

    private fun linkCardSelectionExtras(snapshot: SnsSnapshot): Map<String, Any>? {
        val url = snapshot.contentUrl.ifBlank { snapshot.link }.trim()
        if (!isHttpUrl(url)) return null
        val title = snapshot.title.ifBlank { url }
        val cover = if (isHttpUrl(snapshot.coverUrl)) snapshot.coverUrl else ""
        val params = HashMap<String, Any>()
        params["url"] = url
        params["title"] = title
        params["img_url"] = cover
        params["desc"] = snapshot.desc
        params["item_show_type"] = 0L
        params["coverPicImageUrl"] = cover
        params["coverPicWidth"] = 0.0
        params["coverPicHeight"] = 0.0
        params["picCount"] = 0L
        params["srcUserName"] = ""
        return linkedMapOf(
                "Select_Conv_Type" to 0x23,
                "scene_from" to 0x14,
                "mutil_select_is_ret" to true,
                "Retr_Msg_Type" to 2,
                "webview_params" to params,
                "ForwardParams_DisableEnterChattingSnackBar" to true
        )
    }

    /** 选人确认后给每个好友发送链接卡片，可选附带动态文案。 */
    fun sendLinkCard(snapshot: SnsSnapshot, recipients: List<String>, withCaption: Boolean = true): Boolean {
        val url = snapshot.contentUrl.ifBlank { snapshot.link }.trim()
        if (!isHttpUrl(url) || recipients.isEmpty()) return false
        val xml = linkCardXml(snapshot, url)
        val sender = com.x.feature.wechat.QuoteReplay.sender(loader) ?: run {
            XLog.w(TAG, "链接卡片发送入口未命中")
            return false
        }
        var sent = false
        for (target in recipients) {
            val ok = runCatching {
                val appMsg = com.x.feature.wechat.QuoteReplay.parse(sender.parameterTypes[0], xml)
                    ?: throw IllegalStateException("链接卡片 XML 解析失败")
                val args = com.x.feature.wechat.QuoteReplay.arguments(
                        sender, appMsg, target, "X_sns_" + System.currentTimeMillis())
                val result = sender.invoke(null, *args)
                val code = ((result as? android.util.Pair<*, *>)?.first as? Number)?.toInt() ?: -1
                if (code != 0) throw IllegalStateException("微信发送返回 code=$code")
                true
            }.getOrElse {
                XLog.w(TAG, "链接卡片发送失败：" + XLog.errorType(it))
                false
            }
            if (ok) sent = true
            if (withCaption && snapshot.caption.isNotBlank() && !sendTextEvent(target, snapshot.caption)) {
                XLog.w(TAG, "链接文案发送失败")
            }
        }
        return sent
    }

    /** 仅文案转发：只发送动态文案文字，不发链接。 */
    fun sendLinkText(snapshot: SnsSnapshot, recipients: List<String>): Boolean {
        val text = snapshot.caption.trim()
        if (text.isEmpty() || recipients.isEmpty()) return false
        var sent = false
        for (target in recipients) {
            if (sendTextEvent(target, text)) sent = true
        }
        return sent
    }

    /** 链接卡片应用消息：封面、标题、副标题与底部来源。 */
    private fun linkCardXml(snapshot: SnsSnapshot, url: String): String {
        val title = escapeXml(sanitizeXml(snapshot.title.ifBlank { url }))
        val desc = escapeXml(sanitizeXml(snapshot.desc))
        val rawCover = snapshot.coverUrl.trim()
        val cover = escapeXml(sanitizeXml(
                if (rawCover.startsWith("http://")) "https://" + rawCover.removePrefix("http://") else rawCover))
        val appId = escapeXml(sanitizeXml(snapshot.appId))
        val appName = escapeXml(sanitizeXml(snapshot.appName))
        val link = escapeXml(url)
        return buildString {
            append("<msg><appmsg appid=\"").append(appId).append("\" sdkver=\"0\">")
            append("<title>").append(title).append("</title>")
            append("<des>").append(desc).append("</des>")
            append("<action>view</action><type>5</type><showtype>0</showtype>")
            append("<content></content><url>").append(link).append("</url>")
            append("<lowurl>").append(link).append("</lowurl>")
            append("<dataurl></dataurl><lowdataurl></lowdataurl>")
            append("<recorditem><![CDATA[]]></recorditem><thumburl>").append(cover).append("</thumburl>")
            append("<extinfo></extinfo>")
            append("<sourceusername></sourceusername><sourcedisplayname>").append(appName).append("</sourcedisplayname>")
            append("<commenturl></commenturl>")
            append("<appattach><totallen>0</totallen><attachid></attachid><fileext></fileext></appattach>")
            append("</appmsg>")
            if (appId.isNotEmpty() || appName.isNotEmpty()) {
                append("<appinfo><version>1</version><appid>").append(appId).append("</appid>")
                append("<appname>").append(appName).append("</appname></appinfo>")
            }
            append("</msg>")
        }
    }

    private fun sanitizeXml(value: String): String = buildString(value.length) {
        for (char in value) {
            if (char == '\n' || char == '\r' || char == '\t' || char >= ' ') append(char)
        }
    }

    private fun escapeXml(value: String): String = value
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")

    private fun sendTextEvent(target: String, text: String): Boolean {
        val event = runCatching {
            Class.forName("com.tencent.mm.autogen.events.SendMsgEvent", false, loader)
                .getDeclaredConstructor().newInstance()
        }.getOrNull() ?: return false
        val args = readField(event, field(event.javaClass, "g")) ?: return false
        val filled = setNamedField(args, "a", target) &&
                setNamedField(args, "b", text) &&
                setNamedField(args, "c", 1) &&
                setNamedField(args, "d", 0)
        if (!filled) return false
        val dispatch = findNoArgMethod(event.javaClass) { it.name == "e" } ?: return false
        return runCatching { dispatch.invoke(event) as? Boolean ?: false }.getOrDefault(false)
    }

    private fun finderCardForward(snapshot: SnsSnapshot): Map<String, Any>? {
        val content = snapshot.nativeContentObj ?: return null
        val share = readField(content, field(content.javaClass, "o")) ?: return null
        val builder = finderCardXml ?: return null
        val parameter = builder.parameterTypes.singleOrNull() ?: return null
        if (!parameter.isInstance(share)) return null
        val built = runCatching {
            val receiver = if (Modifier.isStatic(builder.modifiers)) null else singleton(builder.declaringClass)
            builder.invoke(receiver, share)
        }.getOrNull() ?: return null
        val xml = serializeAppMessage(built) ?: return null
        if (!xml.contains("<msg>")) return null
        return nativeCardExtras(xml, 18) + mapOf(
                "Retr_finder_in_stream" to true,
                "scene_from" to 0x14,
                "ForwardParams_ReportFromScene" to 14
        )
    }

    private fun musicCardForward(snapshot: SnsSnapshot): Map<String, Any>? {
        val url = snapshot.contentUrl.ifBlank { snapshot.link }.trim()
        if (!isHttpUrl(url)) return null
        val xs4 = musicShareObject(snapshot) ?: return null
        val cover = xs4String(xs4, 16).ifBlank { snapshot.coverUrl }
        val message = newAppMessage(0x5c) ?: return null
        val title = xs4String(xs4, 14).ifBlank { snapshot.title }.ifBlank { url }
        val singer = xs4String(xs4, 4).ifBlank { snapshot.desc }
        setNamedField(message, "f", title)
        if (singer.isNotBlank()) setNamedField(message, "g", singer)
        setNamedField(message, "d", "")
        setNamedField(message, "k", url)
        setNamedField(message, "W", snapshot.musicDataUrl.ifBlank { url })
        val plugin = newMusicPlugin(xs4, cover) ?: return null
        if (!attachAppPlugin(message, plugin)) return null
        val xml = serializeAppMessage(message) ?: run {
            XLog.w(TAG, "音乐卡片序列化失败")
            return null
        }
        if (!xml.contains("<msg>")) {
            XLog.w(TAG, "音乐卡片缺少消息节点")
            return null
        }
        if (!xml.contains("<musicShareItem>")) {
            XLog.w(TAG, "音乐卡片缺少插件节点")
            return null
        }
        val extras = HashMap<String, Any>(nativeCardExtras(xml, 2))
        extras["ForwardParams_ReportFromScene"] = 0x13
        extras["ForwardParams_EnableContentClick"] = false
        if (isHttpUrl(cover)) extras["Retr_Msg_thumb_url"] = cover
        return extras
    }

    private fun nativeCardExtras(xml: String, msgType: Int): Map<String, Any> = linkedMapOf(
            "Retr_Msg_Type" to msgType,
            "Retr_Msg_content" to xml,
            "Multi_Retr" to true,
            "Retr_go_to_chattingUI" to false,
            "Retr_show_success_tips" to true
    )

    private fun newAppMessage(type: Int): Any? {
        val clazz = appmsgXml?.parameterTypes?.getOrNull(0) ?: return null
        val message = runCatching { clazz.getDeclaredConstructor().newInstance() }.getOrNull() ?: return null
        if (!setNamedField(message, "i", type)) return null
        return message
    }

    private fun serializeAppMessage(message: Any): String? {
        val serializer = appmsgXml ?: return null
        val types = serializer.parameterTypes
        if (types.size != 3 || !types[0].isInstance(message)) return null
        return runCatching { serializer.invoke(null, message, null, null) as? String }.getOrNull()
    }

    private fun newMusicPlugin(xs4: Any, cover: String): Any? {
        val pluginBase = appmsgXml?.parameterTypes?.getOrNull(2) ?: return null
        val pluginClass = musicPluginClass ?: return null
        if (!pluginBase.isAssignableFrom(pluginClass)) return null
        val plugin = runCatching { pluginClass.getDeclaredConstructor().newInstance() }.getOrNull() ?: return null
        val albumCover = xs4String(xs4, 16).ifBlank { cover }
        val fields = linkedMapOf<String, Any>(
                "b" to albumCover,
                "c" to xs4String(xs4, 15),
                "d" to xs4String(xs4, 0),
                "e" to xs4String(xs4, 1),
                "g" to xs4String(xs4, 3),
                "o" to xs4String(xs4, 12),
                "p" to xs4String(xs4, 11),
                "q" to xs4String(xs4, 17),
                "n" to xs4Int(xs4, 10),
                "h" to xs4String(xs4, 4),
                "i" to xs4String(xs4, 5),
                "l" to xs4String(xs4, 9),
                "j" to xs4String(xs4, 7),
                "k" to xs4Long(xs4, 8).toString(),
                "f" to albumCover,
                "m" to xs4String(xs4, 6),
                "r" to xs4Int(xs4, 18),
                "s" to xs4String(xs4, 19),
                "t" to xs4String(xs4, 20),
                "u" to ""
        )
        for ((name, value) in fields) setNamedField(plugin, name, value)
        return plugin
    }

    private fun attachAppPlugin(message: Any, plugin: Any): Boolean {
        val method = findSingleArgMethod(message.javaClass, "f", plugin.javaClass)
        if (method != null) {
            return runCatching {
                method.invoke(message, plugin)
                true
            }.getOrDefault(false)
        }
        val map = instanceFields(message.javaClass)
                .firstOrNull { Map::class.java.isAssignableFrom(it.type) }
                ?.let { readField(message, it) as? MutableMap<Any?, Any?> } ?: return false
        return runCatching {
            map[plugin.javaClass] = plugin
            true
        }.getOrDefault(false)
    }

    private fun findSingleArgMethod(clazz: Class<*>, name: String, arg: Class<*>): Method? {
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            current.declaredMethods.firstOrNull {
                it.name == name && it.parameterTypes.size == 1 &&
                        it.parameterTypes[0].isAssignableFrom(arg) && it.returnType == Void.TYPE
            }?.let {
                it.isAccessible = true
                return it
            }
            current = current.superclass
        }
        return null
    }

    private fun setNamedField(target: Any, name: String, value: Any?): Boolean {
        val field = field(target.javaClass, name) ?: return false
        return writeField(field, target, value)
    }

    /** 链接卡片分享到朋友圈：以链接 widget 参数预填编辑器。 */
    fun startLinkCardEditor(activity: Activity, snapshot: SnsSnapshot): Boolean {
        val url = snapshot.contentUrl.ifBlank { snapshot.link }.trim()
        if (!isHttpUrl(url)) return false
        val intent = cardEditorIntent(activity)
        intent.putExtra("Ksnsupload_type", 1)
        intent.putExtra("Ksnsupload_link", url)
        intent.putExtra("Ksnsupload_title", snapshot.title.ifBlank { url })
        if (snapshot.desc.isNotBlank()) intent.putExtra("ksnsupload_link_desc", snapshot.desc)
        val coverBytes = cardCoverBytes(snapshot)
        if (coverBytes != null) intent.putExtra("Ksnsupload_imgbuf", coverBytes)
        if (isHttpUrl(snapshot.coverUrl)) intent.putExtra("Ksnsupload_imgurl", snapshot.coverUrl)
        intent.putExtra("Ksnsupload_width", 0x280)
        intent.putExtra("Ksnsupload_height", 0x280)
        intent.putExtra("Ksnsupload_source", 4)
        intent.putExtra("sns_upload_is_show_dialog", true)
        intent.putExtra("ShareUrlOpen", url)
        intent.putExtra("ShareUrlOriginal", url)
        if (snapshot.caption.isNotBlank()) intent.putExtra("Kdescription", snapshot.caption)
        activity.startActivity(intent)
        return true
    }

    /** 视频号卡片分享到朋友圈：以宿主序列化的 finderFeed XML 预填编辑器。 */
    fun startFinderCardEditor(activity: Activity, snapshot: SnsSnapshot): Boolean {
        val xml = serializeFinderFeed(snapshot) ?: return false
        val content = snapshot.nativeContentObj ?: return false
        val share = readField(content, field(content.javaClass, "o")) ?: return false
        val type = when {
            xs4Int(share, 25) and 4 != 0 -> 38
            xs4Int(share, 31) == 2 -> 45
            else -> 17
        }
        val link = xs4String(share, 0)
        val intent = cardEditorIntent(activity)
        intent.putExtra("Ksnsupload_type", type)
        intent.putExtra("ksnsupload_finder_object_xml", xml)
        if (link.isNotBlank()) intent.putExtra("Ksnsupload_link", link)
        if (type == 45) {
            val title = runCatching { appContext.getString(0x7f103d79) }.getOrNull()
                    ?.takeIf { it.isNotBlank() } ?: snapshot.title
            if (title.isNotBlank()) intent.putExtra("Ksnsupload_title", title)
        }
        intent.putExtra("need_result", true)
        intent.putExtra("sns_upload_is_show_dialog", true)
        if (snapshot.caption.isNotBlank()) intent.putExtra("Kdescription", snapshot.caption)
        activity.startActivity(intent)
        return true
    }

    private fun serializeFinderFeed(snapshot: SnsSnapshot): String? {
        val content = snapshot.nativeContentObj ?: return null
        val share = readField(content, field(content.javaClass, "o")) ?: return null
        val serializer = finderFeedSerializer ?: return null
        if (serializer.parameterTypes.singleOrNull()?.isInstance(share) != true) return null
        return runCatching { serializer.invoke(null, share) as? String }.getOrNull()
                ?.takeIf { it.contains("<finderFeed>") }
    }

    private fun singleton(clazz: Class<*>): Any? {
        for (field in clazz.declaredFields) {
            if (!Modifier.isStatic(field.modifiers) || !clazz.isAssignableFrom(field.type)) continue
            field.isAccessible = true
            val value = field.get(null) ?: continue
            if (clazz.isInstance(value)) return value
        }
        return null
    }

    /** 音乐卡片预填朋友圈编辑页，封面只引用远程地址。 */
    fun startMusicCardEditor(activity: Activity, snapshot: SnsSnapshot): Boolean {
        val url = snapshot.contentUrl.ifBlank { snapshot.link }.trim()
        if (!isHttpUrl(url)) return false
        val xs4 = musicShareObject(snapshot)
        val albumCoverUrl = xs4String(xs4, 16).ifBlank { snapshot.coverUrl }
        val timeline = musicTimeline(url, xs4, snapshot, albumCoverUrl) ?: return false
        val shareXml = xs4?.let {
            runCatching { musicShareXml?.invoke(null, it) as? String }.getOrNull()
                    ?.takeIf { text -> text.contains("<musicShareItem>") }
        }
        val intent = cardEditorIntent(activity)
        intent.putExtra("Ksnsupload_timeline", timeline)
        if (isHttpUrl(albumCoverUrl)) intent.putExtra("music_mv_cover_url", albumCoverUrl)
        val listenId = xs4String(xs4, 20)
        if (listenId.isNotBlank()) intent.putExtra("Ksnsupload_musicid", listenId)
        val appName = runCatching { appContext.getString(0x7f1012cd) }.getOrNull()
                ?.takeIf { it.isNotBlank() } ?: "微信"
        intent.putExtra("Ksnsupload_appname", appName)
        if (!shareXml.isNullOrBlank()) intent.putExtra("Ksnsupload_music_share_object_xml", shareXml)
        intent.putExtra("Ksnsupload_type", 0x25)
        intent.putExtra("need_result", true)
        intent.putExtra("Ksnsupload_source", 1)
        if (snapshot.caption.isNotBlank()) intent.putExtra("Kdescription", snapshot.caption)
        activity.startActivity(intent)
        return true
    }

    private fun musicTimeline(url: String, xs4: Any?, snapshot: SnsSnapshot, albumCoverUrl: String): Bundle? {
        val music = runCatching {
            val clazz = Class.forName("com.tencent.mm.opensdk.modelmsg.WXMusicVideoObject", false, loader)
            clazz.getDeclaredConstructor().newInstance()
        }.getOrNull() ?: return null
        setNamedField(music, "musicUrl", url)
        setNamedField(music, "musicDataUrl", snapshot.musicDataUrl.ifBlank { url })
        val singer = if (xs4 != null) xs4String(xs4, 4) else ""
        setNamedField(music, "singerName", singer)
        val lyric = xs4?.let { xs4String(it, 15) }?.takeIf { it.isNotEmpty() }
        setNamedField(music, "songLyric", lyric)
        setNamedField(music, "albumName", xs4?.let { xs4String(it, 5) } ?: "")
        setNamedField(music, "musicGenre", xs4?.let { xs4String(it, 7) } ?: "")
        setNamedField(music, "issueDate", xs4?.let { xs4Long(it, 8) } ?: 0L)
        setNamedField(music, "identification", xs4?.let { xs4String(it, 9) } ?: "")
        setNamedField(music, "duration", xs4?.let { xs4Int(it, 10) } ?: 0)
        val vip = runCatching {
            Class.forName("com.tencent.mm.opensdk.modelmsg.WXMusicVipInfo", false, loader)
                    .getDeclaredConstructor().newInstance()
        }.getOrNull()
        if (vip != null) {
            setNamedField(vip, "musicId", xs4?.let { xs4String(it, 11) } ?: "")
            setNamedField(music, "musicVipInfo", vip)
        }
        val media = runCatching {
            Class.forName("com.tencent.mm.opensdk.modelmsg.WXMediaMessage", false, loader)
                    .getDeclaredConstructor().newInstance()
        }.getOrNull() ?: return null
        setNamedField(media, "mediaObject", music)
        setNamedField(media, "title", xs4String(xs4, 14).ifBlank { snapshot.title })
        setNamedField(media, "description", singer)
        setNamedField(media, "thumbData", null)
        setNamedField(media, "messageExt", xs4?.let { xs4String(it, 6) } ?: "")
        val reqClass = runCatching {
            Class.forName("com.tencent.mm.opensdk.modelmsg.SendMessageToWX\$Req", false, loader)
        }.getOrNull() ?: return null
        val req = runCatching { reqClass.getDeclaredConstructor().newInstance() }.getOrNull() ?: return null
        setNamedField(req, "message", media)
        val bundle = Bundle()
        val converted = runCatching {
            reqClass.getMethod("toBundle", Bundle::class.java).apply { isAccessible = true }.invoke(req, bundle)
            true
        }.getOrDefault(false)
        return bundle.takeIf { converted }
    }

    private fun musicShareObject(snapshot: SnsSnapshot): Any? {
        val serializer = musicShareXml ?: return null
        val xs4Type = serializer.parameterTypes.singleOrNull() ?: return null
        val native = snapshot.nativeContentObj ?: return null
        return instanceFields(native.javaClass)
                .firstOrNull { xs4Type.isAssignableFrom(it.type) }
                ?.let { readField(native, it) }
                ?.takeIf { xs4Type.isInstance(it) }
    }

    private fun xs4Method(xs4: Any, name: String): Method? {
        var current: Class<*>? = xs4.javaClass
        while (current != null && current != Any::class.java) {
            current.declaredMethods.firstOrNull {
                it.name == name && it.parameterTypes.contentEquals(arrayOf(Integer.TYPE))
            }?.let {
                it.isAccessible = true
                return it
            }
            current = current.superclass
        }
        return null
    }

    private fun xs4String(xs4: Any?, index: Int): String =
            runCatching { xs4?.let { xs4Method(it, "getString")?.invoke(it, index) as? String } }.getOrNull().orEmpty()

    private fun xs4Long(xs4: Any?, index: Int): Long =
            runCatching { xs4?.let { xs4Method(it, "getLong")?.invoke(it, index) as? Long } }.getOrNull() ?: 0L

    private fun xs4Int(xs4: Any?, index: Int): Int =
            runCatching { xs4?.let { xs4Method(it, "getInteger")?.invoke(it, index) as? Int } }.getOrNull() ?: 0

    private fun buildMediaItems(images: List<PreparedImage>): ArrayList<Parcelable> {
        val imageClass = Class.forName(GALLERY_IMAGE_ITEM, false, loader)
        val liveClass = Class.forName(GALLERY_LIVE_ITEM, false, loader)
        val imageCtor = imageClass.getDeclaredConstructor(
                java.lang.Long.TYPE, String::class.java, String::class.java, String::class.java
        ).apply { isAccessible = true }
        val liveCtor = liveClass.getDeclaredConstructor(
                java.lang.Long.TYPE, String::class.java, String::class.java, String::class.java
        ).apply { isAccessible = true }
        val items = ArrayList<Parcelable>(images.size)
        for (image in images) {
            val item: Any? = if (image.isLivePhoto) {
                liveCtor.newInstance(0L, image.liveVideoPath, image.imagePath, MIME_IMAGE).also { live ->
                    check(writeLabeledInt(live, "videoDuration=", image.durationMs) &&
                            writeLabeledInt(live, "videoWidth=", image.width) &&
                            writeLabeledInt(live, "videoHeight=", image.height) &&
                            writeLabeledInt(live, "videoSize=", image.sizeBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()) &&
                            writeLabeledLong(live, "coverTimeStampMs=", image.coverTimeMs) &&
                            writeLabeledInt(live, "isParsedVideo=", 1)) {
                        "实况编辑项不兼容，未降为静态图片"
                    }
                }
            } else {
                imageCtor.newInstance(0L, image.imagePath, image.imagePath, MIME_IMAGE)
            }
            items.add(item as? Parcelable ?: throw IllegalStateException("构造朋友圈编辑项失败"))
        }
        return items
    }

    private fun writeLabeledInt(target: Any, label: String, value: Int): Boolean {
        val sentinel = 1_357_911
        for (field in instanceFields(target.javaClass).filter { !Modifier.isStatic(it.modifiers) && it.type == Integer.TYPE }) {
            val old = readField(target, field) as? Int ?: continue
            if (!writeField(field, target, sentinel)) continue
            val matched = runCatching { target.toString().contains("$label$sentinel") }.getOrDefault(false)
            writeField(field, target, old)
            if (matched) return writeField(field, target, value)
        }
        return false
    }

    private fun writeLabeledLong(target: Any, label: String, value: Long): Boolean {
        val sentinel = 1_357_911_246_813L
        for (field in instanceFields(target.javaClass).filter { !Modifier.isStatic(it.modifiers) && it.type == java.lang.Long.TYPE }) {
            val old = readField(target, field) as? Long ?: continue
            if (!writeField(field, target, sentinel)) continue
            val matched = runCatching { target.toString().contains("$label$sentinel") }.getOrDefault(false)
            writeField(field, target, old)
            if (matched) return writeField(field, target, value)
        }
        return false
    }

    private fun timelineOf(info: Any?): Any? {
        if (info == null) return null
        val getter = findNoArgMethod(info.javaClass) { it.returnType.name == TIMELINE_CLASS }
        if (getter != null) {
            try {
                getter.invoke(info)?.let { return it }
            } catch (_: Throwable) {
            }
        }
        for (name in arrayOf("getTimeLine", "getTimeline")) {
            val method = findNoArgMethod(info.javaClass) { it.name == name }
            if (method != null) {
                try {
                    method.invoke(info)?.let { if (it.javaClass.name == TIMELINE_CLASS) return it }
                } catch (_: Throwable) {
                }
            }
        }
        return null
    }

    private fun findTimeline(source: Any?, visited: MutableSet<Any>, depth: Int): Any? {
        if (source == null || depth > MAX_RESOLVE_DEPTH || !visited.add(source)) return null
        if (source.javaClass.name == TIMELINE_CLASS) return source
        when (source) {
            is Array<*> -> {
                for (item in source) findTimeline(item, visited, depth + 1)?.let { return it }
                return null
            }
            is Collection<*> -> {
                for (item in source) findTimeline(item, visited, depth + 1)?.let { return it }
                return null
            }
            is android.view.View -> return findTimeline(source.tag, visited, depth + 1)
        }
        val className = source.javaClass.name
        if (className.startsWith("java.") || className.startsWith("android.")) return null
        findNoArgMethod(source.javaClass) { it.returnType.name == TIMELINE_CLASS }?.let { method ->
            try {
                method.invoke(source)?.let { return it }
            } catch (_: Throwable) {
            }
        }
        for (field in instanceFields(source.javaClass)) {
            val value = readField(source, field) ?: continue
            findTimeline(value, visited, depth + 1)?.let { return it }
        }
        return null
    }

    private fun invokeOnMain(action: () -> Boolean): Boolean {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return action()
        val task = FutureTask(action)
        if (!mainHandler.post(task)) return false
        return try {
            task.get(INVOKE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            throw IllegalStateException("发起朋友圈下载请求超时")
        } finally {
            mainHandler.removeCallbacks(task)
            task.cancel(false)
        }
    }

    private fun videoMeta(path: String): VideoMeta? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(path)
            val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            VideoMeta(duration, width, height)
        } catch (_: Throwable) {
            null
        } finally {
            try {
                retriever.release()
            } catch (_: Throwable) {
            }
        }
    }

    private fun isUsableImage(path: String): Boolean {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, options)
        return options.outWidth > 0 && options.outHeight > 0
    }

    private fun isUsableVideo(path: String): Boolean {
        val meta = videoMeta(path) ?: return false
        return meta.durationMs > 0L && meta.width > 0 && meta.height > 0
    }

    private fun checkCanceled(canceled: AtomicBoolean) {
        if (canceled.get()) throw InterruptedException("已取消")
    }

    private fun delete(path: String) {
        try {
            File(path).delete()
        } catch (_: Throwable) {
        }
    }

    private fun accessible(method: Method?): Method? {
        if (method != null) {
            try {
                method.isAccessible = true
            } catch (_: Throwable) {
            }
        }
        return method
    }

    private fun newIdentitySet(): MutableSet<Any> = Collections.newSetFromMap(IdentityHashMap())

    private fun instanceFields(clazz: Class<*>): List<Field> {
        val result = ArrayList<Field>()
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            for (field in current.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.isSynthetic) continue
                result.add(field)
            }
            current = current.superclass
        }
        return result
    }

    private fun field(clazz: Class<*>, name: String): Field? {
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            try {
                return current.getDeclaredField(name).also { it.isAccessible = true }
            } catch (_: Throwable) {
                current = current.superclass
            }
        }
        return null
    }

    private fun readField(target: Any?, field: Field?): Any? {
        if (field == null) return null
        return try {
            field.isAccessible = true
            field.get(target)
        } catch (_: Throwable) {
            null
        }
    }

    private fun writeField(field: Field, target: Any, value: Any?): Boolean = try {
        field.isAccessible = true
        field.set(target, value)
        true
    } catch (_: Throwable) {
        false
    }

    private fun staticField(clazz: Class<*>, name: String): Any? = try {
        val field = clazz.getDeclaredField(name).apply { isAccessible = true }
        if (Modifier.isStatic(field.modifiers)) field.get(null) else null
    } catch (_: Throwable) {
        null
    }

    private fun findNoArgMethod(clazz: Class<*>, accept: (Method) -> Boolean): Method? {
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            for (method in current.declaredMethods) {
                if (Modifier.isStatic(method.modifiers) || method.parameterTypes.isNotEmpty()) continue
                if (!accept(method)) continue
                return accessible(method)
            }
            current = current.superclass
        }
        return null
    }

    private fun findMethod(clazz: Class<*>, name: String, vararg params: Class<*>): Method? {
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            try {
                return current.getDeclaredMethod(name, *params).also { it.isAccessible = true }
            } catch (_: Throwable) {
                current = current.superclass
            }
        }
        return null
    }

    private fun isHttpUrl(value: String): Boolean =
            value.startsWith("https://", true) || value.startsWith("http://", true)

    private data class VideoMeta(val durationMs: Long, val width: Int, val height: Int)

    private companion object {
        const val SNS_UPLOAD_UI = "com.tencent.mm.plugin.sns.ui.SnsUploadUI"
        const val TIMELINE_CLASS = "com.tencent.mm.protocal.protobuf.TimeLineObject"
        const val GALLERY_IMAGE_ITEM = "com.tencent.mm.plugin.gallery.model.GalleryItem\$ImageMediaItem"
        const val GALLERY_LIVE_ITEM = "com.tencent.mm.plugin.gallery.model.GalleryItem\$LivePhotoMediaItem"
        const val MIME_IMAGE = "image/jpeg"
        const val LIVE_PHOTO_REQUEST_CODE = 6
        const val MAX_IMAGES = 9
        const val MAX_IMAGE_BYTES = 40L * 1024L * 1024L
        const val MAX_VIDEO_BYTES = 512L * 1024L * 1024L
        const val ORIGINAL_IMAGE_DOWNLOAD_TYPE = 2
        const val VIDEO_DOWNLOAD_TYPE = 1
        const val VIDEO_SOURCE_SCENE = 31
        const val IMAGE_TIMEOUT_MS = 60_000L
        const val VIDEO_TIMEOUT_MS = 90_000L
        const val POLL_INTERVAL_MS = 500L
        const val INVOKE_TIMEOUT_MS = 5_000L
        const val MAX_RESOLVE_DEPTH = 5
    }
}
