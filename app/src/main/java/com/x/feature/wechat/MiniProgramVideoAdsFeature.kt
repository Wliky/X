package com.x.feature.wechat

import com.x.config.XConfig
import com.x.core.MethodDescriptor
import com.x.core.Reflect
import com.x.core.XLog
import com.x.diagnostics.FeatureCapability
import com.x.diagnostics.XDiagnostics
import com.x.feature.Feature
import com.x.feature.FeatureContext
import com.x.feature.FeatureRegistry
import com.x.feature.FeatureSpec
import io.github.libxposed.api.XposedInterface
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "X/MicroVideoAds"

/**
 * 小程序广告：激励视频与插屏都在 JS 侧接管。
 *
 * 激励视频的完成判定有两条来源，各自独立接管：
 * 1. 小程序批量加载 JS 时追加一段 mock 脚本，`show()` 直接回调 `close{isEnded:true}`；
 * 2. JS Bridge 的 `subscribeHandler` 事件里把播放状态改成「已播完、已发奖」。
 *
 * 插屏广告只走脚本这条通道：把 `createInterstitialAd` 换成不渲染的假对象，
 * 调用方拿到成功返回即可继续，页面不会弹出广告。
 */
class MiniProgramVideoAdsFeature : Feature {

    /** 功能元数据。 */
    override val spec: FeatureSpec = FeatureRegistry.find("mini_program_video_ads")!!

    /** 安装全部通道。 */
    override fun install(context: FeatureContext) {
        val config = context.config
        val enabled = {
            FeatureSwitch.on(config, XConfig.KEY_SKIP_MINI_PROGRAM_VIDEO_ADS, spec.defaultEnabled)
        }
        val bridge = Reflect.classOf(BRIDGE_CLASS, context.loader)
        if (bridge == null) {
            XLog.w(TAG, "JS Bridge 未命中：$BRIDGE_CLASS")
            FeatureCapability.runtimeFailure(spec.id, "JS Bridge 未命中")
        } else {
            FeatureCapability.clearRuntime(spec.id, "JS Bridge")
            installBridgeEvents(context, bridge, enabled)
            installCallbacks(context, bridge, enabled)
        }
        installChannelsRewardResult(context, enabled)
        installPlayableStatus(context, enabled)
        val injected = AtomicBoolean(false)
        AppBrandScriptInjector.install(
                context,
                SCRIPT_JS,
                TAG,
                "x.micro_video.appbrand_inject",
                enabled,
                {
                    XDiagnostics.hit(context.diagnostics, spec.id)
                    if (injected.compareAndSet(false, true)) {
                        XLog.i(TAG, "激励广告 mock 已提交注入")
                    }
                }
        )
        val interstitialInjected = AtomicBoolean(false)
        AppBrandScriptInjector.install(
                context,
                INTERSTITIAL_JS,
                TAG,
                "x.micro_video.interstitial_inject",
                enabled,
                {
                    XDiagnostics.hit(context.diagnostics, spec.id)
                    if (interstitialInjected.compareAndSet(false, true)) {
                        XLog.i(TAG, "插屏广告 mock 已提交注入")
                    }
                }
        )
    }

    /** `subscribeHandler` 事件通道：改写视频状态与完成标记。 */
    private fun installBridgeEvents(
            context: FeatureContext,
            bridge: Class<*>,
            enabled: () -> Boolean
    ) {
        val method = Reflect.methodOrNull(bridge, "subscribeHandler",
                String::class.java, String::class.java, Int::class.javaPrimitiveType,
                String::class.java) ?: run {
            XLog.w(TAG, "subscribeHandler 未命中")
            FeatureCapability.runtimeFailure(spec.id, "订阅事件通道未命中")
            return
        }
        val announced = AtomicBoolean(false)
        val handle = context.hooks.hook(
                method,
                XposedInterface.Hooker { chain ->
                    if (!enabled()) {
                        return@Hooker chain.proceed()
                    }
                    val event = chain.args.getOrNull(0) as? String
                    val payload = chain.args.getOrNull(1) as? String
                    if (event == null || payload == null) {
                        return@Hooker chain.proceed()
                    }
                    val rewritten = MiniRewardPayload.state(event, payload) ?: return@Hooker chain.proceed()
                    val args = chain.args.toMutableList()
                    args[1] = rewritten
                    XDiagnostics.hit(context.diagnostics, spec.id)
                    if (announced.compareAndSet(false, true)) {
                        XLog.i(TAG, "激励视频状态已改写：$event")
                    }
                    chain.proceed(args.toTypedArray())
                },
                "x.micro_video.subscribe"
        )
        if (handle == null) {
            XLog.w(TAG, "subscribeHandler 钩子安装失败")
            FeatureCapability.runtimeFailure(spec.id, "订阅事件通道安装失败")
        } else {
            FeatureCapability.clearRuntime(spec.id, "订阅事件通道")
            XLog.i(TAG, "订阅事件通道已安装：" + MethodDescriptor.signature(method))
        }
    }

