package com.x.adapt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 目标注册表单测。 */
class TargetRegistryTest {

    private val loader: ClassLoader = requireNotNull(javaClass.classLoader)

    private fun locator(
            name: String,
            score: Double,
            vararg members: String
    ): Locator<String> = object : Locator<String> {
        override val id: String = "test.$name"
        override fun find(context: ResolveContext): List<Candidate<String>> =
                members.map { Candidate.of(it, score, id, ResolutionSource.AUTO, it) }
    }

    private fun registry(vararg specs: TargetSpec<*>): TargetRegistry {
        val registry = TargetRegistry()
        specs.forEach { registry.register(it) }
        return registry
    }

    private fun failingLocator(): Locator<String> = object : Locator<String> {
        override val id = "test.failure"
        override fun find(context: ResolveContext): List<Candidate<String>> =
                throw IllegalStateException("定位器失败")
    }

    private fun spec(
            id: String,
            vararg locators: Locator<String>
    ): TargetSpec<String> = TargetSpec.Builder<String>(id, TargetKind.METHOD)
            .apply { locators.forEach { locator(it) } }
            .build()

    @Test
    fun `唯一命中即交付`() {
        val result = registry(spec("a", locator("one", 100.0, "m"))).resolve(loader)
        assertEquals(TargetStatus.RESOLVED, result.get("a")?.status)
        assertEquals("m", result.value("a"))
    }

    @Test
    fun `同分候选记歧义且不交付`() {
        val result = registry(
                spec("a", locator("dup", 100.0, "m1", "m2"))
        ).resolve(loader)
        assertEquals(TargetStatus.AMBIGUOUS, result.get("a")?.status)
        assertNull(result.value("a"))
    }

    @Test
    fun `前一个定位器歧义时继续问下一个`() {
        val result = registry(
                spec("a", locator("dup", 100.0, "m1", "m2"), locator("exact", 100.0, "m3"))
        ).resolve(loader)
        assertEquals(TargetStatus.RESOLVED, result.get("a")?.status)
        assertEquals("m3", result.value("a"))
    }

    @Test
    fun `分差足够时取高分候选`() {
        val result = registry(
                spec("a", locator("ranked", 100.0, "m1"), locator("weak", 60.0, "m2"))
        ).resolve(loader)
        assertEquals("m1", result.value("a"))
    }

    @Test
    fun `依赖未命中时下游记阻塞`() {
        val downstream = TargetSpec.Builder<String>("b", TargetKind.METHOD)
                .locator(locator("one", 100.0, "m"))
                .dependsOn("a")
                .build()
        val result = registry(spec("a", locator("none", 100.0)), downstream)
                .resolve(loader)
        assertEquals(TargetStatus.MISSING, result.get("a")?.status)
        assertEquals(TargetStatus.BLOCKED, result.get("b")?.status)
    }

    @Test
    fun `可选目标缺失只降级`() {
        val optional = TargetSpec.Builder<String>("a", TargetKind.METHOD)
                .locator(locator("none", 100.0))
                .optional()
                .build()
        val result = registry(optional).resolve(loader)
        assertEquals(TargetStatus.OPTIONAL_MISSING, result.get("a")?.status)
        assertEquals(1, result.report.count(TargetStatus.OPTIONAL_MISSING))
    }

    @Test
    fun `可选缺失只进接口明细不阻塞功能`() {
        val optional = TargetSpec.Builder<String>("a", TargetKind.METHOD)
                .locator(locator("none", 100.0))
                .optional()
                .build()
        val report = registry(optional).resolve(loader).report
        assertEquals(listOf("a"), report.unresolvedIds())
        assertTrue(report.blockingUnresolvedIds().isEmpty())
        val entry = report.entries().single()
        assertEquals("缺失", entry.result())
        assertTrue(entry.detail().startsWith("未命中"))
        assertEquals("自动 0 / 命中 0 / 缺失 1", report.summary())
    }

    @Test
    fun `歧义原因写进说明而状态仍是缺失`() {
        val report = registry(spec("a", locator("dup", 100.0, "m1", "m2"))).resolve(loader).report
        val entry = report.entries().single()
        assertEquals("缺失", entry.result())
        assertTrue(entry.detail().contains("多个候选，无法确认"))
        assertTrue(report.summary().endsWith("缺失 1"))
        assertTrue(!report.summary().contains("歧义"))
    }

    @Test
    fun `多值目标全部交付`() {
        val many = TargetSpec.Builder<String>("a", TargetKind.METHOD)
                .locator(locator("all", 100.0, "m1", "m2", "m3"))
                .many()
                .build()
        val result = registry(many).resolve(loader)
        assertEquals(TargetStatus.RESOLVED, result.get("a")?.status)
        assertEquals(listOf("m1", "m2", "m3"), result.values("a"))
    }

    @Test
    fun `低于阈值的候选不算命中`() {
        val result = registry(spec("a", locator("weak", 50.0, "m")))
                .resolve(loader)
        assertEquals(TargetStatus.MISSING, result.get("a")?.status)
    }

