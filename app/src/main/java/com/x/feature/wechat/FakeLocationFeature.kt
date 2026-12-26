package com.x.feature.wechat

import android.content.SharedPreferences
import android.os.SystemClock
import com.x.adapt.wechat.WeChatSymbols
import com.x.config.ConfigSource
import com.x.config.XConfig
import com.x.config.XSettings
import com.x.core.XLog
import com.x.diagnostics.FeatureCapability
import com.x.diagnostics.XDiagnostics
import com.x.feature.Feature
import com.x.feature.FeatureContext
import com.x.feature.FeatureRegistry
import com.x.feature.FeatureSpec
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "X/Location"
private const val FEATURE_ID = "fake_location"
private const val SDK_MANAGER = "com.tencent.map.geolocation.sapp.TencentLocationManager"
private const val SDK_LISTENER = "com.tencent.map.geolocation.sapp.TencentLocationListener"
private const val SDK_LOCATION_IMPL = WeChatSymbols.LOCATION_IMPL
private const val ANDROID_LOCATION = "android.location.Location"

/** 虚拟定位：把宿主拿到的经纬度与地名改成设定值。 */
class FakeLocationFeature : Feature {

    /** 功能元数据。 */
    override val spec: FeatureSpec = FeatureRegistry.find(FEATURE_ID)!!

    /** 安装定位接管钩子。 */
    override fun install(context: FeatureContext) {
        val loader = context.loader
        installSdkEntry(context, loader)
        installSourceHooks(context, loader)
    }
}

private object LocationState {
    val hookedCallbacks = ConcurrentHashMap.newKeySet<String>()
    val hookedGetters = ConcurrentHashMap.newKeySet<String>()
    val probedLoaders = ConcurrentHashMap.newKeySet<String>()
    val hitReported = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    var lastPausedLogAt = 0L
}

/** 虚拟定位配置。 */
object LocationValues {

    /** 纬度。 */
    fun latitude(config: ConfigSource): Double =
            parse(config.getString(XSettings.KEY_FAKE_LOCATION_LAT, ""))

    /** 经度。 */
    fun longitude(config: ConfigSource): Double =
            parse(config.getString(XSettings.KEY_FAKE_LOCATION_LNG, ""))

    /** 解析坐标字符串。 */
    fun parse(raw: String): Double = raw.trim().toDoubleOrNull() ?: Double.NaN

    /** 纬度是否合法。 */
    fun validLatitude(value: Double): Boolean = !value.isNaN() && value in -90.0..90.0

    /** 经度是否合法。 */
    fun validLongitude(value: Double): Boolean = !value.isNaN() && value in -180.0..180.0

    /** 两个坐标是否都可用。 */
    fun usable(lat: Double, lng: Double): Boolean = validLatitude(lat) && validLongitude(lng)

    /** 小程序子开关。 */
    fun appletEnabled(config: ConfigSource): Boolean =
            config.getBoolean(XSettings.KEY_FAKE_LOCATION_APPLET, true)

    /** 地名。 */
    fun name(config: ConfigSource): String =
            config.getString(XSettings.KEY_FAKE_LOCATION_NAME, "")

    /** 总开关与功能开关。 */
    fun enabled(config: ConfigSource): Boolean =
            FeatureSwitch.on(config, XConfig.KEY_FAKE_LOCATION, XConfig.DEFAULT_FAKE_LOCATION)

    /** 沙箱进程是否放行。 */
    fun allowed(config: ConfigSource, sandbox: Boolean): Boolean =
            enabled(config) && (!sandbox || appletEnabled(config))
}

