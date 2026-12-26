package com.x.feature.wechat

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import com.x.adapt.wechat.WeChatSymbols
import com.x.core.Reflect
import com.x.core.XLog
import com.x.diagnostics.FeatureCapability
import com.x.feature.Feature
import com.x.feature.FeatureContext
import com.x.feature.FeatureRuntime
import com.x.host.SelfAccount
import com.x.ui.SettingsOverlay
import io.github.libxposed.api.XposedInterface
import java.io.File
import java.io.FileOutputStream
import java.lang.reflect.Method
import java.lang.reflect.Modifier

private const val TAG = "X/ScheduledSend"
private const val WECHAT_LAUNCHER = "com.tencent.mm.ui.LauncherUI"

/** 定时发送：到点把文字和附件发送到指定会话。 */
class ScheduledSendFeature : Feature {

    override val spec = WeChatFeatures.SCHEDULED_SEND

    private var runtimeRef: ScheduledSendRuntime? = null

    internal companion object {
        fun current(): ScheduledSendRuntime? =
                (FeatureRuntime.find(WeChatFeatures.SCHEDULED_SEND.id) as? ScheduledSendFeature)?.runtimeRef
    }

    override fun install(context: FeatureContext) {
        val app = context.appContext
        if (app == null) {
            context.markPureRegistration()
            XLog.w(TAG, "缺少宿主上下文，定时发送未就绪")
            FeatureCapability.runtimeFailure(spec.id, "缺少宿主上下文", required = true)
            return
        }
        FeatureCapability.clearRuntime(spec.id, "缺少宿主上下文")
        requireNotNull(context.targetClass("ai_text_scene")) { "文本发送场景未解析" }
        val image = requireNotNull(context.target("scheduled_send_image")) { "图片发送接口未解析" }
        val video = requireNotNull(context.target("scheduled_send_video")) { "视频发送接口未解析" }
        val file = requireNotNull(context.target("scheduled_send_file")) { "文件发送接口未解析" }
        val host = WeChatScheduledSendHost(context, app, image, video, file)
        val notifier = ScheduledSendNotifier(app, ScheduledSendNotifier.contentIntent(app))
        val runtime = ScheduledSendRuntime(
                appContext = app,
                config = context.config,
                account = { SelfAccount.wxid(app) },
                store = { owner -> context.dataPreferences("scheduled_send:$owner") },
                host = host,
                notifier = notifier
        )
        runtimeRef = runtime
        val releases = ArrayList<() -> Unit>()
        val queueReady = WeChatNetQueue.install(context)
        if (!queueReady) FeatureCapability.runtimeFailure(spec.id, "定时发送队列未就绪")
        else FeatureCapability.clearRuntime(spec.id, "定时发送队列")
        runCatching { WeChatTextChannel.install(context) }.onFailure { WeChatTextChannel.logInstallFailure(it) }
        releases += SelfAccount.observe(app) { runtime.onHostEvent() }
        releases += WeChatNetQueue.observe { runtime.onHostEvent() }
        installLauncherHooks(context, runtime)
        context.hooks.onRollback {
            if (runtimeRef === runtime) runtimeRef = null
            releases.forEach { release -> runCatching { release() } }
            runtime.close()
        }
        runtime.start()
        FeatureCapability.clearRuntime(spec.id, "定时发送失败")
        XLog.d(TAG, "定时发送已接管")
    }

    override fun onConfigChanged(featureId: String, enabled: Boolean) {
        runtimeRef?.onConfigChanged()
    }

