package com.x.feature.wechat

import com.x.feature.Feature
import com.x.feature.FeatureContext
import com.x.host.SelfAccount

/** 自动确认发给当前账号的待领取转账。 */
internal class AutoReceiveTransferFeature : Feature {
    override val spec = WeChatFeatures.AUTO_RECEIVE_TRANSFER
    private var engine: PaymentEngine? = null

    override fun install(context: FeatureContext) {
        val runtime = PaymentEngine(context, spec, PaymentKind.TRANSFER)
        engine = runtime
        val requestClass = requireNotNull(context.targetClass("transfer_operation_scene"))
        runtime.hook(requireNotNull(context.target("transfer_operation_callback")), "x.payment.transfer.confirm")
        runtime.observe { message ->
            val transfer = TransferMessageParser.parse(MessageXml.bodyOf(message.content, message.isSend),
                    MessageXml.groupPrefix(message.content, message.isSend)?.removeSuffix(":\n") ?: message.talker.orEmpty()) ?: return@observe
            val owner = SelfAccount.wxid(context.appContext)
            if (!transfer.pending || owner.isBlank() || transfer.receiver != owner || transfer.payer == owner) return@observe
            runtime.enqueue("${transfer.transactionId}:${transfer.transferId}:${transfer.payer}", message, transfer.payer, owner) { task ->
                val request = TransferOperationFactory.create(requestClass, transfer, message.talker.orEmpty())
                if (request == null) runtime.fail(task, "转账确认请求签名不匹配")
                else runtime.send(task, request, "转账确认") { code, json ->
                    if (PaymentResponses.transferConfirmed(code, json)) runtime.success(task, transfer.totalFee.toLong())
                    else runtime.fail(task, "转账未确认收款或需要人工处理，错误码 $code", service = true)
                }
            }
        }
    }

    override fun onConfigChanged(featureId: String, enabled: Boolean) { if (!enabled) engine?.cancelWaiting() }
    override fun onAppearanceChanged(featureId: String) { engine?.cancelWaiting() }
}