private fun installSdkEntry(context: FeatureContext, loader: ClassLoader) {
    val listenerType = loadClass(SDK_LISTENER, loader)
    val managerType = loadClass(SDK_MANAGER, loader)
    if (listenerType == null || managerType == null) {
        XLog.w(TAG, "定位 SDK 入口不可用")
        FeatureCapability.runtimeFailure(FEATURE_ID, "定位 SDK 入口不可用")
        return
    }
    var installed = 0
    for (method in managerType.declaredMethods) {
        if (method.name != "requestLocationUpdates" &&
                method.name != "requestSingleFreshLocation") continue
        val listenerIndex = listenerIndex(method, listenerType)
        if (listenerIndex < 0) continue
        val methodName = method.name
        val handle = context.hooks.hook(
                method,
                XposedInterface.Hooker { chain ->
                    hookRequestedListener(context, chain.getArgs().getOrNull(listenerIndex), methodName)
                    chain.proceed()
                },
                "x.location.sdk.$methodName"
        )
        if (handle != null) installed++
    }
    if (installed > 0) {
        FeatureCapability.clearRuntime(FEATURE_ID, "定位 SDK 入口")
        XLog.d(TAG, "定位 SDK 入口已接管：$installed 个请求方法")
    } else {
        FeatureCapability.runtimeFailure(FEATURE_ID, "定位 SDK 入口未接管")
    }
}

private fun installSourceHooks(context: FeatureContext, loader: ClassLoader) {
    hookSdkLocationImpl(context, loader)
    if (context.isSandboxProcess) hookSystemLocation(context)
}

private fun hookSdkLocationImpl(context: FeatureContext, loader: ClassLoader) {
    val shell = loadClass(SDK_MANAGER, loader) ?: return
    if (hookWithProxyLoader(context, shell)) return
    for (method in shell.declaredMethods) {
        if (method.name != "getInstance" || !Modifier.isStatic(method.modifiers)) continue
        context.hooks.hook(
                method,
                XposedInterface.Hooker { chain ->
                    val result = chain.proceed()
                    hookWithProxyLoader(context, shell)
                    result
                },
                "x.location.sdk.init"
        )
    }
}

private fun hookWithProxyLoader(context: FeatureContext, shell: Class<*>): Boolean {
    for (field in shell.declaredFields) {
        if (field.type != Class::class.java) continue
        val value = try {
            field.isAccessible = true
            field.get(null)
        } catch (_: Throwable) {
            continue
        }
        if (value !is Class<*>) continue
        val componentLoader = value.classLoader ?: continue
        if (hookLocationImpl(context, componentLoader)) return true
    }
    return false
}

private fun hookLocationImpl(context: FeatureContext, componentLoader: ClassLoader): Boolean {
    val key = System.identityHashCode(componentLoader).toString()
    if (!LocationState.probedLoaders.add(key)) return true
    val impl = try {
        Class.forName(SDK_LOCATION_IMPL, false, componentLoader)
    } catch (t: Throwable) {
        LocationState.probedLoaders.remove(key)
        XLog.w(TAG, "定位对象未接管：${XLog.errorType(t)}")
        FeatureCapability.runtimeFailure(FEATURE_ID, "定位对象未接管")
        return false
    }
    hookGetters(context, impl)
    hookLocationText(context, impl)
    FeatureCapability.clearRuntime(FEATURE_ID, "定位对象未接管")
    XLog.d(TAG, "定位对象已接管：${impl.name} 加载器：${componentLoader.javaClass.name}")
    return true
}

private fun hookLocationText(context: FeatureContext, implClass: Class<*>) {
    for (name in arrayOf("getName", "getAddress")) {
        val getter = findMethodRecursive(implClass, name) ?: continue
        if (getter.returnType != String::class.java) continue
        val key = getter.toGenericString()
        if (!LocationState.hookedGetters.add(key)) continue
        val config = context.config
        val sandbox = context.isSandboxProcess
        val diagnostics = context.diagnostics
        val firstHit = AtomicBoolean(true)
        val handle = context.hooks.hook(
                getter,
                XposedInterface.Hooker { chain ->
                    if (!LocationValues.allowed(config, sandbox)) {
                        chain.proceed()
                    } else {
                        val fake = LocationValues.name(config)
                        if (fake.isEmpty()) {
                            chain.proceed()
                        } else {
                            if (firstHit.compareAndSet(true, false)) {
                                XLog.i(TAG, "定位地名已替换：长度=${name.length}")
                            }
                            countHit(diagnostics, sandbox)
                            fake
                        }
                    }
                },
                "x.location.text.$name"
        )
        if (handle == null) LocationState.hookedGetters.remove(key)
    }
}

