package com.x.compat

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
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
        val media: List<SnsMedia>
) {
    val isLive: Boolean get() = type == LIVE_PHOTO || isImage && media.any { it.liveVideo != null }
    val isImage: Boolean get() = type == IMAGE || type == LIVE_PHOTO
    val isVideo: Boolean get() = type == VIDEO || type == VIDEO_ALT
    val unsupported: Boolean get() = type in UNSUPPORTED_TYPES
    val hasMedia: Boolean get() = (isImage || isVideo) && media.isNotEmpty()

    companion object {
        const val IMAGE = 1
        const val VIDEO = 5
        const val VIDEO_ALT = 15
        const val LIVE_PHOTO = 54
        val UNSUPPORTED_TYPES = setOf(3, 4, 42, 47, 14, 18, 19, 28, 36)
    }
}

/** 朋友圈媒体对象。 */
internal data class SnsMedia(
        val id: String,
        val type: Int,
        val native: Any?,
        val liveVideo: SnsMedia? = null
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
        return SnsMedia(id, type, media, live)
    }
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
    private val snsStringId: Method? by lazy { accessible(context.target("sns_string_id")) }
    private val cdnMediaId: Method? by lazy { accessible(context.target("sns_video_cdn_media_id")) }

    /** 解析动态：优先读 SnsInfo 的 TimeLineObject，解析不到时沿视图对象图查找。 */
    fun snapshot(info: Any?, anchor: Any?): SnsSnapshot? {
        val timeline = timelineOf(info) ?: findTimeline(anchor, newIdentitySet(), 0) ?: return null
        val base = snapshotFromTimeline(timeline) ?: return null
        if (base.id.isNotBlank() || info == null) return base
        val stringId = try {
            (snsStringId?.invoke(null, info) as? String)?.trim().orEmpty()
        } catch (_: Throwable) {
            ""
        }
        return if (stringId.isEmpty()) base else base.copy(id = stringId)
    }

    /** 动态是否具备可转发内容。 */
    fun unsupportedReason(snapshot: SnsSnapshot): String? = when {
        snapshot.unsupported -> "该类型暂不支持转发"
        snapshot.isImage && snapshot.media.isEmpty() -> "未找到朋友圈图片"
        snapshot.isVideo && snapshot.media.isEmpty() -> "未找到朋友圈视频"
        !snapshot.hasMedia && snapshot.text.isBlank() -> "这条动态没有可转发的内容"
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
            runCatching { retriever.release() }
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
            for (file in created) runCatching { file.delete() }
            created.clear()
        }
    }

    /** 启动朋友圈编辑页，交给用户确认发布。 */
    fun startEditor(activity: Activity, prepared: PreparedForward, text: String, withMedia: Boolean) {
        val intent = Intent()
        intent.setClassName(activity.packageName, SNS_UPLOAD_UI)
        if (!withMedia) {
            intent.putExtra("Ksnsupload_type", 9)
            intent.putExtra("Kdescription", text)
            activity.startActivity(intent)
            return
        }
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

    private fun snapshotFromTimeline(timeline: Any): SnsSnapshot? {
        val contentObj = readField(timeline, field(timeline.javaClass, "ContentObj"))
        val type = intOf(contentObj?.let { readField(it, field(it.javaClass, "e")) }) ?: 0
        val desc = (readField(timeline, field(timeline.javaClass, "ContentDesc")) as? String).orEmpty()
        val id = (readField(timeline, field(timeline.javaClass, "Id")) as? String)?.trim().orEmpty()
        val media = if (contentObj != null) {
            firstMediaCollection(contentObj).map { SnsMomentMediaParser.parse(it, type) }
        } else {
            emptyList()
        }
        val fallbackText = if (desc.isBlank() && !snapshotTypeUsesMedia(type) && contentObj != null) {
            directStringValues(contentObj)
                    .filter { it.isNotBlank() && !isHttpUrl(it) }
                    .distinct()
                    .joinToString("\n")
        } else {
            desc
        }
        if (fallbackText.isBlank() && media.isEmpty()) return null
        return SnsSnapshot(id, fallbackText, type, media)
    }

    private fun snapshotTypeUsesMedia(type: Int): Boolean = type == SnsSnapshot.IMAGE || type == SnsSnapshot.LIVE_PHOTO ||
            type == SnsSnapshot.VIDEO || type == SnsSnapshot.VIDEO_ALT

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
                fields.any { it.type == Integer.TYPE || it.type == Integer::class.java }
    }

    private fun directStringValues(source: Any): List<String> =
            instanceFields(source.javaClass).mapNotNull { field ->
                if (field.type != String::class.java) null
                else (readField(source, field) as? String)?.trim()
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
            runCatching { retriever.release() }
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
        runCatching { File(path).delete() }
    }

    private fun accessible(method: Method?): Method? {
        if (method != null) runCatching { method.isAccessible = true }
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

    private fun intOf(value: Any?): Int? = (value as? Number)?.toInt()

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
