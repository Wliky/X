package com.x

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Process
import com.x.config.ConfigSource
import com.x.config.HostPrefsConfigSource
import com.x.data.XDataStore
import com.x.config.RemotePrefsConfigSource
import com.x.config.XConfig
import com.x.config.XSettings
import com.x.adapt.AdaptationResolver
import com.x.adapt.HostAdapters
import com.x.adapt.TargetStatus
import com.x.adapt.wechat.WeChatSymbols
import com.x.core.ResourceFallback
import com.x.core.XLog
import com.x.compat.CompatibilityStatus
import com.x.dex.AnchorParseStats
import com.x.dex.DexCachePool
import com.x.dex.DexCacheScope
import com.x.dex.DexReadyGate
import com.x.dex.DexKitLibrary
import com.x.dex.LoadedDexInputs
import com.x.dex.PatchFingerprint
import com.x.dex.PatchLoadState
import com.x.dex.PatchReadiness
import com.x.diagnostics.AdaptSource
import com.x.diagnostics.AdaptationCheck
import com.x.diagnostics.XDiagnostics
import com.x.feature.FeatureContext
import com.x.feature.FeatureManager
import com.x.feature.FeatureRegistry
import com.x.feature.FeatureRuntime
import com.x.feature.InstallReport
import com.x.host.EarlyPadCheck
import com.x.host.EarlyShield
import com.x.host.EarlyPadScope
import com.x.host.HostEntry
import com.x.host.HostProfile
import com.x.host.HostRegistry
import com.x.host.HostVersion
import com.x.host.SettingsEntryInjector
import com.x.host.XActivity
import com.x.host.XRestart
import com.x.hook.HookManager
import com.x.hook.HookRuntime
import com.x.rule.AssetRuleSource
import com.x.rule.RuleSet
import com.x.rule.RuleSetParser
import com.x.rule.filterByVersion
import com.x.ui.XParseProgress
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** 模块入口。 */
class XModule : XposedModule() {

    private val hookInstalled = AtomicBoolean(false)
    private val initialized = AtomicBoolean(false)

    @Volatile
    private var processName = ""

    @Volatile
    private var hostApplication: Application? = null

    @Volatile
    private var hooks: HookManager? = null

    /** 未捕获异常先在模块日志里留一份栈，宿主自己的崩溃处理照常执行。 */
    private fun installCrashTrace() {
        val current = Thread.getDefaultUncaughtExceptionHandler() ?: return
        if (current is CrashTrace) return
        Thread.setDefaultUncaughtExceptionHandler(CrashTrace(current))
    }

    private class CrashTrace(private val delegate: Thread.UncaughtExceptionHandler) :
            Thread.UncaughtExceptionHandler {

        override fun uncaughtException(thread: Thread, throwable: Throwable) {
            try {
                XLog.e(TAG, "未捕获异常 ${thread.name}", throwable)
            } catch (_: Throwable) {
            }
            delegate.uncaughtException(thread, throwable)
        }
    }

    /** 模块加载回调。 */
    override fun onModuleLoaded(param: ModuleLoadedParam) {
        XLog.setProcessName(param.processName)
        installLog()
        if (apiVersion < XposedInterface.API_102) {
            XLog.e(TAG, "需要 libxposed API 102，当前为 $apiVersion")
            return
        }
        processName = param.processName
        installCrashTrace()
    }

    /** 在第一批启动日志前读取宿主配置中的记录等级。 */
    private fun applyEarlyLogLevel(dataDir: String) {
        val values = try {
            com.x.config.HostConfigFile.read(
                    File(dataDir, "shared_prefs/${XConfig.PREFS_NAME}.xml")
            )
        } catch (_: Throwable) {
            null
        } ?: return
        val level = XLog.Level.fromId(values[XSettings.KEY_LOG_LEVEL] as? String)
        XLog.setVerbose(level.minPriority <= android.util.Log.DEBUG)
        XLog.setLevel(level)
    }

