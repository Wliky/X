package com.x.feature.wechat

import com.x.config.XSettings

/** 真实评论的稳定身份与原始节点。 */
internal data class SnsCommentOriginal(
        val id: String,
        val author: String,
        val content: String,
        val createTime: Long,
        val bytes: ByteArray,
        val fake: Boolean = false,
        val serverIds: Set<String> = setOf(id.substringAfter(':'))
)

/** 曾见评论归档与当前列表的显示投影。 */
internal object SnsCommentAntiRecallCore {
    data class Snapshot(
            val comments: List<SnsCommentOriginal>,
            val count: Int,
            val listCount: Int
    )

    enum class Exclusion { IDENTITY, FAKE }

    fun exclusion(owner: String, comment: SnsCommentOriginal): Exclusion? = when {
        comment.id.isBlank() || comment.author.isBlank() -> Exclusion.IDENTITY
        comment.fake -> Exclusion.FAKE
        else -> null
    }

    /** 可归档的真实评论（含本人评论），按稳定身份去重。 */
    fun originals(owner: String, comments: List<SnsCommentOriginal>): List<SnsCommentOriginal> {
        if (owner.isBlank()) return emptyList()
        return comments.filter { exclusion(owner, it) == null }.distinctBy { it.id }
    }

    /** 删除标记统一为前置空格加半角括号，空值回落默认并限制长度。 */
    fun deletedSuffix(mark: String?): String {
        val value = mark?.trim().orEmpty()
                .ifEmpty { XSettings.DEFAULT_SNS_COMMENT_DELETED_MARK }
                .take(XSettings.MAX_SNS_COMMENT_DELETED_MARK_LENGTH)
        return " ($value)"
    }

    /** 当前列表中缺失的归档评论，补显后统一标记为已删除。 */
    fun visible(owner: String, enabled: Boolean, current: List<SnsCommentOriginal>,
                archived: List<SnsCommentOriginal>): List<SnsCommentOriginal> {
        if (!enabled) return emptyList()
        val present = current.map { it.id }.toSet()
        return originals(owner, archived).filter { it.id !in present }
    }

    /** 评论节点协议：username=1、type=4、content=5、time=6、id=7、id64=12。 */
    fun decode(bytes: ByteArray): SnsCommentOriginal? = runCatching {
        val integers = HashMap<Int, Long>()
        val strings = HashMap<Int, String>()
        var position = 0
        fun varint(): Long {
            var value = 0L
            for (shift in 0..63 step 7) {
                require(position < bytes.size)
                val part = bytes[position++].toInt() and 255
                if (shift == 63) require(part <= 1)
                value = value or ((part and 127).toLong() shl shift)
                if (part and 128 == 0) return value
            }
            error("Invalid varint")
        }
        fun skip(length: Long) {
            require(length >= 0L && length <= (bytes.size - position).toLong())
            position += length.toInt()
        }
        while (position < bytes.size) {
            val tag = varint()
            val field = (tag ushr 3).toInt()
            require(field > 0)
            when ((tag and 7).toInt()) {
                0 -> integers[field] = varint()
                1 -> skip(8)
                2 -> {
                    val length = varint()
                    val start = position
                    skip(length)
                    if (field == 1 || field == 5) strings[field] =
                            bytes.copyOfRange(start, position).toString(Charsets.UTF_8)
                }
                5 -> skip(4)
                else -> error("Unsupported wire type")
            }
        }
        require(integers[4] == 2L)
        val id32 = (integers[7] ?: 0L).toInt()
        val id64 = integers[12] ?: 0L
        val fake = (id32 and 0xC0000000.toInt()) == 0x80000000.toInt()
        val id = when {
            id64 != 0L -> "s:${java.lang.Long.toUnsignedString(id64)}"
            id32 != 0 -> "i:${java.lang.Integer.toUnsignedString(id32)}"
            else -> ""
        }
        val serverIds = buildSet {
            if (id32 != 0) {
                add(java.lang.Integer.toUnsignedString(id32))
                add(id32.toLong().toString())
                add(java.lang.Long.toUnsignedString(id32.toLong()))
            }
            if (id64 != 0L) add(java.lang.Long.toUnsignedString(id64))
        }
        SnsCommentOriginal(id, strings[1].orEmpty(), strings[5].orEmpty(),
                integers[6] ?: 0L, bytes.copyOf(), fake, serverIds)
    }.getOrNull()
}

/** 显示副本序列化时只剥除归档节点，保留宿主的真实修改。 */
internal class SnsCommentDisplayProjection<T : Any>(
        private val nodes: () -> MutableList<T>?,
        private val added: List<T>,
        private val counts: () -> Pair<Int, Int>,
        private val writeCounts: (Int, Int) -> Unit
) {
    private var revoked = false

    @Synchronized
    fun <R> serialize(action: () -> R): R {
        if (revoked) return action()
        val list = nodes() ?: return action()
        val removed = list.mapIndexedNotNull { index, node ->
            if (added.any { it === node }) index to node else null
        }
        if (removed.isEmpty()) return action()
        for ((index, _) in removed.asReversed()) list.removeAt(index)
        adjustCounts(-removed.size)
        try {
            return action()
        } finally {
            if (!revoked && nodes() === list) {
                var restored = 0
                for ((index, node) in removed) {
                    if (list.none { it === node }) {
                        list.add(minOf(index, list.size), node)
                        restored++
                    }
                }
                adjustCounts(restored)
            }
        }
    }

    @Synchronized
    fun revoke() {
        revoked = true
        val list = nodes() ?: return
        val before = list.size
        list.removeAll { node -> added.any { it === node } }
        adjustCounts(list.size - before)
    }

    private fun adjustCounts(delta: Int) {
        val (count, listCount) = counts()
        writeCounts(maxOf(0, count + delta), maxOf(0, listCount + delta))
    }
}
