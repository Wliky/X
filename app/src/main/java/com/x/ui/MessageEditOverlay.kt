package com.x.ui

import android.annotation.SuppressLint
import android.app.Activity
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.x.ui.components.XDateTimePicker
import com.x.ui.components.XDialogActions
import com.x.ui.components.XDialogForm
import com.x.ui.components.XDialogSummary
import com.x.ui.components.XLabeledInput
import java.time.LocalDateTime
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.window.WindowDialog

object MessageEditOverlay {

    private class Session(val mount: OverlayMount) {
        var visible by mutableStateOf(true)
        var next: (() -> Unit)? = null
    }

    interface Callbacks {
        fun onSave(text: String, quoted: String): Boolean
        fun onRestore(): Boolean
        fun errorMessage(): String = ""
    }

    interface TimeCallbacks {
        fun onSave(time: LocalDateTime): Boolean
        fun onRestore(): Boolean
        fun errorMessage(): String = ""
    }

    interface Handle {
        fun close()
        fun isShowing(): Boolean
    }

    @SuppressLint("StaticFieldLeak")
    @Volatile
    private var current: Session? = null

    internal fun isShowing(): Boolean = current != null

    @JvmStatic
    fun show(
        activity: Activity,
        title: String,
        summary: String,
        text: String,
        quoted: String,
        amountMode: Boolean,
        editableQuoted: Boolean,
        hasBackup: Boolean,
        callbacks: Callbacks
    ): Handle {
        val mount = OverlayMount.create(activity) ?: return EmptyHandle
        val session = Session(mount)
        val close = { session.visible = false }
        fun attach() {
            if (!session.visible || activity.isFinishing || activity.isDestroyed) return
            mount.attach()
            current = session
            mount.setThemedContent(activity) {
                EditContent(
                        show = session.visible,
                        title = title,
                        summary = summary,
                        text = text,
                        quoted = quoted,
                        amountMode = amountMode,
                        editableQuoted = editableQuoted,
                        hasBackup = hasBackup,
                        callbacks = object : Callbacks {
                            override fun onSave(text: String, quoted: String): Boolean =
                                    current === session && session.visible && callbacks.onSave(text, quoted)

                            override fun onRestore(): Boolean = current === session && session.visible && callbacks.onRestore()
                            override fun errorMessage(): String = callbacks.errorMessage()
                        },
                        onClose = close,
                        onDismissFinished = { finish(session) }
                )
            }
        }
        current?.let { previous -> previous.next = ::attach; previous.visible = false } ?: attach()

        return object : Handle {
            override fun close() = close()
            override fun isShowing(): Boolean = current === session && session.visible
        }
    }

    @JvmStatic
    fun showTime(
        activity: Activity,
        title: String,
        summary: String,
        value: LocalDateTime,
        hasBackup: Boolean,
        callbacks: TimeCallbacks,
        unavailableReason: String? = null
    ): Handle {
        val mount = OverlayMount.create(activity) ?: return EmptyHandle
        val session = Session(mount)
        val close = { session.visible = false }
        fun attach() {
            if (!session.visible || activity.isFinishing || activity.isDestroyed) return
            mount.attach()
            current = session
            mount.setThemedContent(activity) {
                TimeContent(
                        show = session.visible,
                        title = title,
                        summary = summary,
                        value = value,
                        hasBackup = hasBackup,
                        unavailableReason = unavailableReason,
                        callbacks = object : TimeCallbacks {
                            override fun onSave(time: LocalDateTime): Boolean =
                                    current === session && session.visible && callbacks.onSave(time)

                            override fun onRestore(): Boolean = current === session && session.visible && callbacks.onRestore()
                            override fun errorMessage(): String = callbacks.errorMessage()
                        },
                        onClose = close,
                        onDismissFinished = { finish(session) }
                )
            }
        }
        current?.let { previous -> previous.next = ::attach; previous.visible = false } ?: attach()

        return object : Handle {
            override fun close() = close()
            override fun isShowing(): Boolean = current === session && session.visible
        }
    }

    private fun finish(session: Session) {
        if (current !== session || session.visible) return
        session.mount.postAfterDetach {
            if (current !== session || session.visible) return@postAfterDetach
            current = null
            session.mount.detach()
            session.next?.invoke()
            com.x.diagnostics.AdaptationCheck.retryPending()
        }
    }

