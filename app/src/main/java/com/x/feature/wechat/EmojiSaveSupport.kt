package com.x.feature.wechat

import android.content.Context
import android.net.Uri
import android.os.Bundle
import com.x.adapt.wechat.WeChatSymbols
import com.x.core.Reflect
import com.x.core.XLog
import java.io.File
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Locale

private const val TAG = "X/EmojiSave"
private const val EMOTION_PROVIDER = ".storage.provider.emotion"
private const val MAX_BYTES = 32L * 1024L * 1024L
private val MD5_EXACT = Regex("^[0-9a-fA-F]{32}$")
private val MD5_ATTR = Regex("md5\\s*=\\s*\"([0-9a-fA-F]{32})\"")
private val MD5_TAG = Regex("<md5>\\s*([0-9a-fA-F]{32})\\s*</md5>")
private val MD5_ANY = Regex("[0-9a-fA-F]{32}")

/** 表情文件定位与解码：md5 查表情行、按路径读密文、交给微信解密、WXAM 转码后落盘。 */
object EmojiSaveSupport {

    private class Decoder(val method: Method, val offlineFlag: Boolean)

    @Volatile
    private var cachedDecoder: Decoder? = null

    @Volatile
    private var decoderLoader: ClassLoader? = null

    @Volatile
    private var decoderResolved = false

    /** 表情解密入口是否可用。 */
    fun decoderAvailable(loader: ClassLoader): Boolean = decoder(loader) != null

    /** 读取一条表情消息并保存成图片，返回落盘后的绝对路径。 */
    fun save(context: Context, loader: ClassLoader, imgPath: String?, content: String?): String? {
        val data = resolve(context, loader, imgPath, content)
        if (data == null || data.isEmpty()) {
            XLog.w(TAG, "表情数据为空：路径长度 ${imgPath?.length ?: 0}")
            return null
        }
        val file = MediaSave.save(context, "Emoji", data, MediaSave.extOf(data)) ?: run {
            XLog.w(TAG, "表情落盘失败")
            return null
        }
        XLog.i(TAG, "表情已保存：${file.name} ${data.size} 字节")
        return file.absolutePath
    }

    /** 从图片字段或消息正文取表情 md5。 */
    fun md5Of(imgPath: String?, content: String?): String {
        val text = imgPath?.trim().orEmpty()
        if (MD5_EXACT.matches(text)) return text.lowercase(Locale.US)
        val body = content.orEmpty()
        MD5_ATTR.find(body)?.let { return it.groupValues[1].lowercase(Locale.US) }
        MD5_TAG.find(body)?.let { return it.groupValues[1].lowercase(Locale.US) }
        return MD5_ANY.find(text)?.value?.lowercase(Locale.US).orEmpty()
    }

    /** accPath 下表情文件的几种存放布局。 */
    fun candidates(base: String, md5: String, groupId: String): List<File> {
        if (base.isEmpty() || md5.isEmpty()) return emptyList()
        val result = ArrayList<File>(4)
        result.add(File(base + md5))
        if (groupId.isNotEmpty()) result.add(File("$base$groupId/$md5"))
        result.add(File(base + "decrypt/" + md5))
        result.add(File(base + "emoji/" + md5))
        return result
    }

    /** 表情字节的十六进制头，用于判断解密失败时拿到的是什么。 */
    fun hexHead(data: ByteArray?): String {
        if (data == null) return ""
        val builder = StringBuilder()
        for (index in 0 until minOf(8, data.size)) {
            builder.append(String.format(Locale.US, "%02X ", data[index].toInt() and 0xFF))
        }
        return builder.toString().trim()
    }

    private fun resolve(
            context: Context,
            loader: ClassLoader,
            imgPath: String?,
            content: String?
    ): ByteArray? {
        val path = imgPath?.trim().orEmpty()
        if (path.isNotEmpty()) {
            val direct = File(path)
            if (direct.isAbsolute) {
                read(direct)?.let { bytes ->
                    decode(loader, bytes, direct.absolutePath)?.let { return it }
                }
            }
        }
        val md5 = md5Of(path, content)
        if (md5.isEmpty()) {
            XLog.w(TAG, "表情缺少 md5: 路径长度 ${path.length}")
            return null
        }
        val base = accPath(context)
        val emoji = emojiInfo(context, loader, md5)
        decodeEmoji(loader, emoji, md5)?.let { return it }
        val groupId = Reflect.read(emoji, Reflect.field(emoji?.javaClass, "field_groupId"))
                ?.toString().orEmpty()
        firstFile(candidates(base, md5, groupId))?.let { file ->
            read(file)?.let { bytes -> decode(loader, bytes, file.absolutePath)?.let { return it } }
        }
        scanMicroMsg(context, md5)?.let { file ->
            read(file)?.let { bytes -> decode(loader, bytes, file.absolutePath)?.let { return it } }
        }
        // 表情库里存的是密文，Provider 和图片行都拿不到时只能给出失败提示。
        XLog.w(TAG, "没有找到表情文件：摘要 $md5，目录 $base 表情行：${emoji != null}")
        return null
    }

    private fun decodeEmoji(loader: ClassLoader, emoji: Any?, md5: String): ByteArray? {
        if (emoji == null) return null
        val entry = decoder(loader) ?: return null
        val owner = if (Modifier.isStatic(entry.method.modifiers)) null else singleton(entry.method.declaringClass)
        val value = try {
            if (entry.offlineFlag) Reflect.invoke(owner, entry.method, emoji, false) as? ByteArray
            else Reflect.invoke(owner, entry.method, emoji) as? ByteArray
        } catch (throwable: Throwable) {
            XLog.w(TAG, "表情解密调用失败：${XLog.errorType(throwable)}")
            null
        } ?: return null
        return decode(loader, value, "微信解密:$md5")
    }

