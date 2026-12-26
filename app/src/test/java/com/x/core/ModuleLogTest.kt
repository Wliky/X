package com.x.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream

class ModuleLogTest {

    private val entries = listOf(
            ModuleLogEntry(1, 1_700_000_000_000, android.util.Log.INFO, "X/Pay", "com.tencent.mm", "红包领取成功", false),
            ModuleLogEntry(2, 1_700_000_001_000, android.util.Log.WARN, "X/Pay", "com.tencent.mm:appbrand0", "接口超时", false),
            ModuleLogEntry(3, 1_700_000_002_000, android.util.Log.ERROR, "X/Data", "com.tencent.mm", "写入失败 Wxid_Abcd1234", true)
    )

    @Test
    fun `按级别标签和关键词筛选并保持顺序`() {
        assertEquals(listOf(3L), filterModuleLogs(entries, ModuleLogLevelFilter.ERROR).map { it.id })
        assertEquals(listOf(2L), filterModuleLogs(entries, ModuleLogLevelFilter.WARN).map { it.id })
        assertEquals(listOf(2L), filterModuleLogs(entries, tag = "X/Pay", query = "超时").map { it.id })
        assertEquals(listOf(2L), filterModuleLogs(entries, query = "APPBRAND").map { it.id })
        assertEquals(listOf(1L, 2L), filterModuleLogs(entries, tag = "X/Pay").map { it.id })
        assertTrue(filterModuleLogs(entries, query = "不存在").isEmpty())
    }

    @Test
    fun `标签去重排序并忽略空白`() {
        val tags = moduleLogTags(entries + ModuleLogEntry(4, 0, android.util.Log.DEBUG, " ", "", "x"))
        assertEquals(listOf("X/Data", "X/Pay"), tags)
    }

    @Test
    fun `文本格式包含时间级别进程标签与正文`() {
        val text = formatModuleLogEntry(entries[2])
        assertTrue(text.contains("[ERROR]"))
        assertTrue(text.contains("[com.tencent.mm]"))
        assertTrue(text.contains("[X/Data]"))
        assertTrue(text.contains("写入失败 Wxid_Abcd1234"))
        assertEquals(23, formatModuleLogTime(1_700_000_000_000, full = true).length)
        assertEquals(18, formatModuleLogTime(1_700_000_000_000).length)
        assertEquals(2, formatModuleLogText(entries.take(2)).lines().size)
    }

    @Test
    fun `压缩包包含日志与环境信息`() {
        val environment = moduleLogEnvironmentText(ModuleLogEnvironment(
                moduleVersion = "2.7.0",
                hostLabel = "微信 8.0.81",
                hostPackage = "com.tencent.mm",
                android = "Android 15 (API 35)",
                device = "Test",
                exportedAt = 1_700_000_000_000,
                logCount = entries.size,
                filter = "全部",
                processes = listOf("com.tencent.mm", "com.tencent.mm:appbrand0"),
                sampleEnabled = false,
                containsSamples = true
        ))
        assertTrue(environment.contains("模块版本：2.7.0"))
        assertTrue(environment.contains("com.tencent.mm:appbrand0"))
        assertTrue(environment.contains("包含采样日志：是"))
        val zip = buildModuleLogZip(entries, environment)
        val contents = HashMap<String, String>()
        ZipInputStream(ByteArrayInputStream(zip)).use { input ->
            while (true) {
                val entry = input.nextEntry ?: break
                contents[entry.name] = input.readBytes().toString(Charsets.UTF_8)
            }
        }
        assertNotNull(contents["module.log"])
        assertNotNull(contents["environment.txt"])
        assertEquals(3, contents.getValue("module.log").lines().size)
        assertEquals(environment, contents.getValue("environment.txt"))
        assertTrue(Regex("x-module-logs-\\d{8}-\\d{6}\\.zip").matches(moduleLogZipName(1_700_000_000_000)))
    }

    @Test
    fun `归一化级别并格式化采样标记`() {
        assertEquals(android.util.Log.ERROR, normalizedPriority(android.util.Log.ASSERT))
        assertEquals("错误", moduleLogLevelLabel(android.util.Log.ASSERT))
        assertEquals("调试", moduleLogLevelLabel(android.util.Log.VERBOSE))
        assertFalse(ModuleLogLevelFilter.INFO.matches(entries[2]))
        assertTrue(ModuleLogLevelFilter.ALL.matches(entries[0]))
    }

    @Test
    fun `统计各查看级别的日志数量`() {
        val counts = moduleLogLevelCounts(entries)
        assertEquals(3, counts[ModuleLogLevelFilter.ALL])
        assertEquals(1, counts[ModuleLogLevelFilter.ERROR])
        assertEquals(1, counts[ModuleLogLevelFilter.WARN])
        assertEquals(1, counts[ModuleLogLevelFilter.INFO])
        assertEquals(0, counts[ModuleLogLevelFilter.DEBUG])
    }

    @Test
    fun `相邻相同日志合并而不同位置不合并`() {
        val repeat = ModuleLogEntry(5, 1_700_000_003_000, android.util.Log.WARN,
                "X/Pay", "com.tencent.mm:appbrand0", "接口超时", false)
        val groups = groupModuleLogs(listOf(entries[0], entries[1], repeat, entries[2]))
        assertEquals(listOf(1, 2, 1), groups.map { it.count })
        assertEquals(2L, groups[1].entry.id)
        assertEquals(repeat, groups[1].entries.last())

        val split = groupModuleLogs(entries + entries[0].copy(id = 6))
        assertEquals(4, split.size)
        assertTrue(split.all { it.count == 1 })
    }
}
