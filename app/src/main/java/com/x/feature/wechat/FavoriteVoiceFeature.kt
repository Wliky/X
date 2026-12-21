package com.x.feature.wechat

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.x.config.XConfig
import com.x.config.XSettings
import com.x.core.CachePrune
import com.x.core.Reflect
import com.x.core.XLog
import com.x.diagnostics.XDiagnostics
import com.x.feature.FeatureContext
import io.github.libxposed.api.XposedInterface
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.lang.reflect.Method
import java.util.Locale

private const val TAG = "X-FavoriteVoice"
private const val REQUEST_FORWARD = 0x584601
/** 微信收藏菜单原生「转发」的 itemId。 */
private const val MENU_FORWARD = 3
private const val MENU_SAVE = 0x584602
private const val DOWNLOAD_TIMEOUT_MS = 15_000L

/** 记录功能降级。 */
private fun FeatureContext.degrade(reason: String) {
    XLog.w(TAG, reason)
}

/**
 * 收藏语音转发保存。
 *
 * <p>它不是独立功能项，由 [VoiceForwardFeature] 在安装时一并装配：
 * 开关沿用「语音转发保存」的总开关，行为再受收藏语音转发 / 保存两个子开关控制。</p>
 */
class FavoriteVoiceFeature {

    @Volatile
    private var pendingForward: PendingForward? = null

    /** 安装收藏语音四个 Hook。 */
    fun install(context: FeatureContext) {
        if (context.isMainProcess) {
            context.appContext?.applicationContext?.let { app ->
                CachePrune.run(File(app.cacheDir, CACHE_DIRECTORY), CACHE_MAX_BYTES, CACHE_MAX_AGE_MS)
            }
        }
        val targets = FavoriteTargets.from(context)
        if (targets === FavoriteTargets.EMPTY) {
            XLog.w(TAG, "宿主内部 API 未解析，跳过收藏语音")
            context.degrade("宿主内部 API 未解析")
            return
        }
        installMenuCreate(context, targets)
        installMenuClick(context, targets)
        installActivityResult(context, targets)
        installSelectClick(context, targets)
        XLog.i(TAG, "收藏语音 Hook 已安装")
    }

