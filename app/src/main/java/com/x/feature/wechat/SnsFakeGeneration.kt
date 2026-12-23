package com.x.feature.wechat

import kotlin.random.Random

/** 朋友圈本地伪点赞的候选去重、随机抽取与虚拟身份补足。 */
internal object SnsFakeGeneration {
    const val MAX_PER_SUBMIT = 100

    data class Person(val wxId: String, val displayName: String)

    fun likes(
        friends: Array<Array<String>>,
        existing: Set<String>,
        count: Int,
        selected: Set<String> = emptySet(),
        random: Random = Random.Default,
        newId: () -> String = SnsFakePersonas::randomWxId,
        newName: () -> String = SnsFakePersonas::randomName
    ): List<Person> {
        val used = existing.toMutableSet()
        val candidates = LinkedHashMap<String, Person>()
        for (row in friends) {
            val id = row.getOrNull(0)?.trim().orEmpty()
            if (id.isEmpty() || id in used || (selected.isNotEmpty() && id !in selected)) continue
            val name = row.getOrNull(1)?.trim().orEmpty().ifEmpty { id }
            candidates.putIfAbsent(id, Person(id, name))
        }
        if (selected.isNotEmpty()) return candidates.values.take(MAX_PER_SUBMIT)
        val wanted = count.coerceIn(0, MAX_PER_SUBMIT)
        val result = candidates.values.shuffled(random).take(wanted).toMutableList()
        result.forEach { used.add(it.wxId) }
        val names = result.mapTo(hashSetOf()) { it.displayName }
        var suffix = 0
        while (result.size < wanted) {
            val baseId = newId().takeIf { SnsFakePersonas.isFake(it) } ?: SnsFakePersonas.PREFIX + "local"
            var id = baseId
            while (!used.add(id)) id = baseId + "_" + ++suffix
            val baseName = newName().trim().ifEmpty { "好友" }
            var name = baseName
            while (!names.add(name)) name = baseName + ++suffix
            result.add(Person(id, name))
        }
        return result
    }
}
