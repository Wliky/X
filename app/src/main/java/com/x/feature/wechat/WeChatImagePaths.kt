package com.x.feature.wechat

import com.x.core.XLog
import com.x.feature.FeatureContext
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/** 微信消息图片的原图与缩略图路径。 */
internal class WeChatImagePaths(private val context: FeatureContext) {
    fun resolve(path: String): List<String> {
        if (path.isBlank()) return emptyList()
        return try {
            val service = VoicePathSupport.fileService(context.loader)
            val original = context.target("ai_image_original_path")
            val thumbnail = context.target("ai_image_thumbnail_path")
            buildList {
                invoke(original, service, path, false)?.let(::add)
                invoke(thumbnail, service, path)?.let(::add)
            }.filter(String::isNotBlank).distinct()
        } catch (error: Exception) {
            XLog.trace("X/AI", "微信图片路径暂不可用：error=${XLog.errorType(error)}")
            emptyList()
        }
    }

    private fun invoke(method: Method?, service: Any, vararg args: Any): String? {
        if (method == null) return null
        check(!Modifier.isStatic(method.modifiers) && method.declaringClass.isInstance(service) &&
                method.returnType == String::class.java) { "图片路径接口签名不匹配" }
        return runCatching { method.apply { isAccessible = true }.invoke(service, *args) as? String }.getOrNull()
    }
}
