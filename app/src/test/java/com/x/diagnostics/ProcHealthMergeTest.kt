package com.x.diagnostics

import android.content.SharedPreferences
import com.x.feature.FeatureRegistry
import com.x.feature.FeatureProcess
import com.x.adapt.TargetReport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 多进程诊断合并：计数相加、异常优先、进程列表可见。 */
class ProcHealthMergeTest {

    @Test
    fun `两个进程的计数相加`() {
        val spec = FeatureRegistry.of("wechat").first { it.toggleable }
        val prefs = FakePrefs()
        prefs.putString(XDiagnostics.KEY_VERSION, "8.0.80(3220)")
        prefs.putString(XDiagnostics.stateKey(spec.id), HealthState.TRIGGERED.name)
        prefs.putLong(XDiagnostics.hitsKey(spec.id), 3L)
        prefs.putString(XDiagnostics.procKey(spec.id, "main"), "3|0|TRIGGERED||1000")
        prefs.putString(XDiagnostics.procKey(spec.id, "appbrand0"), "5|2|TRIGGERED||2000")

        val health = DiagnosticsSnapshot.read(prefs, "wechat")!!.features.first { it.id == spec.id }

        assertEquals(8L, health.hits)
        assertEquals(2L, health.failures)
        assertEquals(2000L, health.lastSeenAt)
        assertEquals(listOf("appbrand0", "main"), health.procs)
    }

    @Test
    fun `任一进程异常就显示异常`() {
        val spec = FeatureRegistry.of("wechat").first { it.toggleable }
        val prefs = FakePrefs()
        prefs.putString(XDiagnostics.KEY_VERSION, "8.0.80(3220)")
        // 共享状态被后写的进程覆盖成就绪，但子进程其实失败过。
        prefs.putString(XDiagnostics.stateKey(spec.id), HealthState.READY.name)
        prefs.putString(
                XDiagnostics.procKey(spec.id, "appbrand0"),
                "1|2|ERROR|boom|2000"
        )

        val health = DiagnosticsSnapshot.read(prefs, "wechat")!!.features.first { it.id == spec.id }

        assertEquals(HealthState.ERROR, health.state)
        assertEquals("boom", health.error)
        assertTrue(health.procs.contains("appbrand0"))
    }

    @Test
    fun `关闭功能后仍展示进程当前异常`() {
        val spec = FeatureRegistry.of("wechat").first { it.toggleable }
        val prefs = FakePrefs()
        prefs.putString(XDiagnostics.KEY_VERSION, "8.0.80(3220)")
        prefs.putString(XDiagnostics.stateKey(spec.id), HealthState.DISABLED.name)
        prefs.putString(XDiagnostics.procKey(spec.id, "main"), "1|0|ERROR|boom|2000")

        val health = DiagnosticsSnapshot.read(prefs, "wechat")!!.features.first { it.id == spec.id }

        assertEquals(HealthState.ERROR, health.state)
        assertEquals("boom", health.error)
    }

    @Test
    fun `耗时字段按写入值读出`() {
        val prefs = FakePrefs()
        prefs.putString(XDiagnostics.KEY_VERSION, "8.0.80(3220)")
        prefs.putLong(XDiagnostics.KEY_PARSE_COST, 7562L)

        val snapshot = DiagnosticsSnapshot.read(prefs, "wechat")!!

        assertEquals(7562L, snapshot.parseCostMs)
    }

    @Test
    fun `解析来源只保留三种状态`() {
        assertEquals(4, AdaptSource.values().size)
        assertEquals("暂无记录", AdaptSource.NONE.label())
        assertEquals("来自缓存", AdaptSource.CACHE.label())
        assertEquals("本次扫描", AdaptSource.SCAN.label())
        assertEquals("跳过扫描", AdaptSource.DEGRADED.label())
        AdaptSource.values().forEach { assertEquals(4, it.label().length) }
        assertEquals(AdaptSource.CACHE, AdaptSource.from("cache"))
        assertEquals(AdaptSource.SCAN, AdaptSource.from("scan"))
        assertEquals(AdaptSource.DEGRADED, AdaptSource.from("degraded"))
        assertEquals(AdaptSource.NONE, AdaptSource.from("unknown"))
    }