    @Composable
    private fun EditContent(
            show: Boolean,
            title: String,
            summary: String,
            text: String,
            quoted: String,
            amountMode: Boolean,
            editableQuoted: Boolean,
            hasBackup: Boolean,
            callbacks: Callbacks,
            onClose: () -> Unit,
            onDismissFinished: () -> Unit
    ) {
        var reply by remember { mutableStateOf(text) }
        var quotedText by remember { mutableStateOf(quoted) }
        var error by remember { mutableStateOf("") }

        WindowDialog(
                show = show,
                title = title,
                onDismissRequest = onClose,
                onDismissFinished = onDismissFinished
        ) {
            XDialogForm(
                    contentSpacing = 12.dp,
                    actions = {
                        if (error.isNotBlank()) {
                            Text(
                                    text = error,
                                    style = MiuixTheme.textStyles.footnote2,
                                    color = MiuixTheme.colorScheme.error,
                                    modifier = Modifier.fillMaxWidth(),
                                    textAlign = TextAlign.End
                            )
                        }
                        XDialogActions(
                                primaryText = "保存",
                                onPrimary = {
                                    val value = if (amountMode) reply.trim() else reply
                                    if (amountMode && value.isBlank()) {
                                        error = "请输入金额"
                                    } else if (callbacks.onSave(value, quotedText)) {
                                         onClose()
                                    } else {
                                          error = callbacks.errorMessage().ifBlank { "保存失败，内容已保留，请重试" }
                                    }
                                },
                                onClose = onClose,
                                secondaryText = if (hasBackup) "恢复原文" else null,
                                onSecondary = {
                                    if (callbacks.onRestore()) onClose()
                                    else error = callbacks.errorMessage().ifBlank { "恢复失败，备份已保留，请重试" }
                                }
                        )
                    }
            ) {
                XDialogSummary(summary, emptyText = "当前内容为空")
                XLabeledInput(
                        label = when {
                            amountMode -> "金额"
                            editableQuoted -> "回复内容"
                            else -> "消息内容"
                        },
                        value = reply,
                        singleLine = amountMode,
                        keyboardType = if (amountMode) KeyboardType.Decimal else KeyboardType.Text,
                        onValueChange = {
                            reply = it
                            error = ""
                        }
                )
                if (editableQuoted) {
                    XLabeledInput(
                            label = "引用内容",
                            value = quotedText,
                            onValueChange = {
                                quotedText = it
                                error = ""
                            }
                    )
                }
            }
        }
    }


    @Composable
    private fun TimeContent(
            show: Boolean,
            title: String,
            summary: String,
            value: LocalDateTime,
            hasBackup: Boolean,
            unavailableReason: String?,
            callbacks: TimeCallbacks,
            onClose: () -> Unit,
            onDismissFinished: () -> Unit
    ) {
        var selected by remember { mutableStateOf(value) }
        var error by remember { mutableStateOf("") }

        WindowDialog(
                show = show,
                title = title,
                onDismissRequest = onClose,
                onDismissFinished = onDismissFinished
        ) {
            XDialogForm(
                    contentSpacing = 12.dp,
                    actions = {
                        if (error.isNotBlank()) {
                            Text(
                                    text = error,
                                    style = MiuixTheme.textStyles.footnote2,
                                    color = MiuixTheme.colorScheme.error,
                                    modifier = Modifier.fillMaxWidth(),
                                    textAlign = TextAlign.End
                            )
                        }
                        XDialogActions(
                                primaryText = "保存",
                                primaryEnabled = unavailableReason == null,
                                onPrimary = {
                                    if (unavailableReason != null) return@XDialogActions
                                    if (callbacks.onSave(selected)) {
                                        onClose()
                                    } else {
                                        error = callbacks.errorMessage().ifBlank { "保存失败，显示记录已保留，请重试" }
                                    }
                                },
                                onClose = onClose,
                                secondaryText = if (hasBackup) "恢复原时间" else null,
                                onSecondary = {
                                    if (callbacks.onRestore()) onClose()
                                    else error = callbacks.errorMessage().ifBlank { "恢复失败，显示记录已保留，请重试" }
                                }
                        )
                    }
            ) {
                XDialogSummary(summary, emptyText = "当前时间未知")
                if (unavailableReason != null) {
                    XDialogSummary("$unavailableReason；仍可恢复原时间")
                } else XDateTimePicker(selected) {
                    selected = it
                    error = ""
                }
            }
        }
    }


    private object EmptyHandle : Handle {
        override fun close() = Unit
        override fun isShowing(): Boolean = false
    }
}
