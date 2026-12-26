package com.x.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class FeatureCapabilityTest {

    private lateinit var prefs: MemoryPreferences

    @Before
    fun setUp() {
        prefs = MemoryPreferences()
        XDiagnostics.reset(prefs)
        XDiagnostics.bind(prefs)
        FeatureCapability.bind(prefs)
    }

    @Test
    fun requiredMissingBlocksAndWritesError() {
        val id = "cap_required_missing"
        val ok = FeatureCapability.verify(
                id,
                prefs,
                required = listOf(FeatureCapability.Check("消息存储") { false }),
                optional = listOf(FeatureCapability.Check("引用入口") { true })
        )

        assertFalse(ok)
        val error = prefs.getString(XDiagnostics.installationKey(id), null)
        assertTrue(error!!.startsWith(FeatureCapability.CHANGED))
        assertTrue(error.contains("消息存储"))
        assertTrue(prefs.getBoolean(XDiagnostics.installationFailedKey(id), false))
        assertEquals(HealthState.ERROR.name, prefs.getString(XDiagnostics.stateKey(id), null))
    }

    @Test
    fun optionalMissingKeepsFeatureAvailableAsPartial() {
        val id = "cap_optional_missing"
        val ok = FeatureCapability.verify(
                id,
                prefs,
                required = listOf(FeatureCapability.Check("消息存储") { true }),
                optional = listOf(
                        FeatureCapability.Check("引用入口") { false },
                        FeatureCapability.Check("语音入口") { false }
                )
        )

        assertTrue(ok)
        val error = prefs.getString(XDiagnostics.installationKey(id), null)
        assertEquals(
                FeatureCapability.PARTIAL_CHANGED + "：引用入口、语音入口",
                error
        )
        assertFalse(prefs.getBoolean(XDiagnostics.installationFailedKey(id), true))
        assertEquals(HealthState.PARTIAL.name, prefs.getString(XDiagnostics.stateKey(id), null))
    }

    @Test
    fun allReadyClearsPreviousCapabilityIssue() {
        val id = "cap_ready_clears"
        XDiagnostics.recordFeatureIssue(
                prefs, id, FeatureCapability.PARTIAL_CHANGED + "：引用入口", required = false,
                source = "capability"
        )
        val ok = FeatureCapability.verify(
                id,
                prefs,
                optional = listOf(FeatureCapability.Check("引用入口") { true })
        )

        assertTrue(ok)
        assertNull(prefs.getString(XDiagnostics.installationKey(id), null))
        assertNull(prefs.getString(XDiagnostics.errorKey(id), null))
    }

    @Test
    fun runtimeFailureDeduplicatesAndClearsByPrefix() {
        val id = "cap_runtime_dedupe"
        FeatureCapability.runtimeFailure(id, "发送失败")
        val afterFirst = prefs.applyCount
        FeatureCapability.runtimeFailure(id, "发送失败")
        assertEquals(afterFirst, prefs.applyCount)

        FeatureCapability.clearRuntime(id, "发送")
        assertNull(prefs.getString(XDiagnostics.installationKey(id), null))

        FeatureCapability.runtimeFailure(id, "发送失败")
        assertTrue(prefs.getString(XDiagnostics.installationKey(id), null) == "发送失败")
    }

    @Test
    fun runtimeFailureDoesNotOverrideRequiredFailure() {
        val id = "cap_runtime_required"
        XDiagnostics.recordFeatureIssue(prefs, id, "必需钩子缺失", required = true, source = "install")
        val before = prefs.applyCount

        FeatureCapability.runtimeFailure(id, "发送失败")
        assertEquals(before, prefs.applyCount)
        assertEquals("必需钩子缺失", prefs.getString(XDiagnostics.installationKey(id), null))

        FeatureCapability.clearRuntime(id, "发送")
        assertEquals("必需钩子缺失", prefs.getString(XDiagnostics.installationKey(id), null))
    }

    @Test
    fun runtimeFailureWritesPartialStateWhenHealthy() {
        val id = "cap_runtime_partial"
        FeatureCapability.runtimeFailure(id, "扫码入口未命中", required = false)

        assertEquals("扫码入口未命中", prefs.getString(XDiagnostics.installationKey(id), null))
        assertFalse(prefs.getBoolean(XDiagnostics.installationFailedKey(id), true))
        assertEquals(HealthState.PARTIAL.name, prefs.getString(XDiagnostics.stateKey(id), null))
    }

    @Test
    fun classPresentChecksLoaderWithoutInitializing() {
        assertTrue(FeatureCapability.classPresent(javaClass.classLoader, "java.lang.String"))
        assertFalse(FeatureCapability.classPresent(javaClass.classLoader, "com.x.MissingClassForTest"))
    }
}