private fun hookSystemLocation(context: FeatureContext) {
    val location = try {
        Class.forName(ANDROID_LOCATION, false, ClassLoader.getSystemClassLoader())
    } catch (t: Throwable) {
        XLog.w(TAG, "系统 Location 未接管：${XLog.errorType(t)}")
        return
    }
    hookCoordinateGetter(context, declared(location, "getLatitude"), true)
    hookCoordinateGetter(context, declared(location, "getLongitude"), false)
    XLog.d(TAG, "系统 Location 已接管：$ANDROID_LOCATION")
    installProviderDiscovery(context)
}

private fun installProviderDiscovery(context: FeatureContext) {
    val manager = try {
        Class.forName("android.location.LocationManager", false, ClassLoader.getSystemClassLoader())
    } catch (t: Throwable) {
        XLog.w(TAG, "系统定位入口未接管：${XLog.errorType(t)}")
        return
    }
    var installed = 0
    for (method in manager.declaredMethods) {
        if (method.name != "requestLocationUpdates" &&
                method.name != "getLastKnownLocation") continue
        val index = method.parameterTypes.indexOfFirst {
            it.name == "android.location.LocationListener"
        }
        if (index < 0) continue
        val handle = context.hooks.hook(
                method,
                XposedInterface.Hooker { chain ->
                    try {
                        val listener = chain.getArgs().getOrNull(index)
                        if (listener != null) {
                            val found = listener.javaClass.classLoader ?: context.loader
                            hookLocationImpl(context, found)
                        }
                    } catch (_: Throwable) {
                    }
                    chain.proceed()
                },
                "x.location.provider.${method.name}"
        )
        if (handle != null) installed++
    }
    if (installed > 0) XLog.d(TAG, "系统定位入口已接管：$installed 个方法")
}

private fun hookRequestedListener(
        context: FeatureContext,
        listener: Any?,
        methodName: String
) {
    if (listener == null) return
    val listenerClass = listener.javaClass
    if (LocationState.hitReported.add("sdk:" + listenerClass.name)) {
        XLog.i(
                TAG,
                "SDK 定位请求: $methodName listener=${listenerClass.name} " +
                        "loader=${listenerClass.classLoader}"
        )
    }
    val callback = findListenerCallback(listenerClass)
    if (callback != null) hookCallback(context, callback)
}

private fun hookCallback(context: FeatureContext, callback: Method): Boolean {
    val key = callback.toGenericString()
    if (!LocationState.hookedCallbacks.add(key)) return true
    val config = context.config
    val sandbox = context.isSandboxProcess
    val diagnostics = context.diagnostics
    val declaringName = callback.declaringClass.name
    val firstHit = AtomicBoolean(true)
    val handle = context.hooks.hook(
            callback,
            XposedInterface.Hooker { chain ->
                if (firstHit.compareAndSet(true, false)) {
                    XLog.i(TAG, "定位回调首次命中：$declaringName")
                }
                if (LocationValues.enabled(config)) {
                    val location = chain.getArgs().getOrNull(0)
                    if (location != null) hookGetters(context, location.javaClass)
                    if (LocationValues.usable(
                                    LocationValues.latitude(config),
                                    LocationValues.longitude(config)
                            )) {
                        countHit(diagnostics, sandbox)
                    }
                }
                chain.proceed()
            },
            "x.location.callback"
    )
    if (handle == null) {
        LocationState.hookedCallbacks.remove(key)
        return false
    }
    return true
}

private fun hookGetters(context: FeatureContext, locationClass: Class<*>) {
    hookCoordinateGetter(context, findMethodRecursive(locationClass, "getLatitude"), true)
    hookCoordinateGetter(context, findMethodRecursive(locationClass, "getLongitude"), false)
}

