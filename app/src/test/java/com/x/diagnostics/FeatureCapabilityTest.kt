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
    fun legacyCapabilityErrorDoesNotBlockRuntimeFailure() {
        val id = "cap_runtime_legacy"
        prefs.edit()
                .putString(XDiagnostics.installationKey(id), "接口已变化，待适配")
                .putString(XDiagnostics.issueSourceKey(id), "capability")
                .putBoolean(XDiagnostics.installationFailedKey(id), true)
                .apply()

        FeatureCapability.runtimeFailure(id, "发送失败")

        assertEquals("发送失败", prefs.getString(XDiagnostics.installationKey(id), null))
        assertEquals("runtime", prefs.getString(XDiagnostics.issueSourceKey(id), null))
        assertEquals(HealthState.PARTIAL.name, prefs.getString(XDiagnostics.stateKey(id), null))
    }
}
