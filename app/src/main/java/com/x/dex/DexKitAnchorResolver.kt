package com.x.dex

import android.app.ActivityManager
import android.content.Context
import android.os.SystemClock
import com.x.core.XLog
import com.x.rule.AnchorRule
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.result.MethodData
import java.lang.reflect.Method

/** 原生引擎初始化与异常释放。 */
internal fun <T : AutoCloseable> initializeDexResource(open: () -> T, initialize: (T) -> Unit): T {
    val resource = open()
    try {
        initialize(resource)
        return resource
    } catch (failure: Throwable) {
        try { resource.close() } catch (closeFailure: Throwable) {
            if (closeFailure !== failure) failure.addSuppressed(closeFailure)
        }
        throw failure
    }
}

/** DexKit 锚点解析与描述符缓存。 */
class DexKitAnchorResolver(
        private val host: Context,
        private val moduleApk: String?,
        private val apkPath: String,
        cache: DexCacheStore?,
        private val recheck: Boolean = false,
        scanVeto: String? = null,
        private val expectedDexFingerprint: String? = null,
        private val onIndexing: ((ready: Boolean) -> Unit)? = null,
        rules: List<AnchorRule> = emptyList(),
        inputs: LoadedDexInputs? = null
) : CachedAnchorResolver<MethodData>(cache?.let(::BufferedDexCache), recheck, scanVeto) {
    override val engineName = "dexkit"
    // 一次适配内多次建会话时复用同一份 dex 输入快照，省掉重复的类加载器遍历与文件状态查询。
    private val inputs = inputs ?: LoadedDexInputs.capture(host.classLoader)
    @Volatile private var bridge: DexKitBridge? = null
    private val queries = DexKitQueries(::obtainBridge,
            { rules.filter { recheck || !hasCachedValue(it) } }) { id, cost, count ->
        if (cost >= 100L || id.startsWith("batch_")) {
            XLog.i("X/Dex", "DexKit 查询：id=$id 耗时=${cost}ms 候选=$count")
        }
    }

    override fun scanVetoReason(): String? = super.scanVetoReason() ?: when {
        expectedDexFingerprint != null && inputs.fingerprint() != expectedDexFingerprint ->
            "宿主 dex 在解析期间发生变化，请重新检查适配"
        else -> lowMemoryReason
    }

    private val lowMemoryReason: String? by lazy {
        runCatching {
            val manager = host.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val info = ActivityManager.MemoryInfo()
            manager?.getMemoryInfo(info)
            if (info.lowMemory) "系统内存不足，本轮仅核对已有缓存" else null
        }.getOrNull()
    }

    // 类初始化器不是可用的钩子目标，形状条件命中它会让本来唯一的候选变成多候选。
    override fun scan(rule: AnchorRule): List<MethodData> =
            queries.methods(rule).filterNot { it.methodName == CLINIT }
    override fun scanClassNames(rule: AnchorRule): List<String> = queries.classNames(rule)
    override fun ownerOf(hit: MethodData): String = hit.className
    override fun nameOf(hit: MethodData): String = hit.methodName
    override fun paramCountOf(hit: MethodData): Int = hit.paramCount
    override fun returnTypeOf(hit: MethodData): String = hit.returnTypeName
    override fun methodOf(hit: MethodData, loader: ClassLoader): Method? = methodByDescriptor(hit.descriptor, loader)

    private fun obtainBridge(): DexKitBridge {
        bridge?.let { return it }
        return synchronized(this) {
            bridge?.let { return it }
            try {
                onIndexing?.invoke(false)
                val started = SystemClock.elapsedRealtime()
                DexKitLibrary.ensureLoaded(host, moduleApk)
                check(inputs.fingerprint() == LoadedDexInputs.capture(host.classLoader).fingerprint()) {
                    "宿主 dex 在解析期间发生变化，请重启后重新适配"
                }
                val opened = initializeDexResource(
                        { DexKitBridge.create(inputs.loader, inputs.memoryBacked) }) { created ->
                    check(created.isValid && created.getDexNum() > 0) { "宿主类加载器没有可扫描的 dex" }
                    created.setThreadNum(Runtime.getRuntime().availableProcessors().coerceIn(1, 4))
                    val readyCostMs = SystemClock.elapsedRealtime() - started
                    val nativeMb = android.os.Debug.getNativeHeapAllocatedSize() / (1024 * 1024)
                    onIndexing?.invoke(true)
                    XLog.i("X/Dex", "DexKit 就绪: ${readyCostMs}ms native=${nativeMb}MB " +
                            "dex=${created.getDexNum()} inputs=${inputs.paths.size} memory=${inputs.memoryBacked} apk=$apkPath")
                }
                bridge = opened
                opened
            } catch (t: Throwable) {
                if (t is AnchorEngineUnavailableException) throw t
                throw AnchorEngineUnavailableException(engineName, t.message ?: "初始化失败", t)
            }
        }
    }

    override fun closeEngine() {
        queries.clear()
        val opened = bridge
        bridge = null
        opened?.close()
    }

    companion object {
        private const val CLINIT = "<clinit>"
    }
}
