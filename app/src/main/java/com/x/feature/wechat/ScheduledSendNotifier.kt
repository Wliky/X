package com.x.feature.wechat

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.x.core.XLog

/** 定时发送失败通知，点击打开定时发送页面。 */
internal class ScheduledSendNotifier(
        private val context: Context,
        private val contentIntent: PendingIntent?
) {
    private val main = Handler(Looper.getMainLooper())
    private var channelCreated = false
    private var showing = false

    fun notifyFailure(task: ScheduledSendLogic.Task, reason: String) {
        main.post {
            try {
                val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return@post
                if (!channelCreated) {
                    manager.createNotificationChannel(
                            NotificationChannel(CHANNEL_ID, "定时发送", NotificationManager.IMPORTANCE_DEFAULT).apply {
                                description = "定时发送失败时提醒"
                            }
                    )
                    channelCreated = true
                }
                val fallback = reason.ifBlank { "发送失败" }
                val names = task.targets.associate { it.talker to it.name.ifBlank { it.talker } }
                val failed = task.deliveries
                        .filter { it.status == ScheduledSendLogic.Status.FAILED ||
                                it.status == ScheduledSendLogic.Status.IDLE }
                        .map { "${names[it.talker] ?: it.talker.ifBlank { "会话" }}：${it.result.ifBlank { fallback }}" }
                        .ifEmpty {
                            task.targets.map { "${it.name.ifBlank { it.talker }}：$fallback" }
                        }
                val firstLine = failed.firstOrNull() ?: fallback
                val expanded = failed.joinToString("\n") + "\n点击打开定时发送"
                val title = if (task.status == ScheduledSendLogic.Status.PARTIAL) "定时发送部分失败" else "定时发送失败"
                val builder = Notification.Builder(context, CHANNEL_ID)
                        .setSmallIcon(context.applicationInfo.icon.takeIf { it != 0 }
                                ?: android.R.drawable.stat_notify_error)
                        .setContentTitle(title)
                        .setContentText(firstLine)
                        .setStyle(Notification.BigTextStyle().bigText(expanded))
                        .setAutoCancel(true)
                contentIntent?.let(builder::setContentIntent)
                manager.notify(NOTIFICATION_ID, builder.build())
                showing = true
            } catch (t: Throwable) {
                XLog.w(TAG, "失败通知发送失败：${XLog.errorType(t)}")
            }
        }
    }

    fun clear() {
        main.post {
            if (!showing) return@post
            try {
                (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)
                        ?.cancel(NOTIFICATION_ID)
            } catch (_: Throwable) {
            }
            showing = false
        }
    }

    companion object {
        private const val TAG = "X/ScheduledSendNotice"
        private const val CHANNEL_ID = "x_scheduled_send"
        private const val NOTIFICATION_ID = 0x584553

        fun contentIntent(context: Context): PendingIntent? {
            return runCatching {
                val intent = Intent().apply {
                    setClassName(context.packageName, "com.tencent.mm.ui.LauncherUI")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    putExtra(ScheduledSendRuntime.EXTRA_OPEN, true)
                }
                PendingIntent.getActivity(context, 0x584554, intent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            }.getOrNull()
        }
    }
}
