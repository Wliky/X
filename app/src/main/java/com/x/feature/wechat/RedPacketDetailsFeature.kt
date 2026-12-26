package com.x.feature.wechat

import com.x.config.XConfig
import com.x.core.XLog
import com.x.diagnostics.FeatureCapability
import com.x.diagnostics.XDiagnostics
import com.x.feature.Feature
import com.x.feature.FeatureContext
import com.x.feature.FeatureRegistry
import com.x.feature.FeatureSpec
import io.github.libxposed.api.XposedInterface
import org.json.JSONObject
import java.lang.reflect.Method
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.regex.Pattern

private const val TAG = "X/RedPacket"
private const val TITLE_KEY = "headTitle"

/** 红包详情增强：把金额与个数写进详情标题并给领取时间补秒。 */
class RedPacketDetailsFeature : Feature {

    /** 功能元数据。 */
    override val spec: FeatureSpec = FeatureRegistry.find("red_packet_details")!!

    /** 安装网络回调与时间格式化钩子。 */
    override fun install(context: FeatureContext) {
        val config = context.config
        val diagnostics = context.diagnostics
        val id = spec.id
        val reported = AtomicBoolean(false)
        var hooked = 0
        for (key in listOf("red_packet_open", "red_packet_detail")) {
            val method = context.target(key)
            if (method == null || !RedPacketSignature.isNetEnd(method)) continue
            val handle = context.hooks.hook(
                    method,
                    XposedInterface.Hooker { chain ->
                        if (FeatureSwitch.on(
                                        config,
                                        XConfig.KEY_RED_PACKET_DETAILS,
                                        XConfig.DEFAULT_RED_PACKET_DETAILS
                                )) {
                            val args: List<*> = chain.getArgs()
                            val json = args.getOrNull(2) as? JSONObject
                            if (json != null && RedPacketJson.decorate(json) &&
                                    reported.compareAndSet(false, true)) {
                                XDiagnostics.hit(diagnostics, id)
                                XLog.i(TAG, "红包详情已增强")
                            }
                        }
                        chain.proceed()
                    },
                    "x.red_packet_details.$key"
            )
            if (handle != null) hooked++
        }
        val timeMethod = context.target("red_packet_time")
        if (timeMethod != null && RedPacketSignature.isTimeFormatter(timeMethod)) {
            val handle = context.hooks.hook(
                    timeMethod,
                    XposedInterface.Hooker { chain ->
                        val result = chain.proceed()
                        if (!FeatureSwitch.on(
                                        config,
                                        XConfig.KEY_RED_PACKET_DETAILS,
                                        XConfig.DEFAULT_RED_PACKET_DETAILS
                                ) || result !is String) {
                            result
                        } else {
                            RedPacketText.appendSeconds(result, chain.getArgs())
                        }
                    },
                    "x.red_packet_details.time"
            )
            if (handle != null) hooked++
        }
        if (hooked == 0) {
            XLog.w(TAG, "红包详情锚点全部未命中，功能不可用")
            FeatureCapability.runtimeFailure(spec.id, "红包详情锚点未命中", required = true)
        } else {
            FeatureCapability.clearRuntime(spec.id, "红包详情")
            XLog.i(TAG, "红包详情已安装，共接管 $hooked 个方法")
        }
    }
}

/** 红包锚点方法形状。 */
object RedPacketSignature {

    /** 是否为 onGYNetEnd(int, String, JSONObject) 回调。 */
    fun isNetEnd(method: Method): Boolean {
        val types = method.parameterTypes
        return method.name == "onGYNetEnd" &&
                method.returnType == Void.TYPE &&
                types.size == 3 &&
                types[0] == java.lang.Integer.TYPE &&
                types[1] == String::class.java &&
                types[2].name == "org.json.JSONObject"
    }

    /** 是否为红包包里的 (Context, long) String 格式化方法。 */
    fun isTimeFormatter(method: Method): Boolean {
        val types = method.parameterTypes
        return method.returnType == String::class.java &&
                types.size == 2 &&
                types[0].name == "android.content.Context" &&
                types[1] == java.lang.Long.TYPE &&
                method.declaringClass.name.contains("luckymoney")
    }
}

/** 红包详情文本生成。 */
object RedPacketText {

    private val MINUTE_ONLY = Pattern.compile("^\\d{1,2}:\\d{2}$")

    /** 给 HH:mm 格式补上秒。 */
    fun appendSeconds(text: String, args: List<*>): String {
        if (!MINUTE_ONLY.matcher(text).matches()) return text
        val millis = args.getOrNull(1) as? Long ?: 0L
        return text + String.format(Locale.US, ":%02d", (millis / 1000L) % 60L)
    }

    /** 分转元。 */
    fun yuan(fen: Long): String {
        val sign = if (fen < 0) "-" else ""
        val abs = kotlin.math.abs(fen)
        return sign + (abs / 100L).toString() + "." +
                String.format(Locale.US, "%02d", abs % 100L)
    }
}

/** 红包详情 JSON 改写。 */
object RedPacketJson {

    private val WRAPPERS = arrayOf("data", "detail", "extend")

    /** 把金额与个数写进详情标题。 */
    fun decorate(json: JSONObject): Boolean {
        val data = locate(json) ?: return false
        val total = optLong(data, "totalAmount")
        if (total <= 0L) return false
        val received = optLong(data, "recAmount")
        val totalNum = optLong(data, "totalNum").toInt()
        val recNum = optLong(data, "recNum").toInt()
        val text = StringBuilder()
        text.append("金额  ").append(RedPacketText.yuan(received)).append(" / ")
                .append(RedPacketText.yuan(total)).append(" 元")
        if (totalNum > 0) {
            text.append('\n').append("数量  ").append(recNum).append(" / ").append(totalNum)
        }
        val remain = total - received
        if (remain > 0) {
            text.append('\n').append("剩余  ").append(RedPacketText.yuan(remain)).append(" 元")
        }
        return try {
            data.put(TITLE_KEY, text.toString())
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** 定位带总额的业务对象。 */
    private fun locate(json: JSONObject): JSONObject? {
        if (json.has("totalAmount")) return json
        for (wrapper in WRAPPERS) {
            val nested = json.optJSONObject(wrapper)
            if (nested != null && nested.has("totalAmount")) return nested
        }
        return null
    }

    /** 读取金额字段。 */
    private fun optLong(json: JSONObject, key: String): Long {
        val value = json.opt(key) ?: return 0L
        return when (value) {
            is Number -> value.toLong()
            is String -> value.trim().toLongOrNull() ?: 0L
            else -> 0L
        }
    }
}
