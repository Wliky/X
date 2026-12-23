package com.x.feature.wechat

import java.io.ByteArrayOutputStream
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.nio.charset.Charset
import java.util.HashSet
import java.util.LinkedList

/**
 * 朋友圈伪互动的编解码：把伪造的点赞人/评论写成 SnsObject 里的节点再序列化回去。
 *
 * 字段号来自 SnsObject 的 proto 定义，和微信版本无关：
 * username=1、nickname=2、sourceScene=3、type=4、content=5、createTime=6、commentId=7。
 * 伪造节点的 commentId 最高位固定置 1（0x80000000），下次合并时据此把旧的伪节点摘掉，
 * 不会越加越多。
 */
internal object SnsFakeCodec {

    private const val SNS_OBJECT = "com.tencent.mm.protocal.protobuf.SnsObject"
    private val UTF_8: Charset = Charsets.UTF_8

    private const val FIELD_USERNAME = 1
    private const val FIELD_NICKNAME = 2
    private const val FIELD_SOURCE_SCENE = 3
    private const val FIELD_TYPE = 4
    private const val FIELD_CONTENT = 5
    private const val FIELD_CREATE_TIME = 6
    private const val FIELD_COMMENT_ID = 7

    private const val TYPE_LIKE = 1
    private const val TYPE_COMMENT = 2

    private const val FAKE_ID_PREFIX = 0x80000000.toInt()
    private const val FAKE_ID_NAMESPACE_MASK = 0xC0000000.toInt()
    private const val FAKE_ID_PAYLOAD_MASK = 0x3FFFFFFF

    /** 合并结果。 */
    class Result(val bytes: ByteArray?, val changed: Boolean, val success: Boolean = false)

    /** 和 lite 一致的稳定 id：伪造标记位 + 字符串 hash。 */
    private fun stableNodeId(value: String): Int =
            FAKE_ID_PREFIX or (value.hashCode() and FAKE_ID_PAYLOAD_MASK)

    private fun commentNodeId(commentId: String): Int = stableNodeId("comment:$commentId")

    /** 把账本里的伪造节点合并进 attrBuf：先摘掉上次注入的伪节点，再按账本重新写一遍。 */
    fun merge(
            loader: ClassLoader?,
            likeClass: Class<*>?,
            commentClass: Class<*>?,
            source: ByteArray?,
            entry: SnsFakeStore.Entry?
    ): Result {
        if (source == null || source.isEmpty()) return Result(source, false)
        val snsObject = parseObject(loader, source) ?: return Result(source, false)
        return mergeObject(snsObject, likeClass, commentClass, source, entry)
    }

