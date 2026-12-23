package com.x.feature.wechat

import android.app.Activity
import com.x.data.XDataStore
import com.x.host.SelfAccount
import com.x.ui.SnsFakeOverlay

/** 伪集赞与伪评论的本地账本和弹窗入口。 */
internal object SnsFakeDialogs {
    fun showLike(
            activity: Activity?, snsId: String, defaultCount: Int, friends: Array<Array<String>>,
            onGenerate: SnsFakeOverlay.LikeCallback, onClear: Runnable
    ) {
        if (activity == null || activity.isFinishing || activity.isDestroyed) return
        val account = SelfAccount.wxid(activity)
        val selection = selection(activity)
        val entry = SnsFakeStore.read(activity, snsId)
        fun active(): Boolean = SelfAccount.wxid(activity) == account
        SnsFakeOverlay.showLike(
                activity = activity,
                existing = existingLikeSummary(entry),
                clearable = entry.likes.isNotEmpty(),
                initialCount = defaultCount,
                friends = friends,
                selected = selection.read(account, snsId, true),
                onSelectionChanged = { active() && selection.write(account, snsId, true, it) },
                onGenerate = SnsFakeOverlay.LikeCallback { count, selected ->
                    if (active()) onGenerate.onGenerate(count, selected)
                },
                onClear = SnsFakeOverlay.ClearCallback { if (active()) onClear.run() }
        )
    }

    fun showComment(
            activity: Activity?, snsId: String, friends: Array<Array<String>>, onChanged: (String) -> Unit
    ) {
        if (activity == null || activity.isFinishing || activity.isDestroyed) return
        val account = SelfAccount.wxid(activity)
        val selection = selection(activity)
        val entry = SnsFakeStore.read(activity, snsId)
        fun active(): Boolean = SelfAccount.wxid(activity) == account
        SnsFakeOverlay.showComment(
                activity = activity,
                existing = existingCommentSummary(entry),
                clearable = entry.comments.isNotEmpty(),
                friends = friends,
                selected = selection.read(account, snsId, false),
                onSelectionChanged = { active() && selection.write(account, snsId, false, it) },
                onConfirm = SnsFakeOverlay.CommentCallback { names, contents, selected ->
                    if (!active()) return@CommentCallback false
                    val latest = SnsFakeStore.read(activity, snsId)
                    val generated = SnsFakeComments.generate(friends, latest.comments, names, contents, selected)
                    if (generated.isEmpty()) return@CommentCallback false
                    latest.comments.addAll(generated)
                    if (!SnsFakeStore.write(activity, snsId, latest)) {
                        toast(activity, "保存账本失败，请重试")
                        return@CommentCallback false
                    }
                    val real = generated.count { !SnsFakePersonas.isFake(it.authorWxId) }
                    onChanged(if (generated.size > real) {
                        "已添加 ${generated.size} 条伪评论（好友 $real、虚构用户 ${generated.size - real}）"
                    } else "已添加 ${generated.size} 条伪评论")
                    true
                },
                onClear = SnsFakeOverlay.ClearCallback {
                    if (active()) SnsFakeSupport.clearComments(activity, snsId)
                }
        )
    }

    private fun selection(activity: Activity): SnsFakeSelection = SnsFakeSelection { account ->
        XDataStore.preferences(activity, "sns_fake_selection:$account")
    }

    private fun existingCommentSummary(entry: SnsFakeStore.Entry): String {
        if (entry.comments.isEmpty()) return ""
        val preview = entry.comments.take(3).joinToString("\n") { "${it.authorName}：${it.content}" }
        return "已有伪评论 ${entry.comments.size} 条：\n$preview"
    }

    private fun existingLikeSummary(entry: SnsFakeStore.Entry): String {
        if (entry.likes.isEmpty()) return ""
        val preview = entry.likes.take(8).joinToString("、") { it.displayName }
        return "已有伪点赞 ${entry.likes.size} 人：$preview${if (entry.likes.size > 8) " 等" else ""}"
    }

    private fun toast(activity: Activity, text: String) {
        com.x.core.XToast.show(activity, text)
    }
}