    /** `invokeCallbackHandler` 回调通道：`close` 时补足观看时长与完成标记。 */
    private fun installCallbacks(
            context: FeatureContext,
            bridge: Class<*>,
            enabled: () -> Boolean
    ) {
        val channels = listOf(
                1 to arrayOf<Class<*>?>(Int::class.javaPrimitiveType, String::class.java),
                2 to arrayOf<Class<*>?>(Int::class.javaPrimitiveType, String::class.java,
                        String::class.java)
        )
        var installed = 0
        val names = ArrayList<String>(channels.size)
        for ((jsonIndex, params) in channels) {
            val method = Reflect.methodOrNull(bridge, "invokeCallbackHandler", *params) ?: run {
                XLog.w(TAG, "invokeCallbackHandler($jsonIndex 参) 未命中")
                continue
            }
            // 两参重载里 callbackId 之后的第一个字符串也可能是 payload，主位改不到时退到相邻位。
            val indexes = if (jsonIndex == 2) listOf(jsonIndex, 1) else listOf(jsonIndex)
            val handle = context.hooks.hook(
                    method,
                    XposedInterface.Hooker { chain ->
                        if (!enabled()) {
                            return@Hooker chain.proceed()
                        }
                        val args = chain.args.toMutableList()
                        var changed = false
                        for (index in indexes) {
                            val payload = args.getOrNull(index) as? String ?: continue
                            val rewritten = MiniRewardPayload.close(payload) ?: continue
                            args[index] = rewritten
                            changed = true
                        }
                        if (!changed) return@Hooker chain.proceed()
                        XDiagnostics.hit(context.diagnostics, spec.id)
                        chain.proceed(args.toTypedArray())
                    },
                    "x.micro_video.callback.$jsonIndex"
            )
            if (handle == null) {
                XLog.w(TAG, "invokeCallbackHandler($jsonIndex 参) 钩子安装失败")
            } else {
                installed++
                names.add(MethodDescriptor.signature(method))
            }
        }
        if (installed > 0) FeatureCapability.clearRuntime(spec.id, "回调通道")
        else FeatureCapability.runtimeFailure(spec.id, "回调通道未安装")
        XLog.i(TAG, "回调通道接管 $installed/${channels.size} 个：" + names.joinToString(","))
    }

    /** 视频号直播激励广告的结果回传：错误码归零、观看时长抬到阈值。 */
    private fun installChannelsRewardResult(context: FeatureContext, enabled: () -> Boolean) {
        val receiver = context.targetClass("channels_reward_receiver") ?: run {
            XLog.w(TAG, "渠道奖励结果接收器未命中")
            FeatureCapability.runtimeFailure(spec.id, "渠道奖励结果接收器未命中")
            return
        }
        val processResult = Reflect.classOf(PROCESS_RESULT_CLASS, context.loader) ?: run {
            XLog.w(TAG, "IPC 结果类未命中：$PROCESS_RESULT_CLASS")
            FeatureCapability.runtimeFailure(spec.id, "渠道奖励结果接收器未命中")
            return
        }
        val method = Reflect.methodOrNull(receiver, "onReceiveResult", processResult) ?: run {
            XLog.w(TAG, "onReceiveResult 未命中：${receiver.name}")
            FeatureCapability.runtimeFailure(spec.id, "渠道奖励结果接收器未命中")
            return
        }
        val handle = context.hooks.hook(
                method,
                XposedInterface.Hooker { chain ->
                    if (!enabled()) {
                        return@Hooker chain.proceed()
                    }
                    val result = chain.args.getOrNull(0)
                    if (result != null && result.javaClass.name == CHANNELS_RESULT_CLASS &&
                            forceRewardResult(result)) {
                        XDiagnostics.hit(context.diagnostics, spec.id)
                    }
                    chain.proceed()
                },
                "x.micro_video.channels"
        )
        if (handle == null) {
            XLog.w(TAG, "onReceiveResult 钩子安装失败")
            FeatureCapability.runtimeFailure(spec.id, "渠道奖励结果接收器未命中")
        } else {
            FeatureCapability.clearRuntime(spec.id, "渠道奖励结果接收器")
            XLog.i(TAG, "直播奖励结果通道已安装：" + MethodDescriptor.signature(method))
        }
    }