    /** 安装「保存」菜单项构造 Hook。 */
    private fun installMenuCreate(context: FeatureContext, targets: FavoriteTargets) {
        val create = targets.menuCreate
        if (create == null) {
            XLog.w(TAG, "未找到收藏菜单构造方法")
            context.degrade("收藏菜单构造锚点未命中")
            return
        }
        try {
            context.hooks.hook(create, XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                if (!enabled(context)) return@Hooker result
                try {
                    val menu = chain.getArgs().toList().getOrNull(0)
                    val builder = chain.getThisObject()
                    val ui = FavoriteTargets.menuUi(builder)
                    val favorite = FavoriteTargets.menuItem(builder)
                    val voice = FavoriteTargets.voice(favorite)
                    XLog.i(TAG, "收藏长按菜单：位置 " + FavoriteTargets.menuPosition(builder)
                            + "，type=" + FavoriteTargets.favoriteType(favorite)
                            + "，voice=" + (voice != null))
                    if (voice != null && saveEnabled(context) && ui is Context) {
                        addSaveMenuItem(targets, menu, ui)
                        XLog.i(TAG, "收藏语音菜单已添加「保存」")
                    }
                } catch (throwable: Throwable) {
                    XLog.w(TAG, "收藏菜单加「保存」失败：" + throwable)
                }
                return@Hooker result
            }, "x.favorite_voice.menu_create")
        } catch (throwable: Throwable) {
            XLog.e(TAG, "安装收藏菜单构造 Hook 失败", throwable)
            context.degrade("收藏菜单构造 Hook 安装失败")
        }
    }

    /** 安装菜单点击拦截 Hook。 */
    private fun installMenuClick(context: FeatureContext, targets: FavoriteTargets) {
        val click = targets.menuClick
        if (click == null) {
            XLog.w(TAG, "未找到收藏菜单点击方法")
            context.degrade("收藏菜单点击锚点未命中")
            return
        }
        try {
            context.hooks.hook(click, XposedInterface.Hooker { chain ->
                val args = chain.getArgs().toList()
                val action = Reflect.intOf(args.getOrNull(0)) ?: 0
                val position = if (args.size > 1) Reflect.intOf(args[1]) ?: -1 else -1
                val activity = chain.getThisObject() as? Activity ?: return@Hooker chain.proceed()
                val direct = if (args.size > 3) args[3] else null
                val favorite = direct ?: FavoriteTargets.activityItem(activity, position)
                val voice = FavoriteTargets.voice(favorite)
                        ?: FavoriteTargets.voice(FavoriteTargets.activityItem(activity, position))
                XLog.i(TAG, "收藏长按菜单点击：动作 " + action + "，位置 " + position
                        + "，type=" + FavoriteTargets.favoriteType(favorite)
                        + "，voice=" + (voice != null) + "，enabled=" + enabled(context))
                if (voice == null) return@Hooker chain.proceed()
                if (action == MENU_SAVE) {
                    if (!saveEnabled(context)) return@Hooker chain.proceed()
                    XLog.i(TAG, "收藏语音点击保存，位置 " + position)
                    saveAsync(activity, voice, context, targets)
                    return@Hooker null
                }
                if (action == MENU_FORWARD) {
                    if (!forwardEnabled(context)) return@Hooker chain.proceed()
                    XLog.i(TAG, "收藏语音点击转发，位置 " + position)
                    forwardAsync(activity, voice, targets)
                    return@Hooker null
                }
                chain.proceed()
            }, "x.favorite_voice.menu_click")
        } catch (throwable: Throwable) {
            XLog.e(TAG, "安装收藏菜单点击 Hook 失败", throwable)
            context.degrade("收藏菜单点击 Hook 安装失败")
        }
    }

    /** 安装选人页返回 Hook。 */
    private fun installActivityResult(context: FeatureContext, targets: FavoriteTargets) {
        val result = targets.activityResult
        if (result == null) {
            XLog.w(TAG, "未找到收藏页 onActivityResult")
            context.degrade("收藏页 onActivityResult 锚点未命中")
            return
        }
        try {
            context.hooks.hook(result, XposedInterface.Hooker { chain ->
                val args = chain.getArgs().toList()
                val requestCode = Reflect.intOf(args.getOrNull(0)) ?: 0
                if (requestCode != REQUEST_FORWARD) return@Hooker chain.proceed()
                val resultCode = Reflect.intOf(args.getOrNull(1)) ?: 0
                val data = if (args.size > 2) args[2] as? Intent else null
                val pending = pendingForward
                pendingForward = null
                XLog.i(TAG, "选人页返回：返回码 " + resultCode + "，待处理 " + (pending != null))
                val self = chain.getThisObject()
                if (resultCode == Activity.RESULT_OK && data != null &&
                        pending != null && forwardEnabled(context)) {
                    val talker = extractTalker(data)
                    if (talker.isNullOrEmpty()) {
                        toast(self as? Context, "没有选择联系人")
                    } else {
                        val activity = self as? Activity
                        if (activity != null) {
                            activity.runOnUiThread {
                                VoiceSendChain.sendVoiceFile(
                                        activity, talker, pending.path, pending.length,
                                        context.config)
                            }
                        }
                    }
                }
                return@Hooker null
            }, "x.favorite_voice.result")
        } catch (throwable: Throwable) {
            XLog.e(TAG, "安装收藏页 onActivityResult Hook 失败", throwable)
            context.degrade("收藏页转发 Hook 安装失败")
        }
    }

    /** 安装收藏选择页点击 Hook。 */
    private fun installSelectClick(context: FeatureContext, targets: FavoriteTargets) {
        val click = targets.selectClick
        if (click == null) {
            XLog.w(TAG, "未找到收藏选择页点击方法")
            context.degrade("收藏选择页点击锚点未命中")
            return
        }
        try {
            context.hooks.hook(click, XposedInterface.Hooker { chain ->
                if (!enabled(context) || !forwardEnabled(context)) return@Hooker chain.proceed()
                val args = chain.getArgs().toList()
                val item = FavoriteTargets.selectItem(args)
                if (!FavoriteTargets.isVoice(item)) return@Hooker chain.proceed()
                val activity = chain.getThisObject() as? Activity ?: return@Hooker chain.proceed()
                val talker = FavoriteTargets.selectTalker(activity)
                if (talker.isNullOrEmpty()) {
                    XLog.w(TAG, "收藏选择页没有当前会话，交回微信原生处理")
                    return@Hooker chain.proceed()
                }
                XLog.i(TAG, "收藏选择页点击语音：会话 " + talker)
                sendSelectedVoice(activity, item, talker, context, targets)
                return@Hooker null
            }, "x.favorite_voice.select_click")
        } catch (throwable: Throwable) {
            XLog.e(TAG, "安装收藏选择页点击 Hook 失败", throwable)
            context.degrade("收藏选择页点击 Hook 安装失败")
        }
    }

    /** 选择页点击语音发送。 */
    private fun sendSelectedVoice(
            activity: Activity,
            item: Any?,
            talker: String,
            context: FeatureContext,
            targets: FavoriteTargets
    ) {
        Thread({
            try {
                val data = resolveVoice(activity, item, targets)
                val sourcePath = data?.path
                if (data == null || sourcePath == null || !File(sourcePath).isFile) {
                    toast(activity, "语音文件还没下载完成，请先播放一次")
                } else {
                    activity.runOnUiThread {
                        VoiceSendChain.sendVoiceFile(
                                activity, talker, sourcePath, data.length, context.config) { queued ->
                            if (queued) {
                                XLog.i(TAG, "收藏选择页语音已提交队列并关闭选择页")
                                activity.finish()
                            }
                        }
                    }
                }
            } catch (throwable: Throwable) {
                XLog.e(TAG, "准备收藏选择页语音发送失败", throwable)
                toast(activity, "语音发送失败")
            }
        }, "X-FavoriteVoiceSelect").start()
    }

    /** 收藏主页转发准备。 */
    private fun forwardAsync(activity: Activity, item: Any?, targets: FavoriteTargets) {
        Thread({
            try {
                val data = resolveVoice(activity, item, targets)
                val sourcePath = data?.path
                if (data == null || sourcePath == null || !File(sourcePath).isFile) {
                    toast(activity, "语音文件还没下载完成，请先播放一次")
                } else {
                    pendingForward = PendingForward(sourcePath, data.length)
                    activity.runOnUiThread { openContactSelector(activity, targets) }
                }
            } catch (throwable: Throwable) {
                XLog.e(TAG, "准备收藏语音转发失败", throwable)
                toast(activity, "语音文件不可用")
            }
        }, "X-FavoriteVoicePrepare").start()
    }

    /** 收藏语音保存为 MP3。 */
    private fun saveAsync(
            activity: Activity,
            item: Any?,
            context: FeatureContext,
            targets: FavoriteTargets
    ) {
        Thread({
            try {
                val data = resolveVoice(activity, item, targets)
                val sourcePath = data?.path
                if (data == null || sourcePath == null || !File(sourcePath).isFile) {
                    toast(activity, "语音文件还没下载完成，请先播放一次")
                } else {
                    val saved = VoicePathSupport.saveAsMp3(activity, activity.classLoader, sourcePath)
                            ?: throw java.io.IOException("转码结果为空")
                    XLog.i(TAG, "收藏语音已保存：${saved.name}")
                    XDiagnostics.hit(context.diagnostics, WeChatFeatures.VOICE_FORWARD.id)
                    toast(activity, "已保存：" + saved.absolutePath)
                }
            } catch (throwable: Throwable) {
                XLog.e(TAG, "保存收藏语音失败", throwable)
                toast(activity, "保存失败：" + throwable)
            }
        }, "X-FavoriteVoiceSave").start()
    }

    /** 启动微信原生选人页。 */
    private fun openContactSelector(activity: Activity, targets: FavoriteTargets) {
        try {
            val intent = Intent()
            intent.setClassName(activity.packageName,
                    "com.tencent.mm.ui.contact.SelectContactUI")
            intent.putExtra("list_type", 1)
            intent.putExtra("max_limit_num", 1)
            intent.putExtra("titile", "选择")
            intent.putExtra("title", "选择")
            intent.putExtra("Forbid_SelectChatRoom", true)
            intent.putExtra("without_openim", true)
            val attr = FavoriteTargets.listAttrValue(
                    targets.listAttrInit, targets.listAttrBase, targets.listAttrBuild)
            if (attr != 0) {
                intent.putExtra("list_attr", attr)
            }
            XLog.i(TAG, "启动原生选人页：参数 " + attr)
            activity.startActivityForResult(intent, REQUEST_FORWARD)
        } catch (throwable: Throwable) {
            XLog.e(TAG, "打开微信原生选人页失败", throwable)
            toast(activity, "打开选人页失败")
        }
    }

    /** 读取选人页返回的会话。 */
    private fun extractTalker(data: Intent): String? {
        var value: Any? = null
        val extras = data.extras
        if (extras != null) {
            value = extras.getStringArray("Select_Contact")
            if (value == null) value = extras.getString("Select_Contact")
            if (value == null) value = extras.getStringArrayList("Select_Contact")
        }
        if (value == null) value = data.getStringExtra("Select_Conv_User")
        if (value is Array<*>) {
            for (item in value) {
                if (item is String && item.trim().isNotEmpty()) return item.trim()
            }
        } else if (value is String) {
            val text = value.trim()
            if (text.isNotEmpty()) {
                val comma = text.indexOf(',')
                return if (comma >= 0) text.substring(0, comma) else text
            }
        } else if (value is List<*>) {
            for (item in value) {
                if (item is String && item.trim().isNotEmpty()) return item.trim()
            }
        }
        return null
    }

    /** 解析收藏语音文件与时长。 */
    private fun resolveVoice(
            activity: Activity,
            favorite: Any?,
            targets: FavoriteTargets
    ): VoiceData? {
        val proto = FavoriteTargets.favoriteProto(favorite)
        val data = FavoriteTargets.firstData(proto)
        if (data == null) return null
        val rawLength = FavoriteTargets.dataDuration(data)
        val length = normalizeDuration(rawLength)
        val raws = FavoriteTargets.dataPaths(targets.dataPath, data)
        var path = readable(activity, raws, targets.vfsOpen)
        XLog.i(TAG, "收藏语音解析：原始 " + raws + "，本地 " + path
                + "，rawLength=" + rawLength + "，length=" + length)
        if (!isReadable(path)) {
            downloadFavorite(activity, favorite, targets.download)
            val deadline = System.currentTimeMillis() + DOWNLOAD_TIMEOUT_MS
            while (System.currentTimeMillis() < deadline) {
                path = readable(activity, raws, targets.vfsOpen)
                if (isReadable(path)) break
                Thread.sleep(200L)
            }
        }
        return VoiceData(path, length)
    }

    /** 依次尝试候选路径，返回第一个能读到的本地文件。 */
    private fun readable(
            context: Context,
            raws: List<String>,
            vfsOpen: Method?
    ): String? {
        for (raw in raws) {
            val path = materialize(context, raw, vfsOpen)
            if (isReadable(path)) return path
        }
        return null
    }

    /** 把 VFS 语音落地到应用缓存。 */
    private fun materialize(context: Context, rawPath: String?, vfsOpen: Method?): String? {
        if (rawPath.isNullOrEmpty()) return null
        val direct = File(rawPath)
        if (direct.isFile && direct.length() > 0L) return rawPath
        return try {
            val input = openVfs(rawPath, vfsOpen) ?: return null
            input.use { stream ->
                val dir = File(context.cacheDir, CACHE_DIRECTORY)
                if (!dir.isDirectory && !dir.mkdirs()) {
                    null
                } else {
                    val target = File(dir,
                            "fav_" + Integer.toHexString(rawPath.hashCode()) + extension(rawPath))
                    if (target.isFile && target.length() > 0L) {
                        target.absolutePath
                    } else {
                        FileOutputStream(target, false).use { output ->
                            val buffer = ByteArray(8192)
                            var read = stream.read(buffer)
                            while (read > 0) {
                                output.write(buffer, 0, read)
                                read = stream.read(buffer)
                            }
                        }
                        if (target.isFile && target.length() > 0L) target.absolutePath else null
                    }
                }
            }
        } catch (throwable: Throwable) {
            XLog.w(TAG, "落地收藏语音 VFS 文件失败：" + throwable)
            null
        }
    }

    /** 打开 VFS 路径的 InputStream。 */
    private fun openVfs(path: String, open: Method?): InputStream? {
        if (open == null) return null
        return try {
            open.invoke(null, path) as? InputStream
        } catch (_: Throwable) {
            null
        }
    }

    /** 取语音文件后缀。 */
    private fun extension(path: String?): String {
        val lower = path?.lowercase(Locale.US) ?: ""
        for (suffix in arrayOf(".silk", ".slk", ".amr", ".spx", ".speex")) {
            if (lower.endsWith(suffix)) return suffix
        }
        return ".silk"
    }

    /** 回主线程触发收藏语音下载。 */
    private fun downloadFavorite(activity: Activity, favorite: Any?, download: Method?) {
        if (download == null) return
        activity.runOnUiThread {
            try {
                download.invoke(null, favorite, java.lang.Boolean.TRUE)
            } catch (throwable: Throwable) {
                XLog.w(TAG, "启动收藏语音下载失败：" + throwable)
            }
        }
    }

    /** 判断落地文件是否可读。 */
    private fun isReadable(path: String?): Boolean =
            path != null && path.isNotEmpty() && File(path).isFile

    /** 归一化语音时长。 */
    private fun normalizeDuration(value: Int): Int = when {
        value <= 0 -> 0
        value < 100 -> value * 1000
        else -> Math.max(1000, value)
    }

    /** 追加「保存」菜单项。 */
    private fun addSaveMenuItem(targets: FavoriteTargets, menu: Any?, context: Context) {
        val icon = saveIcon(context)
        val added = FavoriteTargets.addMenuItem(
                targets.menuIconAdd, menu, 0, MENU_SAVE, 8, "保存", icon)
        if (added == null) {
            MenuSupport.attach(menu, null, MENU_SAVE, 8, "保存",
                    iconNames = listOf("icons_filled_download", "icons_filled_share"),
                    iconKind = MenuIconKind.DOWNLOAD, group = 0)
        }
        XLog.i(TAG, "收藏语音保存菜单图标 图标 " + icon)
    }

    /** 取「保存」菜单图标资源。 */
    private fun saveIcon(context: Context): Int {
        val packageName = context.packageName
        for (name in arrayOf(
                "icons_filled_download", "icons_filled_save", "icons_filled_more")) {
            var id = context.resources.getIdentifier(name, "raw", packageName)
            if (id == 0) id = context.resources.getIdentifier(name, "drawable", packageName)
            if (id != 0) return id
        }
        return android.R.drawable.ic_menu_save
    }

    /** 与聊天语音共用的「语音转发保存」开关是否开启。 */
    private fun enabled(context: FeatureContext): Boolean =
            FeatureSwitch.on(
                    context.config,
                    XConfig.KEY_VOICE_FORWARD,
                    XConfig.DEFAULT_VOICE_FORWARD
            )

    /** 保存开关是否开启。 */
    private fun saveEnabled(context: FeatureContext): Boolean =
            enabled(context) &&
                    context.config.getBoolean(XSettings.KEY_FAVORITE_VOICE_SAVE, true)

    /** 转发开关是否开启。 */
    private fun forwardEnabled(context: FeatureContext): Boolean =
            enabled(context) &&
                    context.config.getBoolean(XSettings.KEY_FAVORITE_VOICE_FORWARD, true)

    /** 显示短提示。 */
    private fun toast(context: Context?, text: String) {
        if (context == null) return
        if (Looper.myLooper() != Looper.getMainLooper()) {
            Handler(Looper.getMainLooper()).post { toast(context, text) }
            return
        }
        try {
            com.x.core.XToast.show(context, text)
        } catch (_: Throwable) {
        }
    }

    companion object {
        const val CACHE_DIRECTORY = "X_favorite_voice"
        const val CACHE_MAX_BYTES = 32L * 1024 * 1024
        const val CACHE_MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000
    }
}

/** 收藏语音解析结果。 */
private class VoiceData(val path: String?, val length: Int)

/** 待转发的收藏语音。 */
private class PendingForward(val path: String, val length: Int)