private fun hookCoordinateGetter(
        context: FeatureContext,
        getter: Method?,
        latitude: Boolean
) {
    if (getter == null || getter.parameterTypes.isNotEmpty()) return
    val returnType = getter.returnType
    if (returnType != Double::class.javaPrimitiveType &&
            returnType != Double::class.javaObjectType) return
    if (Modifier.isAbstract(getter.modifiers) || Modifier.isStatic(getter.modifiers)) return
    val key = getter.toGenericString()
    if (!LocationState.hookedGetters.add(key)) return
    val config = context.config
    val sandbox = context.isSandboxProcess
    val diagnostics = context.diagnostics
    val declaringName = getter.declaringClass.name
    val methodName = getter.name
    val firstHit = AtomicBoolean(true)
    val handle = context.hooks.hook(
            getter,
            XposedInterface.Hooker { chain ->
                if (!LocationValues.enabled(config)) {
                    chain.proceed()
                } else if (sandbox && !LocationValues.appletEnabled(config)) {
                    logAppletPaused(declaringName, methodName)
                    chain.proceed()
                } else {
                    val value = if (latitude) {
                        LocationValues.latitude(config)
                    } else {
                        LocationValues.longitude(config)
                    }
                    val valid = if (latitude) {
                        LocationValues.validLatitude(value)
                    } else {
                        LocationValues.validLongitude(value)
                    }
                    if (!valid) {
                        chain.proceed()
                    } else {
                        if (firstHit.compareAndSet(true, false)) {
                            XLog.i(TAG, "经纬度 getter 首次命中：$declaringName")
                        }
                        countHit(diagnostics, sandbox)
                        value
                    }
                }
            },
            "x.location.getter"
    )
    if (handle == null) LocationState.hookedGetters.remove(key)
}

private fun countHit(diagnostics: SharedPreferences?, sandbox: Boolean) {
    if (!sandbox) XDiagnostics.hit(diagnostics, FEATURE_ID)
}

private fun logAppletPaused(declaringName: String, methodName: String) {
    val now = SystemClock.elapsedRealtime()
    if (now - LocationState.lastPausedLogAt < 2000L) return
    LocationState.lastPausedLogAt = now
    XLog.i(TAG, "小程序定位按子开关放行：$declaringName#$methodName")
}

private fun listenerIndex(method: Method, listenerType: Class<*>): Int =
        method.parameterTypes.indexOfFirst { listenerType.isAssignableFrom(it) }

private fun findListenerCallback(listenerClass: Class<*>): Method? {
    var current: Class<*>? = listenerClass
    while (current != null && current != Any::class.java) {
        for (method in current.declaredMethods) {
            if (!isLocationCallback(method)) continue
            try {
                method.isAccessible = true
            } catch (_: Throwable) {
            }
            return method
        }
        current = current.superclass
    }
    return null
}

private fun isLocationCallback(method: Method): Boolean {
    val types = method.parameterTypes
    return !Modifier.isAbstract(method.modifiers) &&
            !Modifier.isStatic(method.modifiers) &&
            method.name == "onLocationChanged" &&
            method.returnType == Void.TYPE &&
            types.size == 3 &&
            types[0].name.contains("TencentLocation") &&
            types[1] == Int::class.javaPrimitiveType &&
            types[2] == String::class.java
}

private fun findMethodRecursive(clazz: Class<*>, name: String): Method? {
    var current: Class<*>? = clazz
    while (current != null && current != Any::class.java) {
        try {
            val method = current.getDeclaredMethod(name)
            method.isAccessible = true
            return method
        } catch (_: NoSuchMethodException) {
            current = current.superclass
        } catch (_: Throwable) {
            return null
        }
    }
    return null
}

private fun declared(owner: Class<*>, name: String): Method? = try {
    owner.getDeclaredMethod(name)
} catch (_: Throwable) {
    null
}

private fun loadClass(name: String, loader: ClassLoader): Class<*>? = try {
    Class.forName(name, false, loader)
} catch (t: Throwable) {
    XLog.w(TAG, "定位类不可用 $name: ${XLog.errorType(t)}")
    null
}