    internal fun mergeObject(
            snsObject: Any,
            likeClass: Class<*>?,
            commentClass: Class<*>?,
            source: ByteArray,
            entry: SnsFakeStore.Entry?
    ): Result {
        try {
            val likes = nodeList(snsObject, "LikeUserList") ?: return Result(source, false)
            val comments = nodeList(snsObject, "CommentUserList") ?: return Result(source, false)
            val oldLikeCount = intField(snsObject, "LikeCount")
            val oldLikeListCount = intField(snsObject, "LikeUserListCount")
            val oldCommentCount = intField(snsObject, "CommentCount")
            val oldCommentListCount = intField(snsObject, "CommentUserListCount")

            // 必须用列表元素的真实类型，塞错类会被微信按 LikeUser 解码时错位，界面上什么都不显示。
            val likeType = likeClass ?: likes.firstOrNull()?.javaClass ?: commentClass
                    ?: comments.firstOrNull()?.javaClass
            val commentType = commentClass ?: comments.firstOrNull()?.javaClass ?: likeType

            var removedLikes = 0
            for (index in likes.indices.reversed()) {
                if (isFakeNode(likes[index], TYPE_LIKE)) {
                    likes.removeAt(index)
                    removedLikes++
                }
            }
            var removedComments = 0
            for (index in comments.indices.reversed()) {
                if (isFakeNode(comments[index], TYPE_COMMENT)) {
                    comments.removeAt(index)
                    removedComments++
                }
            }
            var changed = removedLikes > 0 || removedComments > 0

            val realLikeUsers = HashSet<String>()
            for (node in likes) {
                val username = identity(node).username
                if (username.isNotEmpty()) realLikeUsers.add(username)
            }
            val realLikeSize = likes.size
            val realCommentSize = comments.size

            var addedLikes = 0
            val now = (System.currentTimeMillis() / 1000L).toInt()
            val seenLikes = HashSet(realLikeUsers)
            for (like in entry?.likes ?: emptyList<SnsFakeStore.Like>()) {
                if (like.wxId.isBlank() || !seenLikes.add(like.wxId)) continue
                val node = newFakeNode(
                        likeType, like.wxId, like.displayName, "", TYPE_LIKE, now,
                        stableNodeId("like:${like.wxId}")
                ) ?: return Result(source, false)
                likes.add(node)
                addedLikes++
            }
            var addedComments = 0
            val seenComments = HashSet<String>()
            for (comment in entry?.comments ?: emptyList<SnsFakeStore.Comment>()) {
                if (comment.id.isBlank() || comment.authorWxId.isBlank() || comment.content.isBlank() ||
                        !seenComments.add(comment.id)) continue
                val seconds = maxOf(1L, minOf(Int.MAX_VALUE.toLong(),
                        comment.createTimeMillis / 1000L)).toInt()
                val node = newFakeNode(
                        commentType, comment.authorWxId, comment.authorName, comment.content,
                        TYPE_COMMENT, seconds, commentNodeId(comment.id)
                ) ?: return Result(source, false)
                comments.add(node)
                addedComments++
            }
            if (!changed && addedLikes == 0 && addedComments == 0) {
                return Result(source, false, true)
            }

            val realLikeCount = maxOf(oldLikeCount - removedLikes, realLikeSize)
            val realLikeListCount = maxOf(oldLikeListCount - removedLikes, realLikeSize)
            val realCommentCount = maxOf(oldCommentCount - removedComments, realCommentSize)
            val realCommentListCount = maxOf(oldCommentListCount - removedComments, realCommentSize)
            writeField(snsObject, "LikeCount", realLikeCount + addedLikes)
            writeField(snsObject, "LikeUserListCount", realLikeListCount + addedLikes)
            writeField(snsObject, "CommentCount", realCommentCount + addedComments)
            writeField(snsObject, "CommentUserListCount", realCommentListCount + addedComments)

            val merged = toBytes(snsObject) ?: return Result(source, false)
            return Result(merged, !merged.contentEquals(source), true)
        } catch (_: Throwable) {
            return Result(source, false)
        }
    }

    /** 按节点类型和保留的伪互动标记识别本地节点。 */
    private fun isFakeNode(node: Any?, expectedType: Int): Boolean {
        if (node == null) return false
        val id = identity(node)
        return id.type == expectedType &&
                (id.commentId and FAKE_ID_NAMESPACE_MASK) == FAKE_ID_PREFIX
    }

    fun username(node: Any): String = toBytes(node)?.let { stringField(it, FIELD_USERNAME) }.orEmpty()

    fun realLikeUsers(loader: ClassLoader?, source: ByteArray?): Set<String> {
        if (source == null || source.isEmpty()) return emptySet()
        val snsObject = parseObject(loader, source) ?: return emptySet()
        val nodes = nodeList(snsObject, "LikeUserList") ?: return emptySet()
        return nodes.mapNotNullTo(hashSetOf()) { node ->
            val id = identity(node)
            id.username.takeIf { it.isNotBlank() && (id.commentId and FAKE_ID_NAMESPACE_MASK) != FAKE_ID_PREFIX }
        }
    }

    private class Identity {
        var username: String = ""
        var type: Int = 0
        var commentId: Int = 0
    }

    private fun identity(node: Any): Identity {
        val identity = Identity()
        val bytes = toBytes(node) ?: return identity
        identity.username = stringField(bytes, FIELD_USERNAME)
        identity.type = intField(bytes, FIELD_TYPE)
        identity.commentId = intField(bytes, FIELD_COMMENT_ID)
        return identity
    }

