package com.x.compat

import android.content.Context
import com.x.core.Reflect
import com.x.feature.FeatureContext
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType

/** 朋友圈真实评论的读取、绑定与显示入口。 */
internal data class SnsCommentTargets(
        val objectType: Class<*>,
        val nodeType: Class<*>?,
        val readers: List<Method>,
        val improveReader: Method?,
        val improveInfo: Method?,
        val binding: Method?,
        val formatter: Method?,
        val deletion: Method?
)

internal object SnsCommentAccess {
    private const val SNS_INFO = "com.tencent.mm.plugin.sns.storage.SnsInfo"
    private const val SNS_OBJECT = "com.tencent.mm.protocal.protobuf.SnsObject"

    fun of(context: FeatureContext): SnsCommentTargets {
        val info = Class.forName(SNS_INFO, false, context.loader)
        val obj = Class.forName(SNS_OBJECT, false, context.loader)
        val node = (Reflect.field(obj, "CommentUserList")?.genericType as? ParameterizedType)
                ?.actualTypeArguments?.firstOrNull() as? Class<*>
                ?: runCatching {
                    Class.forName("com.tencent.mm.plugin.sns.ui.SnsCommentFooter", false, context.loader)
                            .getMethod("getCommentInfo").returnType
                }.getOrNull()
        val formatter = context.target("sns_comment_format")?.takeIf { isFormatter(it, node, info) }
                ?: SnsHostAccess.commentUtil(context.loader)?.declaredMethods
                        ?.singleOrNull { isFormatter(it, node, info) }
        val binding = context.target("sns_comment_bind")?.takeIf { isBinding(it, info, obj) }
        val readers = readerMethods(context.target("sns_comment_read"), info, obj)
        val improveReader = context.target("sns_comment_improve_read")?.takeIf { isImproveReader(it, obj) }
        val improveInfo = improveReader?.let { infoGetter(it.declaringClass, info) }
        val deletion = context.target("sns_comment_delete")?.takeIf(::isDeletion)
        return SnsCommentTargets(obj, node ?: formatter?.parameterTypes?.get(1), readers,
                improveReader, improveInfo, binding, formatter, deletion).also {
            (it.readers + listOfNotNull(it.improveReader, it.improveInfo, it.binding, it.formatter,
                    it.deletion)).forEach { method ->
                method.isAccessible = true
            }
        }
    }

    internal fun readerMethods(anchor: Method?, info: Class<*>, obj: Class<*>): List<Method> {
        fun matches(method: Method): Boolean = Modifier.isStatic(method.modifiers) &&
                method.returnType == obj && method.parameterTypes.contentEquals(arrayOf(info))
        if (anchor == null || !matches(anchor)) return emptyList()
        return anchor.declaringClass.declaredMethods.filter(::matches)
    }

    /** 信息流模型实例上无参读取 SnsObject 的方法。 */
    internal fun isImproveReader(method: Method, obj: Class<*>): Boolean =
            !Modifier.isStatic(method.modifiers) && method.parameterCount == 0 &&
                    method.returnType == obj

    /** 从同一信息流模型读取关联 SnsInfo 的无参方法。 */
    internal fun infoGetter(owner: Class<*>, info: Class<*>): Method? =
            owner.declaredMethods.firstOrNull {
                !Modifier.isStatic(it.modifiers) && it.parameterCount == 0 && it.returnType == info
            }

    internal fun isFormatter(method: Method, node: Class<*>?, info: Class<*>): Boolean {
        val p = method.parameterTypes
        return Modifier.isStatic(method.modifiers) && method.returnType == CharSequence::class.java &&
                p.size == 9 && p[0] == Context::class.java && !p[1].isPrimitive &&
                (node == null || p[1] == node) && !p[2].isPrimitive &&
                p[3] == Int::class.javaPrimitiveType && p[4] == String::class.java &&
                p[5] == Int::class.javaPrimitiveType && p[6] == Boolean::class.javaPrimitiveType &&
                p[7] == Boolean::class.javaPrimitiveType && p[8] == info
    }

    internal fun isBinding(method: Method, info: Class<*>, obj: Class<*>): Boolean {
        val p = method.parameterTypes
        return Modifier.isStatic(method.modifiers) && !method.returnType.isPrimitive &&
                p.size == 10 && p[0] == info && p[1] == obj && p[2] == Context::class.java &&
                !p[3].isPrimitive && p[4] == Boolean::class.javaPrimitiveType &&
                !p[5].isPrimitive && p[6] == String::class.java &&
                p[7] == Map::class.java && p[8] == Map::class.java && p[9] == List::class.java
    }

    internal fun isDeletion(method: Method): Boolean =
            method.returnType == Boolean::class.javaPrimitiveType &&
                    method.parameterTypes.contentEquals(arrayOf(Long::class.javaPrimitiveType,
                            Long::class.javaPrimitiveType, Int::class.javaPrimitiveType))
}
