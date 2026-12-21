package com.x.feature.wechat

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.os.Handler
import android.os.Looper
import com.x.core.XLog

/** 好友删除检测进度通知，点击打开模块页面。 */
internal class FriendCheckNotifier(
        private val context: Context,
        private val contentIntent: PendingIntent?
) {

    private val main = Handler(Looper.getMainLooper())
    @Volatile
    private var latest: FriendCheckRuntime.Snapshot? = null
    @Volatile
    private var renderPending = false
    private var lastKey = ""
    private var showing = false
    private var channelCreated = false

    fun update(snapshot: FriendCheckRuntime.Snapshot) {
        latest = snapshot
        if (renderPending) return
        renderPending = true
        main.post {
            renderPending = false
            render()
        }
    }

    fun clear() {
        latest = null
        if (renderPending) return
        renderPending = true
        main.post {
            renderPending = false
            cancel()
        }
    }

    private fun render() {
        val snapshot = latest
        if (snapshot == null || !snapshot.enabled) {
            cancel()
            return
        }
        if (snapshot.total <= 0 && snapshot.results.isEmpty()) {
            cancel()
            return
        }
        if (!snapshot.running && snapshot.pendingCount <= 0 && snapshot.status == "等待检测") {
            cancel()
            return
        }
        val prefix = when {
            snapshot.preparing -> "读取好友列表"
            snapshot.running -> "检测中${snapshot.checked}/${snapshot.total}"
            snapshot.status == "检测完成" -> "检测完成"
            snapshot.labeling -> "添加标签"
            snapshot.deleting -> "删除中"
            snapshot.status.startsWith("检测已暂停") || snapshot.pendingCount > 0 ->
                "已暂停${snapshot.checked}/${snapshot.total}"
            else -> ""
        }
        val counts = "已删${snapshot.deletedCount}·疑删${snapshot.suspectCount}·失败${snapshot.failedCount}"
        val text = if (prefix.isEmpty()) counts else "$prefix·$counts"
        val key = "${snapshot.total}|${snapshot.checked}|${snapshot.running}|${snapshot.preparing}|$text"
        if (key == lastKey && showing) return
        val manager = manager() ?: return
        try {
            if (!channelCreated) {
                manager.createNotificationChannel(
                        NotificationChannel(CHANNEL_ID, "好友删除检测", NotificationManager.IMPORTANCE_LOW).apply {
                            description = "显示好友删除检测进度"
                            setShowBadge(false)
                        }
                )
                channelCreated = true
            }
            val total = snapshot.total.coerceAtLeast(1)
            val builder = Notification.Builder(context, CHANNEL_ID)
                    .setSmallIcon(icon())
                    .setContentTitle("好友删除检测")
                    .setContentText(text)
                    .setShowWhen(false)
                    .setOnlyAlertOnce(true)
                    .setOngoing(snapshot.running || snapshot.preparing)
                    .setAutoCancel(!snapshot.running && !snapshot.preparing)
                    .setProgress(total, snapshot.checked.coerceIn(0, total), false)
            contentIntent?.let(builder::setContentIntent)
            manager.notify(NOTIFICATION_ID, builder.build())
            lastKey = key
            showing = true
        } catch (t: Throwable) {
            XLog.w(TAG, "状态通知失败：${XLog.errorType(t)}")
        }
    }

    private fun cancel() {
        if (!showing && lastKey.isEmpty()) return
        try {
            manager()?.cancel(NOTIFICATION_ID)
        } catch (_: Throwable) {
        }
        showing = false
        lastKey = ""
    }

    private fun manager(): NotificationManager? =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager

    private fun icon(): Int =
            context.applicationInfo.icon.takeIf { it != 0 } ?: android.R.drawable.stat_notify_sync

    private companion object {
        const val TAG = "X/FriendCheckNotice"
        const val CHANNEL_ID = "x_friend_check"
        const val NOTIFICATION_ID = 0x584643
    }
}
