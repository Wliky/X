package com.x.adapt

/** 一次目标解析的逐项记录与统计。 */
class TargetReport {

    /** 单条解析记录。 */
    class Entry(
            val id: String,
            val status: TargetStatus,
            val source: ResolutionSource,
            val descriptor: String,
            val literals: List<String>,
            /** 目标中文名。 */
            val label: String
    ) {

        /** id 后跟中文名，没名字时只给 id。 */
        fun display(): String = if (label.isBlank()) id else "$id $label"

        /** 页面只区分命中与缺失，定位失败原因放到说明里。 */
        fun result(): String = if (status == TargetStatus.RESOLVED) "命中" else "缺失"

        /** 缺失项的说明，不使用阻塞、歧义等状态标签。 */
        fun detail(): String = when (status) {
            TargetStatus.RESOLVED -> descriptor
            TargetStatus.AMBIGUOUS -> "多个候选，无法确认" +
                    descriptor.takeIf { it.isNotBlank() }?.let { "：$it" }.orEmpty()
            TargetStatus.BLOCKED -> "依赖接口未定位" +
                    descriptor.takeIf { it.isNotBlank() }?.let { "：$it" }.orEmpty()
            TargetStatus.OPTIONAL_MISSING -> "未命中" +
                    descriptor.takeIf { it.isNotBlank() }?.let { "：$it" }.orEmpty()
            TargetStatus.MISSING -> descriptor.ifBlank { "未命中" }
        }
    }

    private val entries = ArrayList<Entry>()

    /** 命中一个目标。 */
    fun resolved(
            id: String,
            source: ResolutionSource,
            descriptor: String,
            literals: List<String>,
            label: String
    ) {
        entries.add(Entry(id, TargetStatus.RESOLVED, source, descriptor, literals, label))
    }

    /** 必需目标缺失。 */
    fun missing(id: String, descriptor: String, label: String) {
        entries.add(
                Entry(id, TargetStatus.MISSING, ResolutionSource.NONE, descriptor, emptyList(), label)
        )
    }

    /** 可选目标缺失。 */
    fun optionalMissing(id: String, descriptor: String, label: String) {
        entries.add(
                Entry(
                        id, TargetStatus.OPTIONAL_MISSING, ResolutionSource.NONE, descriptor,
                        emptyList(), label
                )
        )
    }

    /** 候选分不出主次。 */
    fun ambiguous(id: String, descriptor: String, label: String) {
        entries.add(
                Entry(id, TargetStatus.AMBIGUOUS, ResolutionSource.NONE, descriptor, emptyList(), label)
        )
    }

    /** 依赖未定位或成员不可用。 */
    fun blocked(id: String, descriptor: String, label: String) {
        entries.add(
                Entry(id, TargetStatus.BLOCKED, ResolutionSource.NONE, descriptor, emptyList(), label)
        )
    }

    /** 合并另一份报告。 */
    fun merge(other: TargetReport?) {
        if (other == null || other === this) return
        entries.addAll(other.entries)
    }

    /** 按状态计数。 */
    fun count(status: TargetStatus): Int = entries.count { it.status == status }

    /** 按来源计数，只统计命中项。 */
    fun count(source: ResolutionSource): Int =
            entries.count { it.status == TargetStatus.RESOLVED && it.source == source }

    /** 按 id 取状态，同一 id 有多条时返回第一条非命中项。 */
    fun statusOf(id: String): TargetStatus? {
        if (id.isBlank()) return null
        var result: TargetStatus? = null
        for (entry in entries) {
            if (entry.id != id) continue
            if (entry.status != TargetStatus.RESOLVED) return entry.status
            result = entry.status
        }
        return result
    }

    /** 指定状态的目标 id。 */
    fun idsWith(status: TargetStatus): List<String> =
            entries.filter { it.status == status }.map { it.id }

    /** 所有未能交付的目标。 */
    fun unresolvedIds(): List<String> = entries.filter { it.status != TargetStatus.RESOLVED }
            .map { it.id }.distinct()

    /** 会阻塞功能的目标；可选缺失只记录在接口明细，不单独判功能不可用。 */
    fun blockingUnresolvedIds(): List<String> = entries.filter {
        it.status != TargetStatus.RESOLVED && it.status != TargetStatus.OPTIONAL_MISSING
    }.map { it.id }.distinct()

    /** 成员名仍按字面量写死的命中目标，跨版本最先断的就是这批。 */
    fun idsWithLiteralNames(): List<String> =
            entries.filter {
                it.status == TargetStatus.RESOLVED && it.literals.isNotEmpty()
            }.map { it.id }.distinct()

    /** 全部记录。 */
    fun entries(): List<Entry> = entries.toList()

    /** 目标 id 加中文名，报告里没有这条记录时只给 id。 */
    fun displayOf(id: String): String =
            entries.firstOrNull { it.id == id }?.display() ?: id

    /** 页面统计把派生结果计入自动适配，只显示自动、命中与缺失。 */
    fun summary(): String {
        val missing = entries.count { it.status != TargetStatus.RESOLVED }
        val auto = count(ResolutionSource.AUTO) + count(ResolutionSource.DERIVED)
        return "自动 $auto" +
                " / 命中 ${count(TargetStatus.RESOLVED)}" +
                " / 缺失 $missing"
    }

    /** 逐目标描述符，格式 `id=描述符`；命中数相同时靠它分辨目标是否换了。 */
    fun descriptorLines(): List<String> =
            entries.filter { it.status == TargetStatus.RESOLVED }
                    .map { it.id + "=" + it.descriptor }

    /** 脚本读的一行统计，字段名固定为 ASCII。 */
    fun machineSummary(): String = "adaptation auto=${count(ResolutionSource.AUTO)}" +
            " derived=${count(ResolutionSource.DERIVED)}" +
            " missing=${count(TargetStatus.MISSING)}" +
            " optional_missing=${count(TargetStatus.OPTIONAL_MISSING)}"
}