    private fun newFakeNode(
            type: Class<*>?,
            wxId: String,
            nickname: String,
            content: String,
            nodeType: Int,
            createTime: Int,
            stableId: Int
    ): Any? {
        if (type == null) return null
        val bytes = buildNode(wxId, nickname, content, nodeType, createTime, stableId)
        return try {
            val instance = newInstance(type) ?: return null
            val parse = findMethod(type, "parseFrom", ByteArray::class.java) ?: return null
            parse.isAccessible = true
            parse.invoke(instance, bytes)
            instance
        } catch (_: Throwable) {
            null
        }
    }

    internal fun parseObject(loader: ClassLoader?, bytes: ByteArray): Any? = try {
        val type = Class.forName(SNS_OBJECT, false, loader)
        val instance = newInstance(type)
        if (instance == null) {
            null
        } else {
            val parse = findMethod(type, "parseFrom", ByteArray::class.java)
            if (parse == null) {
                null
            } else {
                parse.isAccessible = true
                parse.invoke(instance, bytes)
                instance
            }
        }
    } catch (_: Throwable) {
        null
    }

    private fun newInstance(type: Class<*>): Any? = try {
        val constructor = type.getDeclaredConstructor()
        constructor.isAccessible = true
        constructor.newInstance()
    } catch (_: Throwable) {
        null
    }

    private fun findMethod(type: Class<*>, name: String, vararg params: Class<*>): Method? {
        var current: Class<*>? = type
        while (current != null) {
            try {
                return current.getDeclaredMethod(name, *params)
            } catch (_: Throwable) {
                current = current.superclass
            }
        }
        return null
    }

    /** 互动节点的原始协议字节。 */
    internal fun toBytes(node: Any): ByteArray? = try {
        val method = findMethod(node.javaClass, "toByteArray") ?: return null
        method.isAccessible = true
        method.invoke(node) as? ByteArray
    } catch (_: Throwable) {
        null
    }

    @Suppress("UNCHECKED_CAST")
    private fun nodeList(target: Any, field: String): MutableList<Any>? {
        val value = readField(target, field)
        if (value is List<*>) return value as MutableList<Any>
        val replacement = LinkedList<Any>()
        return if (writeField(target, field, replacement)) replacement else null
    }

    private fun readField(target: Any, name: String): Any? {
        var current: Class<*>? = target.javaClass
        while (current != null) {
            try {
                val field: Field = current.getDeclaredField(name)
                field.isAccessible = true
                return field.get(target)
            } catch (_: Throwable) {
                current = current.superclass
            }
        }
        return null
    }

    private fun writeField(target: Any, name: String, value: Any?): Boolean {
        var current: Class<*>? = target.javaClass
        while (current != null) {
            try {
                val field: Field = current.getDeclaredField(name)
                if (Modifier.isStatic(field.modifiers) || Modifier.isFinal(field.modifiers)) {
                    current = null
                    continue
                }
                field.isAccessible = true
                field.set(target, value)
                return true
            } catch (_: Throwable) {
                current = current?.superclass
            }
        }
        return false
    }

    private fun intField(target: Any, name: String): Int {
        val value = readField(target, name)
        return (value as? Number)?.toInt() ?: 0
    }

    private fun intField(bytes: ByteArray, wantedField: Int): Int {
        val value = varintField(bytes, wantedField)
        return if (value == Long.MIN_VALUE) 0 else value.toInt()
    }

    private fun stringField(bytes: ByteArray, wantedField: Int): String {
        var position = 0
        while (position < bytes.size) {
            val tag = readVarint(bytes, position)
            if (tag == Long.MIN_VALUE) return ""
            val field = (tag ushr 3).toInt()
            val wire = (tag and 7L).toInt()
            val valuePosition = position + varintSize(tag)
            if (wire == 2) {
                val length = readVarint(bytes, valuePosition)
                if (length == Long.MIN_VALUE) return ""
                val dataStart = valuePosition + varintSize(length)
                if (length < 0 || length > bytes.size - dataStart) return ""
                if (field == wantedField) {
                    return String(bytes, dataStart, length.toInt(), UTF_8)
                }
                position = dataStart + length.toInt()
            } else {
                val next = skipValue(bytes, valuePosition, wire)
                if (next < 0) return ""
                position = next
            }
        }
        return ""
    }