    /** 把奖励结果改成「成功 + 已看完」，返回是否改到。 */
    private fun forceRewardResult(result: Any): Boolean {
        val type = result.javaClass
        val errCode = runCatching {
            type.getDeclaredField("d").apply { isAccessible = true }
        }.getOrNull()
        val duration = runCatching {
            type.getDeclaredField("e").apply { isAccessible = true }
        }.getOrNull()
        if (errCode == null || duration == null) {
            XLog.w(TAG, "奖励结果字段缺失：${type.name}")
            return false
        }
        val before = runCatching { errCode.getInt(result) }.getOrDefault(-1)
        val proto = runCatching { duration.get(result) }.getOrNull()
        val beforeDuration = proto?.let { value ->
            runCatching {
                value.javaClass.getMethod("getInteger", Int::class.javaPrimitiveType)
                        .invoke(value, 0) as? Int
            }.getOrNull()
        } ?: -1
        if (proto != null && beforeDuration < REWARD_TARGET_S) {
            runCatching {
                proto.javaClass.getMethod("set", Int::class.javaPrimitiveType, Any::class.java)
                        .invoke(proto, 0, Integer.valueOf(REWARD_TARGET_S))
            }.onFailure { XLog.w(TAG, "观看时长改写失败：${it.javaClass.simpleName}") }
        }
        val written = runCatching { errCode.setInt(result, 0) }.isSuccess
        if (written) {
            XLog.i(TAG, "激励奖励已放行：errCode $before：0, 时长 $beforeDuration")
        }
        return written
    }

    /** 试玩广告的结算开关：`isEnd` 强制 true。 */
    private fun installPlayableStatus(context: FeatureContext, enabled: () -> Boolean) {
        var installed = 0
        val names = ArrayList<String>(PLAYABLE_STATUS_TARGETS.size)
        for (targetId in PLAYABLE_STATUS_TARGETS) {
            val type = context.targetClass(targetId) ?: continue
            val method = type.declaredMethods.firstOrNull { candidate ->
                candidate.name == "t" && candidate.parameterTypes.size == 1 &&
                        JSONObject::class.java.isAssignableFrom(candidate.parameterTypes[0])
            } ?: continue
            method.isAccessible = true
            val handle = context.hooks.hook(
                    method,
                    XposedInterface.Hooker { chain ->
                        if (!enabled()) {
                            return@Hooker chain.proceed()
                        }
                        val payload = chain.args.getOrNull(0) as? JSONObject
                        if (payload != null && !payload.optBoolean(PLAYABLE_END_KEY, false)) {
                            if (runCatching { payload.put(PLAYABLE_END_KEY, true) }.isFailure) return@Hooker chain.proceed()
                            XDiagnostics.hit(context.diagnostics, spec.id)
                            XLog.i(TAG, "试玩广告状态已强制完成：${type.name}#t")
                        }
                        chain.proceed()
                    },
                    "x.micro_video.playable.${type.simpleName}"
            )
            if (handle != null) {
                installed++
                names.add(MethodDescriptor.signature(method))
            }
        }
        if (installed == 0) {
            XLog.w(TAG, "试玩广告状态桥未命中")
            FeatureCapability.runtimeFailure(spec.id, "试玩广告状态桥未命中")
        } else {
            FeatureCapability.clearRuntime(spec.id, "试玩广告状态桥")
            XLog.i(TAG, "试玩广告状态桥接管 $installed/${PLAYABLE_STATUS_TARGETS.size} 个：" +
                    names.joinToString(","))
        }
    }

