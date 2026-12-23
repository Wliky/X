package com.x.ui

/** 朋友圈弹窗关闭、退出兜底与后续操作的单次交接。 */
internal class SnsOverlayLifecycle(
        private val scheduleFinish: (() -> Unit) -> Unit,
        private val release: () -> Unit
) {
    var closing = false
        private set
    private var finished = false
    private var next: (() -> Unit)? = null

    fun close(after: (() -> Unit)? = null) {
        if (finished) return
        next = after
        if (closing) return
        closing = true
        scheduleFinish(::finish)
    }

    fun finish() {
        if (!closing || finished) return
        finished = true
        val after = next
        next = null
        release()
        after?.invoke()
    }
}
