package com.x.feature.wechat

import com.x.feature.Feature
import com.x.feature.FeatureContext
import com.x.host.SelfAccount

/** 通过微信网络队列自动领取普通与企业红包。 */
internal class AutoRedPacketFeature : Feature {
    override val spec = WeChatFeatures.AUTO_RED_PACKET
    private var engine: PaymentEngine? = null

    override fun install(context: FeatureContext) {
        val runtime = PaymentEngine(context, spec, PaymentKind.RED_PACKET)
        engine = runtime
        val receive = requireNotNull(context.targetClass("red_packet_receive_scene"))
        runtime.hook(requireNotNull(context.target("red_packet_receive_callback")), "x.payment.receive")
        runtime.hook(requireNotNull(context.target("red_packet_open")), "x.payment.open")
        val unionReceive = context.targetClass("red_packet_receive_union_scene")
        val unionReceiveCallback = context.target("red_packet_receive_union_callback")
        val unionOpen = context.target("red_packet_open_union_callback")
        val unionAvailable = unionReceiveCallback != null && unionReceive != null && unionOpen != null &&
                RedPacketSignature.isNetEnd(unionReceiveCallback) && RedPacketSignature.isNetEnd(unionOpen) &&
                runtime.hook(unionReceiveCallback, "x.payment.union.receive", required = false) &&
                runtime.hook(unionOpen, "x.payment.union.open", required = false)
        runtime.observe { message ->
            val owner = SelfAccount.wxid(context.appContext)
            val packet = RedPacketMessageParser.parse(message, owner, PaymentPolicy.grabSelf(context.config)) ?: return@observe
            val exclusive = MessageXml.xmlTag(message.content, "exclusive_recv_username")
                    .ifBlank { MessageXml.xmlTag(message.content, "exclusive_recv_user") }
            if (exclusive.isNotBlank() && exclusive != owner) return@observe
            runtime.enqueue(packet.sendId, message, packet.sender, owner) { task ->
                if (packet.isUnion && !unionAvailable) {
                    runtime.fail(task, "企业红包接口不可用", service = true)
                } else {
                    val type = if (packet.isUnion) unionReceive!! else receive
                    val args = if (packet.isUnion) arrayOf<Any?>(1, packet.channelId, packet.sendId, packet.nativeUrl, 1, "v1.0")
                    else arrayOf<Any?>(packet.messageType, packet.channelId, packet.sendId, packet.nativeUrl, 1, "v1.0", packet.talker)
                    val request = construct(type, args)
                    runtime.send(task, request, "红包领取") { code, json ->
                        val timing = PaymentResponses.timing(code, json, packet.sendId)
                        if (timing == null) runtime.fail(task, "领取响应无有效拆包凭据", service = true)
                        else if (!runtime.allowed(task)) runtime.fail(task, "账号、开关或名单已变化", confirmed = false)
                        else {
                            val openType = requireNotNull(if (packet.isUnion) unionOpen else context.target("red_packet_open")).declaringClass
                            val common = arrayOf<Any?>(if (packet.isUnion) 1 else packet.messageType, packet.channelId,
                                    packet.sendId, packet.nativeUrl, packet.headImage, packet.senderTitle, packet.talker)
                            val layouts = if (packet.isUnion) listOf(common.plus(elements = arrayOf("v1.0", timing)), common.plus(elements = arrayOf("v1.0", timing, "")))
                            else listOf(common.plus(elements = arrayOf("v1.0", timing, "")), common.plus(elements = arrayOf("v1.0", timing)), common.plus(element = timing))
                            val open = layouts.firstNotNullOfOrNull { values -> runCatching { construct(openType, values) }.getOrNull() }
                            if (open == null) runtime.fail(task, "红包拆包请求构造失败")
                            else runtime.send(task, open, "红包拆包") { openCode, opened ->
                                val amount = PaymentResponses.redPacketFen(openCode, opened, packet.sendId)
                                if (amount == null) runtime.fail(task, "红包未领取成功：已领完、已过期或业务拒绝", service = true)
                                else runtime.success(task, amount)
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onConfigChanged(featureId: String, enabled: Boolean) { if (!enabled) engine?.cancelWaiting() }
    override fun onAppearanceChanged(featureId: String) { engine?.cancelWaiting() }

    private fun construct(type: Class<*>, values: Array<Any?>): Any {
        val constructor = type.declaredConstructors.singleOrNull { candidate ->
            candidate.parameterTypes.size == values.size && candidate.parameterTypes.withIndex().all { (index, parameter) ->
                if (values[index] is Int) parameter == Integer.TYPE || parameter == Int::class.javaObjectType
                else parameter == String::class.java
            }
        } ?: error("红包请求签名不匹配")
        return constructor.apply { isAccessible = true }.newInstance(*values)
    }
}
