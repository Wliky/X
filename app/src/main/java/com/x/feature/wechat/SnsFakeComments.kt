package com.x.feature.wechat

import java.util.UUID

/** 伪评论的本地人物与内容生成。 */
internal object SnsFakeComments {
    fun generate(
            friends: Array<Array<String>>, existing: List<SnsFakeStore.Comment>,
            namesRaw: String, contentsRaw: String, selected: Set<String> = emptySet(),
            now: Long = System.currentTimeMillis()
    ): List<SnsFakeStore.Comment> {
        val contents = splitLines(contentsRaw)
        if (contents.none { it.isNotBlank() }) return emptyList()
        val names = splitLines(namesRaw)
        val candidates = friends.mapNotNull { row ->
            val id = row.firstOrNull()?.trim().orEmpty()
            if (id.isEmpty() || id.endsWith("@chatroom") || SnsFakePersonas.isFake(id)) null
            else id to row.getOrNull(1)?.trim().orEmpty().ifEmpty { id }
        }.distinctBy { it.first }
        val chosen = candidates.filter { it.first in selected }.take(SnsFakeGeneration.MAX_PER_SUBMIT)
        if (selected.isNotEmpty() && (chosen.size != selected.size ||
                        (contents.size != 1 && contents.size != chosen.size))) return emptyList()
        val usedAuthors = existing.mapTo(HashSet()) { it.authorWxId }
        val pool = candidates.filter { it.first !in usedAuthors }.shuffled().iterator()
        val usedContent = existing.mapTo(HashSet()) { it.authorWxId to it.content }
        val generated = ArrayList<SnsFakeStore.Comment>()
        val size = if (selected.isNotEmpty()) chosen.size else minOf(contents.size, SnsFakeGeneration.MAX_PER_SUBMIT)
        repeat(size) { index ->
            val content = contents[if (selected.isNotEmpty() && contents.size == 1) 0 else index]
            if (content.isBlank()) return@repeat
            val typed = names.getOrNull(index).orEmpty()
            val friend = if (selected.isNotEmpty()) chosen[index]
                    else if (typed.isEmpty() && pool.hasNext()) pool.next() else null
            val author = friend ?: run {
                var id: String
                do { id = SnsFakePersonas.randomWxId() } while (!usedAuthors.add(id))
                id to typed.ifEmpty { SnsFakePersonas.randomName() }
            }
            if (!usedContent.add(author.first to content)) return@repeat
            usedAuthors.add(author.first)
            generated.add(SnsFakeStore.Comment("x_fake_comment_${UUID.randomUUID()}", author.first,
                    author.second, content, now + index))
        }
        return generated
    }

    private fun splitLines(raw: String): List<String> = raw.split(Regex("\r\n|\r|\n"))
            .map(String::trim).dropLastWhile(String::isEmpty)
}