    @Test
    fun `完整诊断快照只读取一次分区`() {
        val prefs = FakePrefs()
        prefs.putString(XDiagnostics.KEY_VERSION, "8.0.80(3220)")
        assertTrue(DiagnosticsSnapshot.read(prefs, "wechat")!!.features.isNotEmpty())
        assertEquals(1, prefs.snapshotReads)
        assertEquals(0, prefs.scalarReads)
    }

    @Test
    fun `子进程只记录适用功能且不覆盖共享状态`() {
        val prefs = FakePrefs()
        val main = FeatureRegistry.of("wechat").first {
            it.toggleable && it.processes == setOf(FeatureProcess.MAIN)
        }
        val web = FeatureRegistry.of("wechat").first { FeatureProcess.WEB in it.processes }
        prefs.putString(XDiagnostics.stateKey(main.id), HealthState.READY.name)
        prefs.putString(XDiagnostics.stateKey(web.id), HealthState.READY.name)

        XDiagnostics.recordFeatureStates(
                prefs, "wechat", TargetReport(), setOf(web.id), emptyMap(),
                processKinds = setOf(FeatureProcess.WEB), authoritative = false
        )

        assertEquals(HealthState.READY.name, prefs.getString(XDiagnostics.stateKey(main.id), null))
        assertEquals(HealthState.READY.name, prefs.getString(XDiagnostics.stateKey(web.id), null))
        assertTrue(XDiagnostics.procHealth(prefs.all, main.id).isEmpty())
        assertTrue(XDiagnostics.procHealth(prefs.all, web.id).isNotEmpty())
        assertEquals(1, prefs.applies)
    }

    @Test
    fun `关闭的功能不沿用历史已触发状态`() {
        val prefs = FakePrefs()
        val spec = FeatureRegistry.of("wechat").first {
            it.toggleable && it.processes == setOf(FeatureProcess.MAIN)
        }
        prefs.putString(XDiagnostics.stateKey(spec.id), HealthState.TRIGGERED.name)
        XDiagnostics.recordFeatureStates(
                prefs, "wechat", TargetReport(), setOf(spec.id), emptyMap(), setOf(spec.id)
        )
        assertEquals(HealthState.DISABLED.name, prefs.getString(XDiagnostics.stateKey(spec.id), null))
        assertEquals(1, prefs.applies)
    }

    @Test
    fun `可选安装失败与子进程部分可用都可见`() {
        val spec = FeatureRegistry.of("wechat").first { it.toggleable }
        val prefs = FakePrefs()
        prefs.putString(XDiagnostics.KEY_VERSION, "8.0.80(3220)")
        XDiagnostics.recordFeatureStates(prefs, "wechat", TargetReport(), setOf(spec.id), emptyMap(),
                partial = mapOf(spec.id to "可选钩子失败"))
        assertEquals(HealthState.PARTIAL, DiagnosticsSnapshot.read(prefs,"wechat")!!.features.first { it.id == spec.id }.state)
        prefs.putString(XDiagnostics.stateKey(spec.id), HealthState.READY.name)
        prefs.putString(XDiagnostics.procKey(spec.id,"child"), "0|0|PARTIAL|optional|1000")
        assertEquals(HealthState.PARTIAL, DiagnosticsSnapshot.read(prefs,"wechat")!!.features.first { it.id == spec.id }.state)
    }

    @Test
    fun `开关重新开启不能把安装失败伪装成就绪`() {
        val spec = FeatureRegistry.of("wechat").first { it.toggleable }
        val prefs = FakePrefs()
        XDiagnostics.recordFeatureStates(prefs,"wechat",TargetReport(),emptySet(),mapOf(spec.id to "required"))
        XDiagnostics.setEnabled(prefs,spec.id,false)
        XDiagnostics.setEnabled(prefs,spec.id,true)
        assertEquals(HealthState.ERROR.name,prefs.getString(XDiagnostics.stateKey(spec.id),null))
    }

