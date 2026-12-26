package com.x.feature.wechat

import com.x.config.ConfigSource
import com.x.config.XConfig
import com.x.config.XSettings
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/** 安全消息的开关判定、接口签名校验与发送标记。 */
internal object SecMsgLogic {

    /** 安全消息节点，不含 fold-reduce 字段。 */
    const val SEC_XML = "<sec_msg_node><sfn>1</sfn><bubble-type>2</bubble-type></sec_msg_node>"

    /** 发送安全消息：功能主开关与发送子开关同时开启。 */
    fun sendEnabled(config: ConfigSource): Boolean =
            FeatureSwitch.on(config, XConfig.KEY_SEC_MSG, XConfig.DEFAULT_SEC_MSG) &&
                    config.getBoolean(XSettings.KEY_SEC_MSG_SEND, XSettings.DEFAULT_SEC_MSG_SEND)

    /** 反安全消息：功能主开关与反安全子开关同时开启。 */
    fun antiEnabled(config: ConfigSource): Boolean =
            FeatureSwitch.on(config, XConfig.KEY_SEC_MSG, XConfig.DEFAULT_SEC_MSG) &&
                    config.getBoolean(XSettings.KEY_SEC_MSG_ANTI, XSettings.DEFAULT_SEC_MSG_ANTI)

    /** 仅自己发出的文本消息会被注入。 */
    fun isSelfText(isSend: Int, type: Int): Boolean = isSend == 1 && type == 1

    /** 消息节点写入：static(消息, String, boolean) -> void。 */
    fun mergeMatches(method: Method): Boolean =
            Modifier.isStatic(method.modifiers) &&
                    method.returnType == Void.TYPE &&
                    method.parameterCount == 3 &&
                    method.parameterTypes[1] == String::class.java &&
                    method.parameterTypes[2] == Boolean::class.javaPrimitiveType

    /** 原始安全判定：static(消息) -> boolean。 */
    fun rawMatches(method: Method): Boolean =
            Modifier.isStatic(method.modifiers) &&
                    method.returnType == Boolean::class.javaPrimitiveType &&
                    method.parameterCount == 1

    /** 从完整判定候选中筛出与原始判定同声明类、同参数类型的静态布尔方法并去重。 */
    fun antiTargets(raw: Method, candidates: List<Method>): List<Method> {
        val message = raw.parameterTypes.singleOrNull() ?: return emptyList()
        val seen = HashSet<String>()
        return candidates.filter { method ->
            method.declaringClass == raw.declaringClass &&
                    Modifier.isStatic(method.modifiers) &&
                    method.returnType == Boolean::class.javaPrimitiveType &&
                    method.parameterCount == 1 &&
                    method.parameterTypes[0] == message &&
                    !method.isBridge && !method.isSynthetic &&
                    !(method.name == raw.name && method.parameterTypes.contentEquals(raw.parameterTypes))
        }.filter { method ->
            seen.add(method.declaringClass.name + "#" + method.name + "(" +
                    method.parameterTypes.joinToString(",") { it.name } + ")")
        }
    }
}