    @Test
    fun `报告按来源与状态统计`() {
        val result = registry(
                spec("a", locator("one", 100.0, "m1")),
                spec("b", locator("none", 100.0))
        ).resolve(loader)
        assertEquals(1, result.report.count(ResolutionSource.AUTO))
        assertEquals(1, result.report.count(TargetStatus.MISSING))
        assertTrue(result.report.summary().contains("自动 1"))
        assertEquals(listOf("b"), result.report.idsWith(TargetStatus.MISSING))
    }

    @Test
    fun `限定目标时只解析选中目标及其依赖`() {
        val dependent = TargetSpec.Builder<String>("b", TargetKind.METHOD)
                .locator(locator("b", 100.0, "b"))
                .dependsOn("a")
                .build()
        val targets = registry(
                spec("a", locator("a", 100.0, "a")), dependent,
                spec("unused", locator("unused", 100.0, "unused"))
        )
        val result = targets.resolve(ResolveContext(loader), setOf("b"))
        assertEquals("a", result.value("a"))
        assertEquals("b", result.value("b"))
        assertNull(result.get("unused"))
        assertEquals(2, result.targets().size)
    }

    @Test
    fun `入口不需要目标时不触发整表解析`() {
        val result = registry(spec("unused", locator("unused", 100.0, "unused")))
                .resolve(ResolveContext(loader), emptySet())
        assertTrue(result.targets().isEmpty())
    }

    @Test
    fun `耗时定位开始前先报告当前目标并最终报告完成`() {
        val events = ArrayList<String>()
        val locator = object : Locator<String> {
            override val id = "test.slow"
            override fun find(context: ResolveContext): List<Candidate<String>> {
                events.add("resolve")
                return listOf(Candidate.of("method", 100.0, id, ResolutionSource.AUTO, "method"))
            }
        }
        registry(spec("target", locator)).resolve(ResolveContext(loader, onProgress = { done, total, id, _ ->
            events.add("$done/$total:$id")
        }))
        assertEquals(listOf("0/1:target", "resolve", "1/1:target"), events)
    }

    @Test
    fun `定位器异常保留已命中结果且继续解析后续目标`() {
        val result = registry(
                spec("before", locator("before", 100.0, "first")),
                spec("broken", failingLocator()),
                spec("after", locator("after", 100.0, "last"))
        ).resolve(loader)
        assertEquals("first", result.value("before"))
        assertEquals("last", result.value("after"))
        assertEquals(TargetStatus.BLOCKED, result.get("broken")?.status)
        assertTrue(result.get("broken")!!.descriptor.contains("定位器失败"))
        assertEquals(2, result.report.count(TargetStatus.RESOLVED))
        assertEquals(1, result.report.count(TargetStatus.BLOCKED))
    }

    @Test
    fun `依赖定位器异常只阻塞依赖链`() {
        val downstream = TargetSpec.Builder<String>("dependent", TargetKind.METHOD)
                .locator(locator("dependent", 100.0, "dependent"))
                .dependsOn("broken")
                .build()
        val result = registry(downstream, spec("broken", failingLocator()),
                spec("independent", locator("independent", 100.0, "ok"))).resolve(loader)
        assertEquals(TargetStatus.BLOCKED, result.get("broken")?.status)
        assertEquals(TargetStatus.BLOCKED, result.get("dependent")?.status)
        assertTrue(result.get("dependent")!!.descriptor.contains("broken"))
        assertEquals("ok", result.value("independent"))
    }

    @Test
    fun `多值目标异常同样隔离且增量会话不会残留解析栈`() {
        val broken = TargetSpec.Builder<String>("broken", TargetKind.METHOD)
                .locator(failingLocator()).many().build()
        val session = registry(broken, spec("valid", locator("valid", 100.0, "ok")))
                .session(ResolveContext(loader))
        assertEquals(TargetStatus.BLOCKED, session.resolve("broken")?.status)
        assertEquals("ok", session.resolve("valid")?.value)
        assertEquals(TargetStatus.BLOCKED, session.resolve("broken")?.status)
        assertEquals(2, session.result().targets().size)
    }

    @Test
    fun `循环依赖仍被拒绝且不影响独立目标`() {
        val first = TargetSpec.Builder<String>("a", TargetKind.METHOD)
                .locator(locator("a", 100.0, "a")).dependsOn("b").build()
        val second = TargetSpec.Builder<String>("b", TargetKind.METHOD)
                .locator(locator("b", 100.0, "b")).dependsOn("a").build()
        val result = registry(first, second, spec("valid", locator("valid", 100.0, "ok")))
                .resolve(loader)
        assertEquals(TargetStatus.BLOCKED, result.get("a")?.status)
        assertEquals(TargetStatus.BLOCKED, result.get("b")?.status)
        assertEquals("ok", result.value("valid"))
    }
}