    private fun varintField(bytes: ByteArray, wantedField: Int): Long {
        var position = 0
        while (position < bytes.size) {
            val tag = readVarint(bytes, position)
            if (tag == Long.MIN_VALUE) return Long.MIN_VALUE
            val field = (tag ushr 3).toInt()
            val wire = (tag and 7L).toInt()
            val valuePosition = position + varintSize(tag)
            if (wire == 0) {
                val value = readVarint(bytes, valuePosition)
                if (value == Long.MIN_VALUE) return Long.MIN_VALUE
                if (field == wantedField) return value
                position = valuePosition + varintSize(value)
            } else {
                val next = skipValue(bytes, valuePosition, wire)
                if (next < 0) return Long.MIN_VALUE
                position = next
            }
        }
        return Long.MIN_VALUE
    }

    private fun skipValue(bytes: ByteArray, valuePosition: Int, wire: Int): Int = when (wire) {
        0 -> {
            val value = readVarint(bytes, valuePosition)
            if (value == Long.MIN_VALUE) -1 else valuePosition + varintSize(value)
        }
        1 -> valuePosition + 8
        2 -> {
            val length = readVarint(bytes, valuePosition)
            if (length == Long.MIN_VALUE) -1 else valuePosition + varintSize(length) + length.toInt()
        }
        5 -> valuePosition + 4
        else -> -1
    }

    private fun varintSize(value: Long): Int {
        var size = 1
        var current = value
        while ((current and 0x7FL.inv()) != 0L) {
            size++
            current = current ushr 7
        }
        return size
    }

    private fun readVarint(bytes: ByteArray, offset: Int): Long {
        var position = offset
        var shift = 0
        var result = 0L
        while (position < bytes.size && shift < 64) {
            val current = bytes[position].toInt() and 0xFF
            position++
            result = result or ((current and 0x7F).toLong() shl shift)
            if ((current and 0x80) == 0) return result
            shift += 7
        }
        return Long.MIN_VALUE
    }

    internal fun buildNode(
            wxId: String,
            nickname: String?,
            content: String?,
            nodeType: Int,
            createTime: Int,
            stableId: Int
    ): ByteArray {
        val out = ByteArrayOutputStream()
        writeString(out, FIELD_USERNAME, wxId)
        writeString(out, FIELD_NICKNAME, if (nickname.isNullOrEmpty()) wxId else nickname)
        writeInt(out, FIELD_SOURCE_SCENE, 0)
        writeInt(out, FIELD_TYPE, nodeType)
        if (!content.isNullOrEmpty()) writeString(out, FIELD_CONTENT, content)
        writeInt(out, FIELD_CREATE_TIME, createTime)
        writeInt(out, FIELD_COMMENT_ID, stableId)
        return out.toByteArray()
    }

    private fun writeString(out: ByteArrayOutputStream, field: Int, value: String?) {
        val bytes = if (value == null) ByteArray(0) else value.toByteArray(UTF_8)
        writeVarint(out, (field.toLong() shl 3) or 2L)
        writeVarint(out, bytes.size.toLong())
        out.write(bytes, 0, bytes.size)
    }

    private fun writeInt(out: ByteArrayOutputStream, field: Int, value: Int) {
        writeVarint(out, field.toLong() shl 3)
        writeVarint(out, value.toLong() and 0xFFFFFFFFL)
    }

    private fun writeVarint(out: ByteArrayOutputStream, value: Long) {
        var current = value
        while (true) {
            if ((current and 0x7FL.inv()) == 0L) {
                out.write(current.toInt())
                return
            }
            out.write(((current and 0x7FL) or 0x80L).toInt())
            current = current ushr 7
        }
    }
}