    @Test fun `汇总不抹掉运行期限制且明确恢复才清除`() {
        val id = com.x.feature.wechat.WeChatFeatures.HOST_DIAGNOSTICS.id
        val prefs = FakePrefs()
        XDiagnostics.recordFeatureIssue(prefs, id, "运行期限制", false)
        XDiagnostics.recordFeatureStates(prefs, "wechat", TargetReport(), setOf(id), emptyMap())
        assertEquals(HealthState.PARTIAL.name, prefs.getString(XDiagnostics.stateKey(id), null))
        assertEquals("运行期限制", prefs.getString(XDiagnostics.errorKey(id), null))
        XDiagnostics.clearInstallIssue(prefs, id, "其他原因")
        assertEquals("运行期限制", prefs.getString(XDiagnostics.installationKey(id), null))
        XDiagnostics.clearInstallIssue(prefs, id, "运行期限制")
        assertEquals(HealthState.READY.name, prefs.getString(XDiagnostics.stateKey(id), null))
    }

    @Test fun `旧来源问题在权威汇总时清理并同步复位进程记录`() {
        val spec = FeatureRegistry.of("wechat").first {
            it.toggleable && it.processes == setOf(FeatureProcess.MAIN)
        }
        val prefs = FakePrefs()
        prefs.putString(XDiagnostics.stateKey(spec.id), HealthState.ERROR.name)
        prefs.putString(XDiagnostics.installationKey(spec.id), "接口已变化，待适配")
        prefs.putString(XDiagnostics.issueSourceKey(spec.id), "capability")
        prefs.putString(XDiagnostics.errorKey(spec.id), "接口已变化，待适配")
        prefs.edit().putBoolean(XDiagnostics.installationFailedKey(spec.id), true)
                .putBoolean(XDiagnostics.installationDeferredKey(spec.id), false)
                .putString(XDiagnostics.procKey(spec.id, "old"), "2|0|ERROR|接口已变化，待适配|1000")
                .apply()

        XDiagnostics.recordFeatureStates(
                prefs, "wechat", TargetReport(), setOf(spec.id), emptyMap()
        )

        assertEquals(HealthState.READY.name, prefs.getString(XDiagnostics.stateKey(spec.id), null))
        assertEquals(null, prefs.getString(XDiagnostics.installationKey(spec.id), null))
        assertEquals(null, prefs.getString(XDiagnostics.issueSourceKey(spec.id), null))
        assertEquals(null, prefs.getString(XDiagnostics.errorKey(spec.id), null))
        assertEquals(false, prefs.getBoolean(XDiagnostics.installationFailedKey(spec.id), false))
        val procs = XDiagnostics.procHealth(prefs.all, spec.id)
        assertEquals(2L, procs.first { it.tag == "old" }.hits)
        assertTrue(procs.all { it.state == HealthState.READY.name && it.error.isEmpty() })
    }

    @Test fun `缺来源的旧问题不被开关切换保留`() {
        val spec = FeatureRegistry.of("wechat").first {
            it.toggleable && it.processes == setOf(FeatureProcess.MAIN)
        }
        val prefs = FakePrefs()
        prefs.putString(XDiagnostics.stateKey(spec.id), HealthState.PARTIAL.name)
        prefs.putString(XDiagnostics.installationKey(spec.id), "部分接口已变化")
        prefs.putString(XDiagnostics.issueSourceKey(spec.id), "capability")
        prefs.putString(XDiagnostics.errorKey(spec.id), "部分接口已变化")

        XDiagnostics.setEnabled(prefs, spec.id, true)

        assertEquals(HealthState.READY.name, prefs.getString(XDiagnostics.stateKey(spec.id), null))
        assertEquals(null, prefs.getString(XDiagnostics.installationKey(spec.id), null))
        assertEquals(null, prefs.getString(XDiagnostics.issueSourceKey(spec.id), null))
        assertEquals(null, prefs.getString(XDiagnostics.errorKey(spec.id), null))

        prefs.putString(XDiagnostics.stateKey(spec.id), HealthState.PARTIAL.name)
        prefs.putString(XDiagnostics.installationKey(spec.id), "部分接口已变化")
        prefs.putString(XDiagnostics.issueSourceKey(spec.id), "capability")
        prefs.putString(XDiagnostics.errorKey(spec.id), "部分接口已变化")
        XDiagnostics.setEnabled(prefs, spec.id, false)
        assertEquals(HealthState.DISABLED.name, prefs.getString(XDiagnostics.stateKey(spec.id), null))
        assertEquals(null, prefs.getString(XDiagnostics.errorKey(spec.id), null))
    }

