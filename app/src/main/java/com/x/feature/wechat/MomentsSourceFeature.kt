package com.x.feature.wechat

import com.x.config.ConfigSource
import com.x.config.XSettings
import com.x.core.Reflect
import com.x.core.XLog
import com.x.diagnostics.FeatureCapability
import com.x.diagnostics.XDiagnostics
import com.x.feature.Feature
import com.x.feature.FeatureContext
import io.github.libxposed.api.XposedInterface

internal data class SourceLabel(val id: String, val name: String) {
    val encoded get() = "$id|$name"
    companion object {
        val presets: List<SourceLabel> = SourceLabelDefaults.items.map { SourceLabel(it.first, it.second) }
        private val appId = Regex("w[xw][0-9a-fA-F]{16}")
        fun validId(id: String) = appId.matches(id.trim())
        fun validName(name: String) = name.trim().let { it.length in 1..64 && it.none(Char::isISOControl) }

        /** 空字符串表示清除来源，null 表示输入不完整或格式错误。 */
        fun encodeInput(id: String, name: String): String? = when {
            id.isBlank() && name.isBlank() -> ""
            validId(id) && validName(name) -> SourceLabel(id.trim(), name.trim()).encoded
            else -> null
        }

        fun parse(value: String): SourceLabel? {
            val id = value.substringBefore('|').trim()
            val name = value.substringAfter('|', "").trim()
            if (!validId(id) || !validName(name)) return null
            return SourceLabel(id, name)
        }

        /** 随机尾巴开启时从预设中随机选一个来源，否则读取已设置来源。 */
        fun resolve(config: ConfigSource, labelKey: String, randomKey: String): SourceLabel? {
            if (config.getBoolean(randomKey, false)) return presets.randomOrNull()
            return parse(config.getString(labelKey, ""))
        }
    }
}

internal class MomentsSourceFeature : Feature {
    override val spec = WeChatFeatures.MOMENTS_SOURCE

    private fun setting(context: FeatureContext): SourceLabel? {
        if (!FeatureSwitch.on(context.config, spec.configKey, false)) return null
        return SourceLabel.resolve(
                context.config, XSettings.KEY_MOMENTS_SOURCE_LABEL, XSettings.KEY_MOMENTS_SOURCE_RANDOM
        )
    }

    override fun install(context: FeatureContext) {
        val commit = context.target("source_commit")
        val id = context.target("source_sdk_id")
        val name = context.target("source_sdk_name")
        if (commit == null || id == null || name == null ||
                !listOf(id, name).all {
                    it.declaringClass == commit.declaringClass &&
                            it.returnType == commit.declaringClass && !Reflect.isStatic(it)
                }) {
            XLog.w("X/Source", "朋友圈来源接口未命中或签名不符，功能不可用")
            FeatureCapability.runtimeFailure(spec.id, "朋友圈来源接口未命中或签名不符", required = true)
            return
        }
        FeatureCapability.clearRuntime(spec.id, "朋友圈来源接口")
        context.hooks.hook(commit, XposedInterface.Hooker { chain ->
            val value = setting(context)
            if (value != null) runCatching {
                id.invoke(chain.getThisObject(), value.id)
                name.invoke(chain.getThisObject(), value.name)
                XDiagnostics.hit(context.diagnostics, spec.id)
                FeatureCapability.clearRuntime(spec.id, "朋友圈来源设置失败")
            }.onFailure {
                XLog.w("X/Source", "朋友圈来源设置失败：${XLog.errorType(it)}")
                FeatureCapability.runtimeFailure(spec.id, "朋友圈来源设置失败")
            }
            chain.proceed()
        }, "x.source.moments")
    }
}