    private fun decoder(loader: ClassLoader): Decoder? {
        if (decoderLoader === loader && decoderResolved) return cachedDecoder
        synchronized(this) {
            if (decoderLoader === loader && decoderResolved) return cachedDecoder
            val found = findDecoder(loader)
            cachedDecoder = found
            decoderLoader = loader
            decoderResolved = true
            if (found == null) {
                XLog.w(TAG, "表情解密入口缺失：${WeChatSymbols.EMOJI_DECODER}")
            } else {
                XLog.i(
                        TAG,
                        "表情解密入口：${found.method.declaringClass.name}#${found.method.name}" +
                                if (found.offlineFlag) "（离线）" else ""
                )
            }
            return found
        }
    }

    private fun findDecoder(loader: ClassLoader): Decoder? {
        val clazz = Reflect.classOf(WeChatSymbols.EMOJI_DECODER, loader) ?: return null
        val methods = Reflect.matchingMethods(clazz, WeChatSymbols::isEmojiDecoderMethod)
        val legacy = methods.firstOrNull { it.parameterTypes.size == 1 }
        if (legacy != null) return Decoder(legacy, offlineFlag = false)
        val offline = methods.firstOrNull { it.parameterTypes.size == 2 }
        return offline?.let { Decoder(it, offlineFlag = true) }
    }

    /** 解密入口是实例方法，同类里有一个静态无参、返回自身的方法给出单例。 */
    private fun singleton(clazz: Class<*>): Any? {
        for (method in clazz.declaredMethods) {
            if (!Modifier.isStatic(method.modifiers)) continue
            if (method.parameterTypes.isNotEmpty()) continue
            if (method.returnType != clazz) continue
            val value = Reflect.invoke(null, method)
            if (value != null) return value
        }
        for (field in clazz.declaredFields) {
            if (!Modifier.isStatic(field.modifiers) || field.type != clazz) continue
            try {
                field.isAccessible = true
                field.get(null)?.let { return it }
            } catch (_: Throwable) {
            }
        }
        return null
    }

    private fun decode(loader: ClassLoader, data: ByteArray, source: String): ByteArray? {
        if (MediaSave.isPlain(data)) return data
        val converted = MediaSave.decodeWxam(data, loader)
        if (converted != null && converted.isNotEmpty()) {
            XLog.d(TAG, "表情已解码：$source ${data.size} 字节 转为 ${converted.size} 字节")
            return converted
        }
        XLog.w(TAG, "表情解码失败：$source ${data.size} 字节 头：${hexHead(data)}")
        return null
    }

    private fun accPath(context: Context): String {
        val result = providerCall(context, "getAccPath", null) ?: return ""
        val path = try {
            result.getString("path")
        } catch (_: Throwable) {
            null
        }.orEmpty()
        if (path.isEmpty()) return ""
        return if (path.endsWith("/")) path else "$path/"
    }

    private fun emojiInfo(context: Context, loader: ClassLoader, md5: String): Any? {
        val args = Bundle()
        args.putString("key_md5", md5)
        val result = providerCall(context, "getEmojiByMd5", args) ?: return null
        try {
            result.classLoader = loader
        } catch (_: Throwable) {
        }
        return try {
            @Suppress("DEPRECATION")
            result.getParcelable("key_emoji_info")
        } catch (_: Throwable) {
            null
        }
    }

    private fun providerCall(context: Context, method: String, args: Bundle?): Bundle? = try {
        context.contentResolver.call(
                Uri.parse("content://" + context.packageName + EMOTION_PROVIDER + "/"),
                method,
                null,
                args
        )
    } catch (throwable: Throwable) {
        XLog.w(TAG, "表情 Provider.$method 调用失败：${throwable.message}")
        null
    }

    /** Provider 不可用时直接扫微信自己的表情目录。 */
    private fun scanMicroMsg(context: Context, md5: String): File? {
        val root = File(dataDir(context), "MicroMsg")
        val accounts = root.listFiles()
        if (accounts == null) {
            XLog.w(TAG, "表情目录不可读：$root")
            return null
        }
        for (account in accounts) {
            if (account == null || !account.isDirectory) continue
            val emoji = File(account, "emoji")
            if (!emoji.isDirectory) continue
            val decrypt = File(emoji, "decrypt/$md5")
            if (readable(decrypt)) return decrypt
            val flat = File(emoji, md5)
            if (readable(flat)) return flat
            val packs = emoji.listFiles() ?: continue
            for (pack in packs) {
                if (pack == null || !pack.isDirectory) continue
                if (pack.name == "decrypt" || pack.name == "cover") continue
                val packed = File(pack, md5)
                if (readable(packed)) return packed
            }
        }
        val cover = File(File(root, "emoji/cover"), md5 + "_cover")
        if (readable(cover)) {
            XLog.d(TAG, "只找到表情封面：$cover")
            return cover
        }
        return null
    }

    private fun dataDir(context: Context): File = try {
        context.dataDir
    } catch (_: Throwable) {
        File(context.applicationInfo.dataDir)
    }

    private fun firstFile(files: List<File>): File? = files.firstOrNull { readable(it) }

    private fun readable(file: File?): Boolean =
            file != null && file.isFile && file.length() > 0L && file.length() <= MAX_BYTES

    private fun read(file: File?): ByteArray? {
        if (!readable(file) || file == null) return null
        return try {
            file.readBytes()
        } catch (throwable: Throwable) {
            XLog.w(TAG, "读取表情失败：${file.name} ${throwable.javaClass.simpleName}")
            null
        }
    }

}