    @Test fun `无实际安装的延迟功能显示等待宿主而非关闭`() {
        val id = com.x.feature.wechat.WeChatFeatures.HOST_DIAGNOSTICS.id
        val prefs = FakePrefs()
        XDiagnostics.recordFeatureStates(prefs, "wechat", TargetReport(), emptySet(), emptyMap(),
                deferred = mapOf(id to "等待服务"))
        assertEquals(HealthState.DEFERRED.name, prefs.getString(XDiagnostics.stateKey(id), null))
        XDiagnostics.recordFeatureStates(prefs, "wechat", TargetReport(), emptySet(), emptyMap())
        assertEquals(HealthState.DEFERRED.name, prefs.getString(XDiagnostics.stateKey(id), null))
    }

    @Test fun `安装汇总问题可在确认重装后恢复且运行期问题继续保留`() {
        val id = com.x.feature.wechat.WeChatFeatures.HOST_DIAGNOSTICS.id
        val prefs = FakePrefs()
        XDiagnostics.recordFeatureStates(prefs, "wechat", TargetReport(), emptySet(), mapOf(id to "安装失败"))
        val previous = XDiagnostics.installationIssue(prefs, id)
        assertEquals("安装失败", previous)
        XDiagnostics.clearRecoveredInstallation(prefs, id, previous)
        XDiagnostics.recordFeatureStates(prefs, "wechat", TargetReport(), setOf(id), emptyMap())
        assertEquals(HealthState.READY.name, prefs.getString(XDiagnostics.stateKey(id), null))
        XDiagnostics.recordFeatureIssue(prefs, id, "运行失败", true)
        XDiagnostics.clearRecoveredInstallation(prefs, id, previous)
        XDiagnostics.recordFeatureStates(prefs, "wechat", TargetReport(), setOf(id), emptyMap())
        assertEquals(HealthState.ERROR.name, prefs.getString(XDiagnostics.stateKey(id), null))
        assertEquals("运行失败", prefs.getString(XDiagnostics.errorKey(id), null))
    }

    /** 内存版 SharedPreferences，够读快照用。 */
    private class FakePrefs : SharedPreferences {
        private val map = LinkedHashMap<String, Any?>()
        var snapshotReads = 0
        var scalarReads = 0
        var applies = 0

        fun putString(key: String, value: String) {
            map[key] = value
        }

        fun putLong(key: String, value: Long) {
            map[key] = value
        }

        override fun getAll(): MutableMap<String, *> {
            snapshotReads++
            return LinkedHashMap(map)
        }

        override fun getString(key: String, defValue: String?): String? {
            scalarReads++
            return map[key] as? String ?: defValue
        }

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
                map[key] as? MutableSet<String> ?: defValues

        override fun getInt(key: String, defValue: Int): Int {
            scalarReads++
            return map[key] as? Int ?: defValue
        }

        override fun getLong(key: String, defValue: Long): Long {
            scalarReads++
            return map[key] as? Long ?: defValue
        }

        override fun getFloat(key: String, defValue: Float): Float = map[key] as? Float ?: defValue

        override fun getBoolean(key: String, defValue: Boolean): Boolean =
                map[key] as? Boolean ?: defValue

        override fun contains(key: String): Boolean = map.containsKey(key)

        override fun edit(): SharedPreferences.Editor = FakeEditor()

        override fun registerOnSharedPreferenceChangeListener(
                listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(
                listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) = Unit

        private inner class FakeEditor : SharedPreferences.Editor {
            private val puts = LinkedHashMap<String, Any?>()
            private val removals = mutableSetOf<String>()
            private var clear = false

            override fun putString(key: String, value: String?) = apply {
                puts[key] = value
            }

            override fun putStringSet(key: String, values: MutableSet<String>?) = apply {
                puts[key] = values
            }

            override fun putInt(key: String, value: Int) = apply {
                puts[key] = value
            }

            override fun putLong(key: String, value: Long) = apply {
                puts[key] = value
            }

            override fun putFloat(key: String, value: Float) = apply {
                puts[key] = value
            }

            override fun putBoolean(key: String, value: Boolean) = apply {
                puts[key] = value
            }

            override fun remove(key: String) = apply {
                removals.add(key)
            }

            override fun clear() = apply {
                clear = true
            }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                applies++
                if (clear) map.clear()
                removals.forEach { map.remove(it) }
                map.putAll(puts)
            }
        }
    }
}
