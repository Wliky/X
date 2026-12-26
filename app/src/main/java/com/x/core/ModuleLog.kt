package com.x.core

import android.util.Log
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal const val MODULE_LOG_SAMPLE_MARK = "[敏感采样]"
internal const val MODULE_LOG_MAX_ENTRIES = 2000
internal const val MODULE_LOG_RETENTION_MS = 7L * 24 * 60 * 60 * 1000

/** 一条模块日志记录。 */
internal data class ModuleLogEntry(
        val id: Long = 0L,
        val time: Long,
        val priority: Int,
        val tag: String,
        val process: String,
        val message: String,
        val sampled: Boolean = false
)

/** 模块日志级别筛选。 */
internal enum class ModuleLogLevelFilter(val label: String, val priority: Int?) {
    ALL("全部", null),
    ERROR("错误", Log.ERROR),
    WARN("警告", Log.WARN),
    INFO("信息", Log.INFO),
    DEBUG("调试", Log.DEBUG);

    fun matches(entry: ModuleLogEntry): Boolean {
        val target = priority ?: return true
        return normalizedPriority(entry.priority) == target
    }
}

internal fun normalizedPriority(priority: Int): Int = when {
    priority >= Log.ERROR -> Log.ERROR
    priority >= Log.WARN -> Log.WARN
    priority >= Log.INFO -> Log.INFO
    else -> Log.DEBUG
}

internal fun moduleLogLevelLabel(priority: Int): String = when (normalizedPriority(priority)) {
    Log.ERROR -> "错误"
    Log.WARN -> "警告"
    Log.INFO -> "信息"
    else -> "调试"
}

internal fun moduleLogLevelName(priority: Int): String = when (normalizedPriority(priority)) {
    Log.ERROR -> "ERROR"
    Log.WARN -> "WARN"
    Log.INFO -> "INFO"
    else -> "DEBUG"
}

/** 按级别、标签和关键词筛选日志，保持原有顺序。 */
internal fun filterModuleLogs(
        entries: List<ModuleLogEntry>,
        level: ModuleLogLevelFilter = ModuleLogLevelFilter.ALL,
        tag: String? = null,
        query: String = ""
): List<ModuleLogEntry> {
    val keyword = query.trim()
    return entries.filter { entry ->
        level.matches(entry) && (tag == null || entry.tag == tag) && (keyword.isEmpty() ||
                entry.message.contains(keyword, ignoreCase = true) ||
                entry.tag.contains(keyword, ignoreCase = true) ||
                entry.process.contains(keyword, ignoreCase = true))
    }
}

/** 当前日志集合里出现过的标签。 */
internal fun moduleLogTags(entries: List<ModuleLogEntry>): List<String> =
        entries.map { it.tag }.filter { it.isNotBlank() }.distinct().sorted()

/** 各查看级别在当前日志集合中的条数。 */
internal fun moduleLogLevelCounts(entries: List<ModuleLogEntry>): Map<ModuleLogLevelFilter, Int> =
        ModuleLogLevelFilter.entries.associateWith { filter -> entries.count(filter::matches) }

/** 一组相邻的相同日志。 */
internal data class ModuleLogGroup(val entries: List<ModuleLogEntry>) {
    val entry: ModuleLogEntry get() = entries.first()
    val count: Int get() = entries.size
}

/** 把相邻且级别、标签、进程、正文都相同的日志合并成一组。 */
internal fun groupModuleLogs(entries: List<ModuleLogEntry>): List<ModuleLogGroup> {
    if (entries.isEmpty()) return emptyList()
    val groups = ArrayList<ModuleLogGroup>()
    var start = 0
    for (index in 1..entries.size) {
        val same = index < entries.size && sameLog(entries[index - 1], entries[index])
        if (same) continue
        groups.add(ModuleLogGroup(entries.subList(start, index)))
        start = index
    }
    return groups
}

private fun sameLog(first: ModuleLogEntry, second: ModuleLogEntry): Boolean =
        normalizedPriority(first.priority) == normalizedPriority(second.priority) &&
                first.tag == second.tag &&
                first.process == second.process &&
                first.message == second.message &&
                first.sampled == second.sampled

private fun fullTimeFormat(): SimpleDateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
private fun shortTimeFormat(): SimpleDateFormat = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

internal fun formatModuleLogTime(time: Long, full: Boolean = false): String =
        (if (full) fullTimeFormat() else shortTimeFormat()).format(Date(time))

internal fun formatModuleLogEntry(entry: ModuleLogEntry): String = buildString {
    append(formatModuleLogTime(entry.time, full = true))
    append(" [").append(moduleLogLevelName(entry.priority)).append("]")
    append(" [").append(entry.process).append("]")
    append(" [").append(entry.tag).append("] ")
    append(entry.message)
}

internal fun formatModuleLogText(entries: List<ModuleLogEntry>): String =
        entries.joinToString("\n") { formatModuleLogEntry(it) }

/** 导出 ZIP 所需的日志与环境信息。 */
internal fun buildModuleLogZip(entries: List<ModuleLogEntry>, environment: String): ByteArray {
    val out = ByteArrayOutputStream()
    ZipOutputStream(out).use { zip ->
        zip.putNextEntry(ZipEntry("module.log"))
        zip.write(formatModuleLogText(entries).toByteArray(Charsets.UTF_8))
        zip.closeEntry()
        zip.putNextEntry(ZipEntry("environment.txt"))
        zip.write(environment.toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }
    return out.toByteArray()
}

internal fun moduleLogZipName(time: Long): String =
        "x-module-logs-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(time)) + ".zip"

internal data class ModuleLogEnvironment(
        val moduleVersion: String,
        val hostLabel: String,
        val hostPackage: String,
        val android: String,
        val device: String,
        val exportedAt: Long,
        val logCount: Int,
        val filter: String,
        val processes: List<String>,
        val sampleEnabled: Boolean,
        val containsSamples: Boolean
)

internal fun moduleLogEnvironmentText(environment: ModuleLogEnvironment): String = buildString {
    appendLine("模块版本：${environment.moduleVersion}")
    appendLine("宿主：${environment.hostLabel} (${environment.hostPackage})")
    appendLine("Android：${environment.android}")
    appendLine("设备：${environment.device}")
    appendLine("导出时间：${fullTimeFormat().format(Date(environment.exportedAt))}")
    appendLine("日志条数：${environment.logCount}")
    appendLine("进程：${environment.processes.joinToString("、").ifEmpty { "未知" }}")
    appendLine("筛选：${environment.filter}")
    appendLine("敏感采样开关：${if (environment.sampleEnabled) "开" else "关"}")
    appendLine("包含采样日志：${if (environment.containsSamples) "是" else "否"}")
}