    private fun installLauncherHooks(context: FeatureContext, runtime: ScheduledSendRuntime) {
        val launcher = runCatching { Class.forName(WECHAT_LAUNCHER, false, context.loader) }.getOrNull() ?: return
        val onCreate = Reflect.methodUp(launcher, "onCreate", android.os.Bundle::class.java)
        if (onCreate != null) {
            context.hooks.hook(onCreate, XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                val activity = chain.getThisObject() as? Activity
                if (activity != null) {
                    runtime.onHostEvent()
                    openFromIntent(activity)
                }
                result
            }, "x.scheduled_send.launcher.create")
        }
        val onNewIntent = Reflect.methodUp(launcher, "onNewIntent", Intent::class.java)
        if (onNewIntent != null) {
            context.hooks.hook(onNewIntent, XposedInterface.Hooker { chain ->
                val activity = chain.getThisObject() as? Activity
                val incoming = chain.getArgs().getOrNull(0) as? Intent
                val result = chain.proceed()
                if (activity != null) {
                    runtime.onHostEvent()
                    openFromIntent(activity, incoming)
                }
                result
            }, "x.scheduled_send.launcher.new")
        }
    }

    private fun openFromIntent(activity: Activity, incoming: Intent? = null) {
        val intent = incoming ?: activity.intent ?: return
        val open = runCatching {
            intent.getBooleanExtra(ScheduledSendRuntime.EXTRA_OPEN, false)
        }.getOrDefault(false)
        val alarm = runCatching {
            intent.getBooleanExtra(ScheduledSendRuntime.EXTRA_ALARM, false)
        }.getOrDefault(false)
        if (!open && !alarm) return
        intent.removeExtra(ScheduledSendRuntime.EXTRA_OPEN)
        intent.removeExtra(ScheduledSendRuntime.EXTRA_ALARM)
        runCatching {
            activity.intent?.removeExtra(ScheduledSendRuntime.EXTRA_OPEN)
            activity.intent?.removeExtra(ScheduledSendRuntime.EXTRA_ALARM)
        }
        if (!open) return
        val decor = activity.window?.decorView ?: return
        fun attempt(delay: Long, remaining: Int) {
            decor.postDelayed({
                if (activity.isFinishing || activity.isDestroyed) return@postDelayed
                if (decor.isAttachedToWindow || remaining <= 0) {
                    SettingsOverlay.showFeature(activity, WeChatFeatures.SCHEDULED_SEND.id)
                } else {
                    attempt(200L, remaining - 1)
                }
            }, delay)
        }
        attempt(200L, 15)
    }
}

