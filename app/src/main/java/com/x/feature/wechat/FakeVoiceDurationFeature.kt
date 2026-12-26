package com.x.feature.wechat

import com.x.config.XConfig
import com.x.core.MethodDescriptor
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
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "X/FakeVoice"

/** 伪造语音时长：录音器时长方法返回配置毫秒数。 */
class FakeVoiceDurationFeature : Feature {

    /** 功能元数据。 */
    override val spec: FeatureSpec = FeatureRegistry.find("fake_voice_duration")!!

    /** 安装录音时长接管钩子。 */
    override fun install(context: FeatureContext) {
        val method = context.target("voice_recorder_duration")
        if (method == null) {
            XLog.w(TAG, "录音时长方法未命中，功能不可用")
            FeatureCapability.runtimeFailure(spec.id, "录音时长方法未命中", required = true)
            return
        }
        if (!VoiceDurationSignature.matches(method)) {
            XLog.w(TAG, "录音时长方法签名不符：${MethodDescriptor.describe(method)}")
            FeatureCapability.runtimeFailure(spec.id, "录音时长方法签名不符", required = true)
            return
        }
        val config = context.config
        val diagnostics = context.diagnostics
        val id = spec.id
        val reported = AtomicBoolean(false)
        val handle = context.hooks.hook(
                method,
                XposedInterface.Hooker { chain ->
                    if (!FeatureSwitch.on(
                                    config,
                                    XConfig.KEY_FAKE_VOICE_DURATION,
                                    XConfig.DEFAULT_FAKE_VOICE_DURATION
                            )) {
                        chain.proceed()
                    } else {
                        val ms = VoiceDurationSignature.parseMs(
                                config.getString(
                                        XConfig.KEY_FAKE_VOICE_DURATION_MS,
                                        XConfig.DEFAULT_FAKE_VOICE_DURATION_MS
                                )
                        )
                        if (reported.compareAndSet(false, true)) {
                            XDiagnostics.hit(diagnostics, id)
                            XLog.i(TAG, "首次伪造语音时长：${ms}ms")
                        }
                        ms
                    }
                },
                "x.fake_voice_duration"
        )
        if (handle != null) FeatureCapability.clearRuntime(spec.id, "录音时长")
        else FeatureCapability.runtimeFailure(spec.id, "录音时长钩子安装失败", required = true)
        XLog.i(
                TAG,
                if (handle != null) "伪造语音时长已接管: ${MethodDescriptor.describe(method)}"
                else "伪造语音时长钩子安装失败"
        )
    }
}

/** 录音时长方法形状。 */
object VoiceDurationSignature {

    /** 是否为无参 long 实例方法。 */
    fun matches(method: Method): Boolean =
            method.returnType == java.lang.Long.TYPE &&
                    method.parameterTypes.isEmpty() &&
                    !Modifier.isStatic(method.modifiers) &&
                    !Modifier.isAbstract(method.modifiers)

    /** 读取毫秒数并夹到合法区间。 */
    fun parseMs(raw: String): Long {
        val parsed = raw.trim().toLongOrNull()
                ?: XConfig.DEFAULT_FAKE_VOICE_DURATION_MS.toLong()
        return parsed.coerceIn(1000L, 60000L)
    }
}