    private companion object {
        /** JS Bridge，类名与方法名未混淆。 */
        const val BRIDGE_CLASS = "com.tencent.mm.appbrand.commonjni.AppBrandJsBridgeBinding"

        /** 直播激励广告的结果类（`private_openChannelsLive` 链路）。 */
        const val CHANNELS_RESULT_CLASS =
                "com.tencent.mm.plugin.appbrand.jsapi.channels.OpenChannelsRewardedVideoAdResult"
        const val PROCESS_RESULT_CLASS =
                "com.tencent.mm.plugin.appbrand.ipc.AppBrandProxyUIProcessTask\$ProcessResult"

        /** 回传给小程序 JS 的观看时长目标值（秒），大于常见广告时长。 */
        const val REWARD_TARGET_S = 120

        /** 试玩广告的结算开关字段与状态上报目标。 */
        const val PLAYABLE_END_KEY = "isEnd"
        val PLAYABLE_STATUS_TARGETS = listOf("playable_status_new", "playable_status_old")

        /**
         * 插屏广告的 mock 脚本。
         *
         * 与激励视频分开投递：两者生命周期不同，插屏只需要 `show()` 不真的弹出，
         * 并在无人监听时也能正常返回，避免小程序卡在等关闭回调上。
         * 开头的探测日志把运行时实际暴露的广告接口打出来，换版本时据此确认接口名。
         */
        const val INTERSTITIAL_JS = """
;(function (root) {
  'use strict'
  var KEY = 'createInterstitialAd'
  var EVENTS = ['load', 'error', 'close']
  function log(msg) {
    try {
      if (typeof console !== 'undefined' && console.error) { console.error('[X] ' + msg) }
    } catch (e) {}
  }
  function makeAd() {
    var store = Object.create(null)
    for (var i = 0; i < EVENTS.length; i++) { store[EVENTS[i]] = [] }
    function emit(type, payload) {
      var list = (store[type] || []).slice()
      for (var i = 0; i < list.length; i++) { try { list[i](payload) } catch (e) {} }
    }
    var ad = {
      load: function () { return Promise.resolve().then(function () { emit('load') }) },
      show: function () {
        setTimeout(function () { emit('close', { errCode: 0 }) }, 0)
        return Promise.resolve()
      },
      destroy: function () {
        for (var i = 0; i < EVENTS.length; i++) { store[EVENTS[i]] = [] }
      }
    }
    for (var i = 0; i < EVENTS.length; i++) {
      (function (type) {
        var cap = type.charAt(0).toUpperCase() + type.slice(1)
        ad['on' + cap] = function (fn) {
          if (typeof fn === 'function') { store[type].push(fn) }
        }
        ad['off' + cap] = function (fn) {
          if (fn) {
            var k = store[type].indexOf(fn)
            if (k >= 0) { store[type].splice(k, 1) }
          } else {
            store[type] = []
          }
        }
      })(EVENTS[i])
    }
    return ad
  }
  function probe(wx) {
    var names = []
    var keys = ['createRewardedVideoAd', 'createInterstitialAd', 'createCustomAd', 'createGridAd']
    for (var i = 0; i < keys.length; i++) {
      if (typeof wx[keys[i]] === 'function') { names.push(keys[i]) }
    }
    log('ads=' + (names.length ? names.join(',') : 'none'))
  }
  function install(target) {
    if (!target || !target.wx) { return false }
    var wx = target.wx
    if (typeof wx[KEY] !== 'function') { return false }
    if (wx[KEY].xInterstitialAdMock) { return true }
    var hooked = function () { return makeAd() }
    hooked.xInterstitialAdMock = true
    var wrote = false
    try {
      var desc = Object.getOwnPropertyDescriptor(wx, KEY)
      if (!desc || desc.configurable) {
        Object.defineProperty(wx, KEY, {
          configurable: true,
          enumerable: desc ? desc.enumerable : true,
          writable: true,
          value: hooked
        })
        wrote = wx[KEY] === hooked
      } else if (desc.writable) {
        wx[KEY] = hooked
        wrote = wx[KEY] === hooked
      } else {
        log('interstitial frozen')
      }
    } catch (e) {
      log('interstitial write fail: ' + e)
      return false
    }
    return wrote
  }
  var probed = false
  function attempt(target) {
    if (!target || !target.wx) { return false }
    if (!probed) {
      probed = true
      probe(target.wx)
    }
    return install(target)
  }
  if (attempt(root)) {
    log('interstitial mock ok@boot')
    return
  }
  var tries = 0
  var timer = setInterval(function () {
    tries += 1
    if (attempt(root)) {
      log('interstitial mock ok@' + tries)
      clearInterval(timer)
    } else if (tries > 200) {
      log('interstitial give up')
      clearInterval(timer)
    }
  }, 50)
})(
  typeof globalThis !== 'undefined' ? globalThis :
  typeof self !== 'undefined' ? self :
  typeof window !== 'undefined' ? window :
  typeof global !== 'undefined' ? global : this
)
"""

        /** 注入小程序运行时的 mock 脚本。 */
        const val SCRIPT_JS = """
;(function (root) {
  'use strict'
  var KEY = 'createRewardedVideoAd'
  var EVENTS = ['load', 'error', 'close']
  function newStore() {
    var store = Object.create(null)
    for (var i = 0; i < EVENTS.length; i++) { store[EVENTS[i]] = [] }
    return store
  }
  function emit(store, type, payload) {
    var list = (store[type] || []).slice()
    for (var i = 0; i < list.length; i++) { try { list[i](payload) } catch (e) {} }
  }
  function makeAd() {
    var store = newStore()
    var ad = {
      load: function () {
        return Promise.resolve().then(function () { emit(store, 'load') })
      },
      show: function () {
        setTimeout(function () {
          emit(store, 'close', { isEnded: true, errCode: 0 })
        }, 0)
        return Promise.resolve()
      },
      destroy: function () {
        for (var i = 0; i < EVENTS.length; i++) { store[EVENTS[i]] = [] }
      }
    }
    for (var i = 0; i < EVENTS.length; i++) {
      (function (type) {
        var cap = type.charAt(0).toUpperCase() + type.slice(1)
        ad['on' + cap] = function (fn) {
          if (typeof fn === 'function') { store[type].push(fn) }
        }
        ad['off' + cap] = function (fn) {
          if (fn) {
            var k = store[type].indexOf(fn)
            if (k >= 0) { store[type].splice(k, 1) }
          } else {
            store[type] = []
          }
        }
      })(EVENTS[i])
    }
    return ad
  }
  function log(msg) {
    try {
      if (typeof console !== 'undefined' && console.error) { console.error('[X] ' + msg) }
    } catch (e) {}
  }
  function install(target) {
    if (!target || !target.wx) { return false }
    var wx = target.wx
    if (typeof wx[KEY] !== 'function') { return false }
    if (wx[KEY].xRewardedAdMock) { return true }
    var hooked = function () { return makeAd() }
    hooked.xRewardedAdMock = true
    var wrote = false
    try {
      var desc = Object.getOwnPropertyDescriptor(wx, KEY)
      if (!desc || desc.configurable) {
        Object.defineProperty(wx, KEY, {
          configurable: true,
          enumerable: desc ? desc.enumerable : true,
          writable: true,
          value: hooked
        })
        wrote = wx[KEY] === hooked
      } else if (desc.writable) {
        wx[KEY] = hooked
        wrote = wx[KEY] === hooked
      } else {
        log('rewarded frozen')
      }
    } catch (e) {
      log('rewarded write fail: ' + e)
      return false
    }
    return wrote
  }
  if (install(root)) {
    log('rewarded mock ok@boot')
    return
  }
  var tries = 0
  var timer = setInterval(function () {
    tries += 1
    if (install(root)) {
      log('rewarded mock ok@' + tries)
      clearInterval(timer)
    } else if (tries > 200) {
      log('rewarded mock give up')
      clearInterval(timer)
    }
  }, 50)
})(
  typeof globalThis !== 'undefined' ? globalThis :
  typeof self !== 'undefined' ? self :
  typeof window !== 'undefined' ? window :
  typeof global !== 'undefined' ? global : this
)
"""
    }
}