    /** 宿主进程加载回调。 */
    override fun onPackageLoaded(param: PackageLoadedParam) {
        if (apiVersion < XposedInterface.API_102) return
        applyEarlyLogLevel(param.applicationInfo.dataDir)
        val packageName = param.packageName
        val profile = HostRegistry.find(packageName) ?: return
        val actualProcess = resolveProcessName(packageName, param.applicationInfo)
        XLog.i(
                TAG,
                "模块已加载：接口版本 $apiVersion 框架：$frameworkName $frameworkVersion 进程：${processName.ifEmpty { actualProcess }}"
        )
        if (!profile.acceptsProcess(packageName, actualProcess)) {
            XLog.i(TAG, "跳过未声明的进程：$actualProcess (${profile.id})")
            return
        }
        if (profile.require64Bit && !Process.is64Bit()) {
            XLog.w(TAG, "${profile.label} 仅适配 64 位进程，跳过：$actualProcess")
            return
        }
        if (!hookInstalled.compareAndSet(false, true)) return

        val loader = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            param.defaultClassLoader
        } else {
            null
        }) ?: Thread.currentThread().contextClassLoader.also {
            XLog.w(TAG, "框架未提供 ClassLoader，回退到线程上下文")
        }

        val manager = HookManager(this, TAG)
        hooks = manager
        HookRuntime.bind(manager)
        XLog.i(TAG, "接入宿主：${profile.label}/$packageName 进程：$actualProcess 加载器 ${loader.javaClass.name}")
        installEarly(profile, manager, loader, packageName, param.applicationInfo)
        installBootstrapHook(profile, manager)
    }

    /**
     * 早期钩子与资源兜底。
     *
     * 这些钩子不属于任何功能，功能装完不会带上它们，所以单独在接入宿主时装一次。
     */
    private fun installEarly(
            profile: HostProfile,
            manager: HookManager,
            loader: ClassLoader,
            packageName: String,
            applicationInfo: android.content.pm.ApplicationInfo
    ) {
        ResourceFallback.install(manager)
        if (!profile.earlyHooks) {
            XLog.i(TAG, "${profile.label} 无早期钩子")
            return
        }
        val earlyCount = try {
            EarlyShield.install(manager, loader, packageName)
        } catch (t: Throwable) {
            XLog.w(TAG, "早期热更新屏蔽不可用：${t.message}")
            0
        }
        XLog.i(TAG, "早期热更新屏蔽：$earlyCount 个钩子")
        val padEarly = try {
            val moduleApk = runCatching { getModuleApplicationInfo().sourceDir }.getOrNull()
            EarlyPadCheck.install(manager, loader, packageName) { runtime ->
                EarlyPadScope.of(applicationInfo.sourceDir, applicationInfo.dataDir, moduleApk, runtime)
            }
        } catch (t: Throwable) {
            XLog.w(TAG, "平板早期判定不可用：${t.message}")
            false
        }
        XLog.i(TAG, "平板早期判定：$padEarly")
    }

    /** 日志输出安装。 */
    private fun installLog() {
        XLog.install { priority, tag, message, throwable ->
            log(priority, tag, message, throwable)
        }
    }

    /** 启动期钩子安装。 */
    private fun installBootstrapHook(profile: HostProfile, manager: HookManager) {
        try {
            val onCreate = Application::class.java.getDeclaredMethod("onCreate")
            manager.hook(
                    onCreate,
                    XposedInterface.Hooker { chain ->
                        val result = chain.proceed()
                        val self = chain.getThisObject()
                        if (self is Application) scheduleInit(self, profile)
                        result
                    },
                    "x.bootstrap"
            )
        } catch (t: Throwable) {
            XLog.e(TAG, "安装启动钩子失败，功能不会加载", t)
        }
    }

    /** 初始化调度。 */
    private fun scheduleInit(application: Application, profile: HostProfile) {
        hostApplication = application
        // 宿主在 onCreate 里会装自己的崩溃处理，这里再抢一次。
        installCrashTrace()
        if (isMainProcess(application)) {
            // 功能钩子要等目标解析完才装，解析期间的进度窗得靠生命周期回调拿到页面。
            XActivity.attach(application, AdaptationCheck::notePaused)
        }
        if (!initialized.compareAndSet(false, true)) return
        Thread({
            // 全量扫描会占满一个核，降到后台优先级，避免和宿主首帧抢 CPU。
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            initialize(application, profile)
        }, "X-Init").apply {
            isDaemon = true
            start()
        }
    }

    /** 宿主初始化。 */
    private fun initialize(application: Application, profile: HostProfile) {
        try {
            val loader = application.classLoader
            XDataStore.init(application)
            val processName = resolveProcessName(application.packageName, application.applicationInfo)
            XLog.setProcessName(processName)
            XLog.installHistory(com.x.data.ModuleLogStore)

            val hostPrefs = try {
                application.getSharedPreferences(XSettings.FILE_NAME, Context.MODE_PRIVATE)
            } catch (t: Throwable) {
                XLog.w(TAG, "宿主配置不可用：${t.message}")
                null
            }
            val diagnosticsPrefs = try {
                XDataStore.preferences(application, XDiagnostics.FILE_NAME)
            } catch (t: Throwable) {
                XLog.w(TAG, "诊断配置不可用：${t.message}")
                null
            }
            com.x.diagnostics.FeatureCapability.bind(diagnosticsPrefs)
            val mainProcess = processName == application.packageName
            // 记录当前进程的配置项数量。
            val snapshot = hostPrefs?.all.orEmpty()
            XLog.d(
                    TAG,
                    "配置快照：进程=$processName 键数=${snapshot.size} " +
                            "功能键=${snapshot.keys.count { it.startsWith("feature_") }}"
            )
            val config: ConfigSource = HostPrefsConfigSource(
                    hostPrefs,
                    RemotePrefsConfigSource(this),
                    if (mainProcess) null else {
                        val file = java.io.File(application.applicationInfo.dataDir,
                                "shared_prefs/${XConfig.PREFS_NAME}.xml")
                        val live = com.x.config.HostConfigSnapshot(read = { com.x.config.HostConfigFile.read(file) })
                        val read: () -> Map<String, *>? = { live.read() }
                        read
                    }
            )
            EarlyPadCheck.bind(config, diagnosticsPrefs)
            val level = XLog.Level.fromId(
                    config.getString(XSettings.KEY_LOG_LEVEL, XSettings.DEFAULT_LOG_LEVEL)
            )
            val verbose = level.minPriority <= android.util.Log.DEBUG
            XLog.setVerbose(verbose)
            XLog.setLevel(level)
            val enabled = config.getBoolean(XConfig.KEY_ENABLED, XConfig.DEFAULT_ENABLED)
            if (mainProcess) {
                XRestart.consumeScheduled(hostPrefs)
                AdaptationCheck.clearLegacyKeys(hostPrefs)
                com.x.ui.PendingRestartState.capture(mapOf(
                        XConfig.KEY_ENABLED to enabled,
                        XConfig.KEY_DISABLE_HOT_UPDATE to config.getBoolean(
                                XConfig.KEY_DISABLE_HOT_UPDATE, XConfig.DEFAULT_DISABLE_HOT_UPDATE)
                ))
            }
            val processKinds = profile.processKinds(processName)
            // 这个进程一个功能都不会装时，连锚点解析都省掉。
            val wanted = FeatureManager.featuresFor(profile.id)
                    .any { feature ->
                        (enabled || feature.spec.locked) && feature.spec.processes.any { it in processKinds }
                    }
            if (!wanted) {
                XLog.i(TAG, "当前进程没有适用功能，跳过锚点解析：$processKinds")
                return
            }

            val moduleApk = try {
                val path = getModuleApplicationInfo().sourceDir
                if (path.isNullOrEmpty() || !File(path).canRead()) {
                    XLog.w(TAG, "模块 APK 不可读：$path")
                    null
                } else {
                    path
                }
            } catch (t: Throwable) {
                XLog.w(TAG, "拿不到模块 APK 路径：${t.message}")
                null
            }
            val version = HostVersion.read(application, profile.packageName)
            // 符号表按宿主版本切换类名与成员名，功能层只认符号 id，不感知版本差异。
            WeChatSymbols.bind(version.versionCode)
            val ruleSet = loadRules(profile.id, version.versionCode, moduleApk)
            // 设置入口不依赖锚点解析，先装上，避免首次全量扫描期间设置页没有入口。
            val earlyHooks = hooks
            if (mainProcess && earlyHooks != null && profile.id == FeatureRegistry.WECHAT) {
                try {
                    SettingsEntryInjector.install(earlyHooks, loader, moduleApk)
                } catch (t: Throwable) {
                    XLog.w(TAG, "提前安装设置入口失败：${t.message}")
                }
            }
            val tinkerDir = File(application.dataDir, "tinker")
            fun expectsPatch() = !config.getBoolean(XConfig.KEY_DISABLE_HOT_UPDATE, XConfig.DEFAULT_DISABLE_HOT_UPDATE)
            data class Environment(val scope: String, val patch: PatchLoadState, val inputs: LoadedDexInputs)
            fun capture(): Environment {
                val inputs = LoadedDexInputs.capture(loader)
                val state = PatchReadiness.stateOf(inputs, tinkerDir)
                val patch = if (state == PatchLoadState.PENDING) "" else PatchFingerprint.of(tinkerDir)
                return Environment(DexCacheScope.build(version.baseFingerprint(),
                        rulesToken(ruleSet, version.versionCode), patch, inputs.fingerprint()), state, inputs)
            }
            if (mainProcess && enabled && expectsPatch()) PatchReadiness.await(loader, tinkerDir, PATCH_WAIT_MS)
            val initial = capture()
            val scope = initial.scope
            val patchState = initial.patch
            val cachePool = if (profile.usesDexEngine) DexCachePool.from(application, profile.id) else null
            // 主进程全量解析比首轮等待窗略长，超时后再等一轮，免得刚好卡在边界上放弃装钩子。
            var gate = if (enabled && !mainProcess && cachePool != null) {
                DexReadyGate.await(cachePool, scope, CACHE_WAIT_MS)
            } else {
                null
            }
            if (gate == DexReadyGate.Result.TIMEOUT && cachePool != null) {
                XLog.w(TAG, "等待主进程缓存 $CACHE_WAIT_MS ms 未就绪，继续等 ${CACHE_EXTENDED_WAIT_MS}ms")
                gate = DexReadyGate.await(cachePool, scope, CACHE_EXTENDED_WAIT_MS)
            }
            // 子进程等不到主进程写完缓存就不再自己扫：多进程同时建索引会把内存峰值翻倍。
            val scanVeto = when {
                !enabled -> "总开关关闭，仅复用入口缓存"
                gate == DexReadyGate.Result.TIMEOUT ->
                    "子进程等待主进程缓存超时 ${CACHE_WAIT_MS + CACHE_EXTENDED_WAIT_MS}ms"
                !mainProcess -> CHILD_CACHE_VETO
                else -> null
            }
            // 主进程解析整表并负责标记缓存就绪；子进程只解析本进程会安装的功能用到的目标。
            val targetIds = when {
                !enabled -> FeatureRegistry.scopedTargets(profile.id, processKinds, onlyLocked = true)
                mainProcess -> null
                else -> FeatureRegistry.scopedTargets(profile.id, processKinds)
            }
            if (scanVeto != null) {
                if (scanVeto == CHILD_CACHE_VETO) {
                    XLog.i(TAG, "子进程复用主进程缓存，本轮只读已有缓存")
                } else {
                    XLog.w(TAG, "降级：$scanVeto，本轮只读已有缓存")
                }
            }
            val watchParse = enabled && mainProcess && profile.usesDexEngine
            if (watchParse) {
                XParseProgress.begin(hostPrefs)
            }
            val resolution = try {
                AdaptationResolver.resolve(
                        application, profile, ruleSet, version, moduleApk, scope, true, cachePool,
                        onProgress = if (watchParse) {
                            { done, total, id, label ->
                                XParseProgress.progress(done, total, id, label)
                            }
                        } else {
                            null
                        },
                        scanVeto = scanVeto,
                        targetIds = targetIds,
                        onIndexing = if (watchParse) XParseProgress::indexing else null,
                        inputs = initial.inputs, isCurrent = { capture().scope == scope }
                )
            } catch (t: Throwable) {
                if (watchParse) {
                    XParseProgress.aborted("解析中断：" + (t.message ?: t.javaClass.simpleName))
                }
                throw t
            }
            if (watchParse) XParseProgress.installing()
            val targets = HashMap(resolution.targets)
            val report = resolution.report
            val missing = report.idsWith(TargetStatus.MISSING) +
                    report.idsWith(TargetStatus.OPTIONAL_MISSING)

            XLog.i(
                    TAG,
                    "闭环验证: enabled=$enabled config=${config.origin} " +
                            "rules=${ruleSet.origin}@${ruleSet.rulesVersion}(${ruleSet.rules.size}) " +
                            "host=${version.displayName()} 加载器 ${loader.javaClass.name} " +
                            "moduleApk=${moduleApk?.let { File(it).name } ?: "none"} patch=${patchState.label()} " +
                            "dexkit=${DexKitLibrary.source()} scope=$scope"
            )
            XLog.i(
                    TAG,
                    "锚点汇总: 目标=${report.entries().size} " +
                            "命中=${report.count(TargetStatus.RESOLVED)} ${report.summary()}"
            )
            XLog.d(TAG, report.machineSummary())
            // 子进程复用主进程的解析结果，基线只由主进程打印，避免每次冷启动写四份。
            if (mainProcess) {
                val baseline = report.descriptorLines()
                if (baseline.isNotEmpty()) {
                    // 首尾加标记：日志系统会把长行拆成多段，脚本靠标记还原成完整快照。
                    XLog.i(TAG, "目标基线[" + baseline.joinToString(";") + "]目标基线")
                }
            }
            if (missing.isNotEmpty()) XLog.w(TAG, "目标缺失：${missing.joinToString(",")}")
            val blockedIds = report.idsWith(TargetStatus.BLOCKED)
            if (blockedIds.isNotEmpty()) XLog.w(TAG, "阻塞目标：${blockedIds.joinToString(",")}")
            val ambiguousIds = report.idsWith(TargetStatus.AMBIGUOUS)
            if (ambiguousIds.isNotEmpty()) XLog.w(TAG, "歧义目标：${ambiguousIds.joinToString(",")}")
            if (!resolution.isSuccess) {
                XLog.w(TAG, "适配失败：${resolution.failures.joinToString(",")}")
            }
            val adaptationFailures = buildList {
                addAll(resolution.failures)
                addAll(AnchorParseStats.issues())
                if (patchState == PatchLoadState.PENDING && !config.getBoolean(
                                XConfig.KEY_DISABLE_HOT_UPDATE, XConfig.DEFAULT_DISABLE_HOT_UPDATE)) {
                    add("宿主更新尚未加载完成，稍后自动复查")
                }
            }.distinct()
            val status = if (adaptationFailures.isNotEmpty()) {
                if (resolution.targets.isEmpty()) CompatibilityStatus.UNSUPPORTED else CompatibilityStatus.PARTIAL
            } else HostAdapters.of(profile)?.statusFor(version)
            XLog.i(TAG, "适配状态：${status?.label()}")
            val asked = AnchorParseStats.asked()
            val cached = AnchorParseStats.hits()
            val skippedAnchors = AnchorParseStats.skipped()
            val scanned = (asked - cached - skippedAnchors).coerceAtLeast(0)
            val source = when {
                !profile.usesDexEngine -> AdaptSource.NONE
                skippedAnchors > 0 -> AdaptSource.DEGRADED
                gate == DexReadyGate.Result.FILLED -> AdaptSource.CACHE
                asked == 0 -> AdaptSource.NONE
                cached == asked -> AdaptSource.CACHE
                else -> AdaptSource.SCAN
            }
            XLog.i(
                    TAG,
                    "解析来源：${source.label()}（缓存 $cached / 扫描 $scanned / 降级 $skippedAnchors）"
            )
            if (mainProcess && enabled) XDiagnostics.record(
                    diagnosticsPrefs,
                    XDiagnostics.AdaptationRecord(
                            profile.id,
                            version.displayName(),
                            BuildConfig.VERSION_NAME,
                            moduleApk,
                            status?.label() ?: CompatibilityStatus.UNVERIFIED.label(),
                            report.entries().size,
                            report.unresolvedIds(),
                            report.count(TargetStatus.RESOLVED)
                    ),
                    framework = "$frameworkName $frameworkVersion api=$apiVersion",
                    targetSummary = report.summary(),
                    targets = report.entries()
                            .filter { it.status == TargetStatus.RESOLVED }
                            .map { it.descriptor }
                            .distinct(),
                    optionalMissing = report.entries()
                            .filter { it.status == TargetStatus.OPTIONAL_MISSING }
                            .map { it.display() }
                            .distinct(),
                    source = source,
                    descriptors = report.descriptorLines(),
                    rulesVersion = ruleSet.rulesVersion
            )

            val hookManager = hooks
            if (hookManager != null) {
                try {
                    when (profile.entry) {
                        // 微信入口走 SettingsEntryFeature，和普通功能一样受开关与诊断管理。
                        HostEntry.SETTINGS_ENTRY -> Unit
                        HostEntry.NONE -> XLog.i(TAG, "${profile.label} 暂不提供模块入口")
                    }
                } catch (t: Throwable) {
                    XLog.e(TAG, "宿主入口安装失败", t)
                }
            }
            FeatureRuntime.clear()
            val featureManager = FeatureManager(profile.id, processKinds = processKinds)
            val featureContext = hookManager?.let {
                FeatureContext(
                        it, config, targets, loader, diagnosticsPrefs,
                        profile.packageName,
                        processName.ifEmpty { profile.packageName },
                        version.displayName(),
                        "$frameworkName $frameworkVersion api=$apiVersion",
                        moduleApk,
                        hostPrefs,
                        application,
                        resolution.fallback
                )
            }
            val installReport = if (featureContext != null) {
                if (!enabled) XLog.i(TAG, "总开关关闭，只安装常驻入口")
                featureManager.install(featureContext, lockedOnly = !enabled)
            } else {
                XLog.w(TAG, "钩子管理不可用，跳过功能安装")
                InstallReport(emptySet(), emptyMap(), emptyMap())
            }
            XDiagnostics.recordFeatureStates(
                    diagnosticsPrefs,
                    profile.id,
                    report,
                    installReport.installed,
                    installReport.failed,
                    installReport.disabled,
                    processKinds = processKinds,
                    authoritative = mainProcess,
                    partial = installReport.partial,
                    deferred = installReport.deferred
            )
            if (gate == DexReadyGate.Result.TIMEOUT && cachePool != null && featureContext != null) {
                scheduleLateInstall(
                        application, profile, ruleSet, version, moduleApk, scope, cachePool,
                        featureManager, featureContext, targetIds
                )
            }
            val active = installReport.installed - installReport.disabled
            val triggered = active.count { XDiagnostics.hits(it) > 0L }
            // 主进程适配报告与环境指纹。
            val checkResult = AdaptationCheck.Result(
                    hostId = profile.id,
                    hostLabel = version.displayName(),
                    moduleVersion = BuildConfig.VERSION_NAME,
                    moduleStamp = moduleStamp(moduleApk),
                    status = status?.label() ?: CompatibilityStatus.UNVERIFIED.label(),
                    adaptation = report.summary(),
                    report = installReport,
                    missing = report.blockingUnresolvedIds(),
                    literalIds = report.idsWithLiteralNames(),
                    ready = active.size - triggered,
                    triggered = triggered,
                    targets = report,
                    rulesVersion = ruleSet.rulesVersion,
                    environment = scope,
                    failures = adaptationFailures,
                    environmentIncomplete = adaptationFailures.isNotEmpty(),
                    enabledFeatures = FeatureRegistry.of(profile.id).filter { spec ->
                        spec.locked || enabled && (!spec.toggleable ||
                                config.getBoolean(spec.configKey, spec.defaultEnabled))
                    }.map { it.id }.toSet(),
                    hotUpdate = if (config.getBoolean(
                                    XConfig.KEY_DISABLE_HOT_UPDATE, XConfig.DEFAULT_DISABLE_HOT_UPDATE)
                    ) "已按设置跳过" else "正常加载"
            )
            val monitor = com.x.diagnostics.AdaptationMonitor(scope, !resolution.isSuccess, probe = {
                if (!config.getBoolean(XConfig.KEY_ENABLED, XConfig.DEFAULT_ENABLED)) null else capture().scope
            })
            val liveScopes = mutableMapOf<String, String>()
            if (mainProcess) AdaptationCheck.bindRecheck { force ->
                val current = capture()
                val currentEnabled = config.getBoolean(XConfig.KEY_ENABLED, XConfig.DEFAULT_ENABLED)
                val again = AdaptationResolver.resolve(
                        application, profile, ruleSet, version, moduleApk,
                        current.scope, true, cachePool, force && currentEnabled,
                        scanVeto = if (currentEnabled) null else "模块已关闭，仅核对入口缓存",
                        targetIds = if (currentEnabled) null else FeatureRegistry.scopedTargets(profile.id, processKinds, onlyLocked = true),
                        inputs = current.inputs, isCurrent = { capture().scope == current.scope }
                )
                val patchPending = current.patch == PatchLoadState.PENDING && expectsPatch()
                val failures = buildList {
                    addAll(again.failures)
                    addAll(AnchorParseStats.issues())
                    if (patchPending) add("宿主更新尚未加载完成，稍后自动复查")
                }.distinct()
                val checkedStatus = if (failures.isNotEmpty()) {
                    if (again.targets.isEmpty()) CompatibilityStatus.UNSUPPORTED else CompatibilityStatus.PARTIAL
                } else HostAdapters.of(profile)?.statusFor(version)
                monitor.completed(current.scope, again.isSuccess && AnchorParseStats.issues().isEmpty())
                val updated = checkResult.copy(enabledFeatures = FeatureRegistry.of(profile.id).filter { spec ->
                    spec.locked || currentEnabled && (!spec.toggleable ||
                            config.getBoolean(spec.configKey, spec.defaultEnabled))
                }.map { it.id }.toSet()).rechecked(
                        again.report, failures, checkedStatus?.label() ?: CompatibilityStatus.UNVERIFIED.label(), current.scope,
                        environmentIncomplete = failures.isNotEmpty())
                if (currentEnabled && failures.isEmpty() && featureContext != null) {
                    val eligible = updated.waitingFeatures.filterTo(mutableSetOf()) {
                        it !in liveScopes && FeatureRegistry.find(it)?.supportsLateInstall == true && it in installReport.degraded
                    }
                    if (eligible.isNotEmpty() && capture().scope == current.scope) {
                        featureManager.reinstall(featureContext.withTargets(again.targets), eligible)
                        eligible.intersect(featureManager.installedIds()).forEach { liveScopes[it] = current.scope }
                    }
                    val state = updated.report
                    val live = liveScopes.filterValues { it == current.scope }.keys - state.degraded.keys
                    val installed = state.installed + live
                    XDiagnostics.recordFeatureStates(diagnosticsPrefs, profile.id, again.report, installed,
                            state.failed, installed - updated.enabledFeatures, processKinds, authoritative = true,
                            partial = state.partial, deferred = state.deferred)
                    updated.copy(report = InstallReport(installed, state.degraded, state.failed,
                            installed - updated.enabledFeatures, state.partial, state.deferred),
                            waitingFeatures = updated.waitingFeatures - live)
                } else updated
            }
            if (mainProcess && enabled) {
                AdaptationCheck.evaluate(hostPrefs, checkResult)
                if (profile.usesDexEngine) {
                    AdaptationCheck.onForeground = monitor::foreground
                    monitor.start()
                }
            }
            if (watchParse) {
                XParseProgress.installed(
                        report.summary(),
                        hostPrefs,
                        report.blockingUnresolvedIds().size,
                        report.count(TargetStatus.RESOLVED)
                )
                // 耗时写诊断文件，不和宿主自己的配置混在一起。
                XDiagnostics.recordParseCost(diagnosticsPrefs, XParseProgress.lastCostMs)
                XDiagnostics.recordParseFrames(diagnosticsPrefs, XParseProgress.lastSlowFrames)
            }
            XLog.i(TAG, "钩子总数：${hooks?.count()}")
        } catch (t: Throwable) {
            XLog.e(TAG, "模块初始化失败", t)
            // 收掉这一轮的进度窗与帧统计，避免解析中途异常后主线程一直被帧回调挂着。
            XParseProgress.aborted("模块初始化失败：" + (t.message ?: t.javaClass.simpleName))
        }
    }

    /**
     * 子进程等待缓存超时后，等主进程写完缓存再补装缺少锚点的功能。
     *
     * 子进程不在超时后自己扫描，只复用主进程的解析结果；已经装上的功能不会重复安装。
     */
    private fun scheduleLateInstall(
            application: Application,
            profile: HostProfile,
            ruleSet: RuleSet,
            version: HostVersion,
            moduleApk: String?,
            scope: String,
            cachePool: DexCachePool,
            featureManager: FeatureManager,
            context: FeatureContext,
            targetIds: Set<String>?
    ) {
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            if (DexReadyGate.await(cachePool, scope, LATE_CACHE_WAIT_MS) == DexReadyGate.Result.TIMEOUT) {
                XLog.w(TAG, "放弃补装：主进程缓存 ${LATE_CACHE_WAIT_MS}ms 内仍未就绪")
                return@Thread
            }
            val again = try {
                AdaptationResolver.resolve(
                        application, profile, ruleSet, version, moduleApk, scope, true, cachePool,
                        scanVeto = CHILD_CACHE_VETO, targetIds = targetIds
                )
            } catch (t: Throwable) {
                XLog.w(TAG, "补装解析失败：${t.message ?: t.javaClass.simpleName}")
                return@Thread
            }
            XLog.i(TAG, "缓存就绪后补装解析：命中=${again.targets.size} 报告=${again.report.summary()}")
            val late = FeatureContext(
                    context.hooks, context.config, again.targets, context.loader,
                    context.diagnostics, context.hostPackage, context.processName,
                    context.hostVersion, context.framework, context.moduleApk,
                    context.preferences, context.appContext, again.fallback
            )
            val added = try {
                featureManager.reinstall(late)
            } catch (t: Throwable) {
                XLog.w(TAG, "补装功能失败：${t.message ?: t.javaClass.simpleName}")
                return@Thread
            }
            XLog.i(TAG, "补齐安装 $added 个功能，钩子总数：${hooks?.count()}")
        }, "X-LateInstall").apply {
            isDaemon = true
            start()
        }
    }

    /** 模块 APK 指纹，重装或更新后指纹变化。 */
    private fun moduleStamp(moduleApk: String?): String {
        if (moduleApk.isNullOrEmpty()) return "none"
        val file = File(moduleApk)
        return try {
            "${file.length()}@${file.lastModified()}"
        } catch (_: Throwable) {
            "none"
        }
    }

    /** 读取模块内置规则并按宿主版本过滤。 */
    private fun loadRules(hostId: String, versionCode: Long?, moduleApk: String?): RuleSet {
        if (moduleApk.isNullOrEmpty()) {
            XLog.w(TAG, "模块 APK 不可读，规则为空")
            return RuleSet.empty(hostId)
        }
        val json = AssetRuleSource(moduleApk).read(hostId)
        if (json.isNullOrEmpty()) {
            XLog.w(TAG, "缺少内置规则 $hostId")
            return RuleSet.empty(hostId)
        }
        return try {
            RuleSetParser.parse(json, "asset").filterByVersion(versionCode)
        } catch (t: Throwable) {
            XLog.e(TAG, "内置规则解析失败 $hostId", t)
            RuleSet.empty(hostId)
        }
    }

    /** 规则指纹，参与锚点缓存失效。 */
    private fun rulesToken(set: RuleSet, versionCode: Long?): String =
            "v${set.rulesVersion}@${set.origin}@${versionCode ?: 0}"

    /** 是否跑在宿主主进程（其余小程序、推送等进程配置需跨进程读）。 */
    private fun isMainProcess(application: Application): Boolean {
        val current = resolveProcessName(application.packageName, application.applicationInfo)
        return current == application.packageName
    }

    /** 进程名解析。 */
    private fun resolveProcessName(packageName: String, info: android.content.pm.ApplicationInfo?): String {
        if (processName.isNotEmpty()) return processName
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val current = Application.getProcessName()
            if (!current.isNullOrEmpty()) return current
        }
        if (info != null && !info.processName.isNullOrEmpty()) return info.processName
        return packageName
    }

    private companion object {
        const val TAG = "X"

        /** 子进程仅复用主进程缓存时的降级说明。 */
        const val CHILD_CACHE_VETO = "子进程仅复用主进程缓存"

        /** 等补丁 dex 并入 ClassLoader 的上限。 */
        const val PATCH_WAIT_MS = 1_500L

        /** 其他进程正在解析时，本进程等缓存就绪的上限；主进程全量解析约十秒。 */
        const val CACHE_WAIT_MS = 12_000L

        /** 首轮未就绪时追加的等待窗，留给主进程跑完剩下的锚点。 */
        const val CACHE_EXTENDED_WAIT_MS = 40_000L

        /** 本轮已降级，等主进程写完缓存后再补装功能的上限。 */
        const val LATE_CACHE_WAIT_MS = 120_000L
    }
}
