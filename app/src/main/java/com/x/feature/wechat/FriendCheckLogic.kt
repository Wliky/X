package com.x.feature.wechat

import java.util.Locale

/** 好友删除检测的纯逻辑：好友过滤、结果分类与发送间隔。 */
internal object FriendCheckLogic {

    const val MIN_INTERVAL_MS = 1500L
    const val MAX_INTERVAL_MS = 2500L

    enum class Verdict(val label: String) {
        NORMAL("正常"),
        DELETED("已删除"),
        SUSPECT("疑删除"),
        FAILED("检测失败")
    }

    data class Friend(val wxid: String, val name: String)

    data class Result(
            val wxid: String,
            val name: String,
            val verdict: Verdict,
            val detail: String,
            val deleted: Boolean = false
    )

    data class Summary(val deleted: Int, val suspect: Int, val failed: Int)

    /** 一次遍历统计已删除、疑删除与检测失败数量。 */
    fun summary(results: List<Result>): Summary {
        var deleted = 0
        var suspect = 0
        var failed = 0
        for (result in results) {
            when (result.verdict) {
                Verdict.DELETED -> if (!result.deleted) deleted++
                Verdict.SUSPECT -> if (!result.deleted) suspect++
                Verdict.FAILED -> failed++
                Verdict.NORMAL -> Unit
            }
        }
        return Summary(deleted, suspect, failed)
    }

    /** 尚未手动删除的已删除结果。 */
    fun deletedTargets(results: List<Result>): List<Result> =
            results.filter { it.verdict == Verdict.DELETED && !it.deleted }

    /** 可追加标签的已删除与疑删除结果。 */
    fun labelTargets(results: List<Result>): List<Result> =
            results.filter { !it.deleted && (it.verdict == Verdict.DELETED || it.verdict == Verdict.SUSPECT) }

    /** 检测失败的结果。 */
    fun failedTargets(results: List<Result>): List<Result> =
            results.filter { it.verdict == Verdict.FAILED }

    private val SYSTEM_IDS = setOf(
            "filehelper", "fmessage", "weixin", "floatbottle", "medianote", "newsapp",
            "notifymessage", "officialaccounts", "qqmail", "tmessage", "qmessage",
            "lbsapp", "shakeapp", "blogapp", "voipapp", "cardpackage",
            "brandsessionholder", "notification_messages"
    )

    /** 是否为可检测的好友 ID。 */
    fun usableFriendId(wxid: String?, self: String): Boolean {
        val id = wxid?.trim().orEmpty()
        if (id.isEmpty()) return false
        val lower = id.lowercase(Locale.ROOT)
        if (lower.endsWith("@chatroom") || lower.startsWith("gh_")) return false
        if (id in SYSTEM_IDS) return false
        return self.isBlank() || id != self
    }

    /** 按宿主回包判定好友关系状态。 */
    fun classify(errCode: Int, errMessage: String, reqKey: String?): Pair<Verdict, String> {
        val message = errMessage.trim()
        return when {
            isDeletedError(message) -> Verdict.DELETED to message.ifBlank { "已删除好友" }
            isSuspectError(message) -> Verdict.SUSPECT to message.ifBlank { "疑似删除" }
            (errCode == 0 || errCode == 2) && !reqKey.isNullOrBlank() ->
                Verdict.NORMAL to "好友关系正常"
            else -> Verdict.FAILED to message.ifBlank { "检测返回异常码 $errCode" }
        }
    }

    /** 回包文案是否明确表示对方已删除或不是好友。 */
    fun isDeletedError(message: String): Boolean {
        val text = message.trim()
        if (text.isEmpty()) return false
        return text.contains("不是收款方好友") ||
                text.contains("不是你好友") ||
                text.contains("不是你的好友") ||
                text.contains("开启朋友验证")
    }

    /** 回包文案是否提示关系异常但不足以确认对方已删除。 */
    fun isSuspectError(message: String): Boolean {
        val text = message.trim()
        if (text.isEmpty()) return false
        return text.contains("拒绝接收你的") ||
                text.contains("对方拒绝接收") ||
                text.contains("好友关系是否正常") ||
                text.contains("黑名单") ||
                text.contains("拉黑") ||
                text.contains("拒收") ||
                (text.contains("确认你") && text.contains("好友关系"))
    }

    /** 下一次发送相对本次发送时刻的间隔。 */
    fun nextInterval(random: kotlin.random.Random = kotlin.random.Random.Default): Long {
        val span = (MAX_INTERVAL_MS - MIN_INTERVAL_MS + 1L).toInt()
        return MIN_INTERVAL_MS + random.nextInt(span)
    }

    /** 清洗标签名，空名返回空串。 */
    fun cleanLabelName(name: String): String = name.trim().take(30)

    /** 解析标签 ID 串成去重列表，去掉微信附加的尾随空字符。 */
    fun splitLabelIds(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        val text = raw.trimEnd('\u0000').trim()
        if (text.isEmpty()) return emptyList()
        return text.split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    }
}