/** 宿主侧的文字、媒体与文件发送实现。 */
private class WeChatScheduledSendHost(
        private val context: FeatureContext,
        private val app: Context,
        private val imageMethod: Method,
        private val videoMethod: Method,
        private val fileMethod: Method
) : ScheduledSendHost {

    override fun ready(): Boolean = WeChatTextChannel.ready()

    override fun send(
            talker: String,
            segments: List<ScheduledSendLogic.Segment>,
            start: Int,
            onSegments: (Int) -> Unit
    ): Result<String> = VoiceHostSend.onHost {
        val done = ArrayList<String>()
        val ordered = ScheduledSendLogic.ordered(segments)
        val begin = start.coerceIn(0, ordered.size)
        for (segment in ordered.drop(begin)) {
            val outcome = when (segment.kind) {
                ScheduledSendLogic.SegmentKind.TEXT -> sendText(talker, segment.text)
                ScheduledSendLogic.SegmentKind.MEDIA -> {
                    if (isVideoFile(segment.path, segment.name)) sendVideo(talker, segment.path)
                    else sendImage(talker, segment.path)
                }
                ScheduledSendLogic.SegmentKind.FILE -> sendFile(talker, segment.path, segment.name)
            }
            outcome.onSuccess { done.add(it); onSegments(begin + done.size) }.onFailure { error ->
                val total = begin + done.size
                val prefix = if (total == 0) "" else "已发送 $total 项，"
                val reason = error.message ?: "未知原因"
                val ext = segment.name.substringAfterLast('.', "").lowercase().take(16)
                XLog.w(TAG, "发送失败：会话=$talker 类型=${segment.kind.label} ext=$ext 原因=$reason")
                FeatureCapability.runtimeFailure(WeChatFeatures.SCHEDULED_SEND.id, "定时发送失败")
                return@onHost Result.failure(IllegalStateException(prefix + segment.kind.label + "发送失败：" + reason))
            }
        }
        FeatureCapability.clearRuntime(WeChatFeatures.SCHEDULED_SEND.id, "定时发送失败")
        Result.success(if (done.isEmpty()) "已发送" else "已发送 ${done.size} 项")
    }

    private fun sendText(talker: String, text: String): Result<String> {
        if (!WeChatTextChannel.ready()) return failure("文本发送队列尚未就绪")
        val sent = try {
            WeChatTextChannel.send(talker, text)
        } catch (t: Throwable) {
            return failure(human(t))
        }
        return if (sent) Result.success("文字") else failure("文字消息未被发送队列接受")
    }

    private fun sendImage(talker: String, path: String): Result<String> {
        val file = File(path)
        if (!file.isFile || file.length() <= 0L) return failure("图片文件不存在")
        val method = imageMethod
        val target = targetFor(method)
        if (!Reflect.isStatic(method) && target == null) return failure("图片发送服务不可用")
        val params = method.parameterTypes
        val args = Array<Any?>(params.size) { index ->
            imageArg(params[index], index, talker, file.absolutePath)
        }
        XLog.i(TAG, "发送图片：ext=${file.extension.lowercase().take(16)}")
        return invokeVoid(method, target, args, "图片")
    }

    private fun imageArg(type: Class<*>, index: Int, talker: String, path: String): Any? = when {
        index == 0 && Context::class.java.isAssignableFrom(type) -> app
        index == 1 && type == String::class.java -> talker
        index == 2 && type == String::class.java -> path
        type == Integer.TYPE || type == Integer::class.java -> 0
        type == java.lang.Boolean.TYPE || type == java.lang.Boolean::class.java -> false
        type == String::class.java -> ""
        else -> null
    }

    private fun sendVideo(talker: String, path: String): Result<String> {
        val file = File(path)
        if (!file.isFile || file.length() <= 0L) return failure("视频文件不存在")
        val thumb = videoThumb(file) ?: return failure("视频缩略图生成失败")
        val duration = videoDuration(file)
        val method = videoMethod
        val target = targetFor(method)
        if (!Reflect.isStatic(method) && target == null) return failure("视频发送服务不可用")
        val params = method.parameterTypes
        val args = Array<Any?>(params.size) { index ->
            videoArg(params[index], index, talker, file.absolutePath, thumb, duration)
        }
        return invokeVoid(method, target, args, "视频")
    }

    private fun videoArg(
            type: Class<*>, index: Int, talker: String, path: String, thumb: String, duration: Int
    ): Any? = when {
        index == 0 && Context::class.java.isAssignableFrom(type) -> app
        index == 1 && type == String::class.java -> talker
        index == 2 && type == String::class.java -> path
        index == 3 && type == String::class.java -> thumb
        index == 5 && (type == Integer.TYPE || type == Integer::class.java) -> duration
        type == Integer.TYPE || type == Integer::class.java -> 0
        type == java.lang.Boolean.TYPE || type == java.lang.Boolean::class.java -> false
        type == String::class.java -> ""
        else -> null
    }

    private fun videoThumb(file: File): String? {
        val dir = File(app.cacheDir, "x-scheduled-thumb")
        val target = File(dir, "thumb_" + Integer.toHexString(file.absolutePath.hashCode()) + "_" + file.length() + ".jpg")
        if (target.isFile && target.length() > 0L) return target.absolutePath
        if (!dir.isDirectory && !dir.mkdirs()) return null
        val retriever = MediaMetadataRetriever()
        var bitmap: Bitmap? = null
        var out: FileOutputStream? = null
        return try {
            retriever.setDataSource(file.absolutePath)
            bitmap = retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: return null
            out = FileOutputStream(target)
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out)) return null
            out.flush()
            target.absolutePath
        } catch (_: Throwable) {
            target.delete()
            null
        } finally {
            runCatching { out?.close() }
            runCatching { bitmap?.recycle() }
            runCatching { retriever.release() }
        }
    }

    private fun videoDuration(file: File): Int {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val raw = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            val millis = raw?.toLongOrNull() ?: 0L
            if (millis <= 0L) 0 else ((millis + 999L) / 1000L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        } catch (_: Throwable) {
            0
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun sendFile(talker: String, path: String, name: String): Result<String> {
        val file = File(path)
        if (!file.isFile || file.length() <= 0L) return failure("文件不存在")
        val method = fileMethod
        val params = method.parameterTypes
        if (!Reflect.isStatic(method) || params.size != 6) return failure("文件发送接口签名不符")
        val loader = method.declaringClass.classLoader
        val messageClass = params[0]
        val fileObjectClass = Reflect.classOf("com.tencent.mm.opensdk.modelmsg.WXFileObject", loader)
                ?: return failure("文件消息组件不可用")
        val fileObject = createFileObject(fileObjectClass, file.absolutePath) ?: return failure("文件消息创建失败")
        val message = createMediaMessage(messageClass, fileObject) ?: return failure("文件消息创建失败")
        val title = name.ifBlank { file.name }.take(512)
        Reflect.field(messageClass, "title")?.let { Reflect.write(message, it, title) }
        val args = arrayOf<Any?>(message, "", "", talker, 2, null)
        val result = try {
            method.isAccessible = true
            method.invoke(null, *args)
        } catch (t: Throwable) {
            return failure(human(t))
        }
        val code = (result as? Number)?.toInt() ?: -1
        if (code != 0) {
            XLog.w(TAG, "文件发送返回：code=$code")
            return failure("微信文件发送失败 code=$code")
        }
        return Result.success("文件")
    }

    private fun createFileObject(type: Class<*>, path: String): Any? {
        Reflect.ctorOrNull(type, String::class.java)?.let { ctor ->
            runCatching { ctor.newInstance(path) }.getOrNull()?.let { return it }
        }
        val instance = Reflect.ctorOrNull(type)?.let { ctor -> runCatching { ctor.newInstance() }.getOrNull() } ?: return null
        val field = Reflect.field(type, "filePath") ?: Reflect.findField(type) {
            !Modifier.isStatic(it.modifiers) && it.type == String::class.java
        } ?: return null
        return if (Reflect.write(instance, field, path)) instance else null
    }

    private fun createMediaMessage(type: Class<*>, mediaObject: Any): Any? {
        for (ctor in type.declaredConstructors) {
            val params = ctor.parameterTypes
            if (params.size != 1 || !params[0].isAssignableFrom(mediaObject.javaClass)) continue
            ctor.isAccessible = true
            runCatching { ctor.newInstance(mediaObject) }.getOrNull()?.let { return it }
        }
        val instance = Reflect.ctorOrNull(type)?.let { ctor -> runCatching { ctor.newInstance() }.getOrNull() } ?: return null
        val field = Reflect.field(type, "mediaObject") ?: Reflect.findField(type) {
            !Modifier.isStatic(it.modifiers) && it.type.isAssignableFrom(mediaObject.javaClass)
        } ?: return null
        return if (Reflect.write(instance, field, mediaObject)) instance else null
    }

    private fun targetFor(method: Method): Any? {
        if (Reflect.isStatic(method)) return null
        val type = method.declaringClass
        runCatching { WeChatSymbols.pluginService(context.loader, type) }.getOrNull()?.let { return it }
        return runCatching { Reflect.ctorOrNull(type)?.newInstance() }.getOrNull()
    }

    private fun invokeVoid(method: Method, target: Any?, args: Array<Any?>, label: String): Result<String> {
        return try {
            method.isAccessible = true
            method.invoke(target, *args)
            Result.success(label)
        } catch (t: Throwable) {
            failure(human(t))
        }
    }

    private fun failure(message: String): Result<String> =
            Result.failure(IllegalStateException(message))

    private fun human(error: Throwable): String {
        var cause: Throwable? = error
        var guard = 0
        while (cause != null && guard < 8 &&
                (cause is java.lang.reflect.InvocationTargetException ||
                        cause is java.lang.reflect.UndeclaredThrowableException)) {
            cause = cause.cause
            guard++
        }
        val message = cause?.message?.takeIf { it.isNotBlank() }
        return message ?: cause?.javaClass?.simpleName ?: "发送异常"
    }

    private fun isVideoFile(path: String, name: String): Boolean {
        val source = name.ifBlank { File(path).name }
        if (ScheduledSendLogic.isVideoName(source)) return true
        val ext = source.substringAfterLast('.', "").lowercase()
        return runCatching {
            android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.startsWith("video/") == true
        }.getOrDefault(false)
    }
}
