package com.x.feature

import android.content.res.Configuration
import android.graphics.Rect
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.graphics.text.LineBreaker
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import com.x.config.ConfigSource
import com.x.config.XSettings
import com.x.feature.wechat.MessageTimeLogic
import java.util.Locale
import java.util.TimeZone

/** 消息时间外观参数快照，配置改动时重建。 */
internal class MessageTimeStyle(
        val above: Boolean,
        val marginV: Float,
        val marginH: Float,
        val textSize: Float,
        val pattern: String,
        val lightColor: Int,
        val darkColor: Int
) {
    companion object {
        fun read(config: ConfigSource): MessageTimeStyle {
            fun size(key: String, default: Float) =
                    XSettings.messageTimeDimension(key, config.getString(key, "")) ?: default
            return MessageTimeStyle(
                    above = config.getString(XSettings.KEY_TIME_POSITION, "") == "above",
                    marginV = size(XSettings.KEY_MESSAGE_TIME_MARGIN_V, XSettings.DEFAULT_MESSAGE_TIME_MARGIN_V),
                    marginH = size(XSettings.KEY_MESSAGE_TIME_MARGIN_H, XSettings.DEFAULT_MESSAGE_TIME_MARGIN_H),
                    textSize = size(XSettings.KEY_MESSAGE_TIME_TEXT_SIZE, XSettings.DEFAULT_MESSAGE_TIME_TEXT_SIZE),
                    pattern = MessageTimeLogic.pattern(config),
                    lightColor = MessageTimeLogic.color(config, false),
                    darkColor = MessageTimeLogic.color(config, true)
            )
        }
    }
}

/** 在消息行内按头像位置摆放时间，保留原生时间和宿主消息布局。 */
internal class AvatarTime private constructor(private val root: ViewGroup) : View.OnLayoutChangeListener, View.OnAttachStateChangeListener {
    private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private var textLayout: StaticLayout? = null
    private val label = object : Drawable() {
        override fun draw(canvas: Canvas) {
            if (!isVisible) return
            val text = textLayout ?: return
            val checkpoint = canvas.save()
            canvas.translate(this.bounds.left.toFloat(), this.bounds.top.toFloat())
            text.draw(canvas)
            canvas.restoreToCount(checkpoint)
        }

        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
        override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter }
        @Deprecated("Android drawable opacity")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }
    private val bounds = Rect()
    private val ink = Rect()
    private var avatar: View? = null
    private var above = false
    private var gap = 0
    private var offset = 0
    private var lastText: String? = null
    private var contentChanged = true
    private var baseTop = root.paddingTop
    private var baseBottom = root.paddingBottom
    private var extraTop = 0
    private var extraBottom = 0
    private val edge = (2 * root.resources.displayMetrics.density).toInt()
    private var pending: Frame? = null
    private var measuredColumn = 0
    private var first = 0
    private var last = 0
    private var reserve = 0

    /** 同一列表的消息行在绘制前统一测量和补齐间距。 */
    private class Frame(private val list: ViewGroup) : ViewTreeObserver.OnPreDrawListener {
        private val rows = linkedSetOf<AvatarTime>()
        private var observer: ViewTreeObserver? = null
        private var firstCorrection = true

        fun add(row: AvatarTime) {
            rows.add(row)
            if (observer?.isAlive != true) {
                observer = list.viewTreeObserver.also { it.addOnPreDrawListener(this) }
            }
        }

        fun remove(row: AvatarTime) {
            rows.remove(row)
            if (rows.isEmpty()) stop()
        }

        private fun stop() {
            observer?.takeIf { it.isAlive }?.removeOnPreDrawListener(this)
            observer = null
        }

        override fun onPreDraw(): Boolean {
            stop()
            val batch = rows.toList()
            rows.clear()
            var changed = false
            for (row in batch) {
                if (row.pending !== this) continue
                row.pending = null
                if (!row.root.isAttachedToWindow || row.root.getTag(TAG) !== row) continue
                if (runCatching { row.layoutOverlay() }.getOrDefault(false)) {
                    changed = true
                    row.schedule()
                }
            }
            val defer = firstCorrection && changed
            if (defer) firstCorrection = false
            return !defer
        }
    }

    private fun schedule() {
        if (!root.isAttachedToWindow) return
        val list = root.parent as? ViewGroup ?: root
        val frame = list.getTag(FRAME_TAG) as? Frame ?: Frame(list).also { list.setTag(FRAME_TAG, it) }
        if (pending !== frame) {
            unschedule()
            pending = frame
        }
        frame.add(this)
    }

    private fun unschedule() {
        pending?.remove(this)
        pending = null
    }

    private fun render(avatar: View, seconds: Long, style: MessageTimeStyle) {
        if (avatar !== this.avatar) {
            this.avatar?.removeOnLayoutChangeListener(this)
            this.avatar = avatar
            contentChanged = true
            avatar.addOnLayoutChangeListener(this)
        }
        val density = root.resources.displayMetrics.density
        val night = root.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        val oldAbove = above
        val oldGap = gap
        val oldOffset = offset
        above = style.above
        gap = (style.marginV * density).toInt()
        offset = (style.marginH * density).toInt()
        val text = MessageTimeLogic.format(seconds, style.pattern, Locale.getDefault(), TimeZone.getDefault())
        val pixels = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, style.textSize, root.resources.displayMetrics)
        if (lastText != text || paint.textSize != pixels) {
            measuredColumn = 0
            lastText = text
            paint.textSize = pixels
            contentChanged = true
        }
        val color = if (night) style.darkColor else style.lightColor
        if (paint.color != color) {
            paint.color = color
            contentChanged = true
        }
        if (root.isAttachedToWindow && !root.isInLayout && !contentChanged && label.isVisible &&
                above == oldAbove && gap == oldGap && offset == oldOffset && !root.isLayoutRequested &&
                root.paddingTop == baseTop + extraTop && root.paddingBottom == baseBottom + extraBottom) return
        schedule()
        if (root.isAttachedToWindow && !root.isInLayout) label.invalidateSelf()
    }

    private fun syncPadding() {
        if (root.paddingTop != baseTop + extraTop) {
            baseTop = root.paddingTop
            extraTop = 0
        }
        if (root.paddingBottom != baseBottom + extraBottom) {
            baseBottom = root.paddingBottom
            extraBottom = 0
        }
    }

    private fun setSpacing(top: Int, bottom: Int) {
        if (extraTop == top && extraBottom == bottom) return
        extraTop = top
        extraBottom = bottom
        if (root.isPaddingRelative) {
            root.setPaddingRelative(root.paddingStart, baseTop + top, root.paddingEnd, baseBottom + bottom)
        } else {
            root.setPadding(root.paddingLeft, baseTop + top, root.paddingRight, baseBottom + bottom)
        }
    }

    private fun measureLabel(column: Int): Boolean {
        if (column == measuredColumn) return true
        val text = lastText ?: return false
        val width = kotlin.math.ceil(Layout.getDesiredWidth(text, paint)).toInt().coerceIn(1, column)
        val lines = StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
                .setIncludePad(false)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setBreakStrategy(LineBreaker.BREAK_STRATEGY_SIMPLE)
                .build()
        first = lines.height
        last = 0
        for (i in 0 until lines.lineCount) {
            paint.getTextBounds(text, lines.getLineStart(i), lines.getLineVisibleEnd(i), ink)
            if (ink.isEmpty) continue
            val baseline = lines.getLineBaseline(i)
            first = minOf(first, baseline + ink.top)
            last = maxOf(last, baseline + ink.bottom)
        }
        if (last <= first) return false
        // 同字号的数字共用高度，时间位置按实际字形边缘对齐。
        paint.getTextBounds("0123456789", 0, 10, ink)
        reserve = maxOf(last - first, ink.height() + lines.getLineBaseline(lines.lineCount - 1) -
                lines.getLineBaseline(0))
        textLayout = lines
        measuredColumn = column
        return true
    }

    private fun layoutOverlay(): Boolean {
        val view = avatar ?: return false
        if (view.visibility != View.VISIBLE || view.width <= 0 || view.height <= 0 || root.width <= 0) {
            label.setVisible(false, false)
            return false
        }
        view.getDrawingRect(bounds)
        root.offsetDescendantRectToMyCoords(view, bounds)
        val column = columnWidth(root.width, bounds.left, bounds.right)
        if (column <= 0 || !measureLabel(column)) {
            label.setVisible(false, false)
            return false
        }
        val lines = textLayout ?: return false
        syncPadding()
        val position = place(root.width, root.height, bounds.left, bounds.top, bounds.right, bounds.bottom,
                lines.width, first, last, above, gap, offset, reserve, edge,
                if (above) extraTop else extraBottom)
        val old = label.bounds
        val moved = old.left != position.x || old.top != position.y ||
                old.width() != lines.width || old.height() != lines.height
        if (moved) label.setBounds(position.x, position.y, position.x + lines.width, position.y + lines.height)
        if (!label.setVisible(true, false) && (moved || contentChanged)) label.invalidateSelf()
        contentChanged = false
        val top = if (above) position.extra else 0
        val bottom = if (above) 0 else position.extra
        if (top == extraTop && bottom == extraBottom) return false
        setSpacing(top, bottom)
        return true
    }

    override fun onViewAttachedToWindow(v: View) = schedule()

    override fun onViewDetachedFromWindow(v: View) = unschedule()

    override fun onLayoutChange(v: View, l: Int, t: Int, r: Int, b: Int,
                                oldL: Int, oldT: Int, oldR: Int, oldB: Int) {
        if (root.getTag(TAG) === this) schedule()
    }

    internal data class Placement(val x: Int, val y: Int, val extra: Int)

    companion object {
        private const val FRAME_TAG = 0x7F0EFF07
        private const val TAG = 0x7F0EFF04

        internal fun columnWidth(width: Int, left: Int, right: Int): Int =
                if (left + right <= width) right else width - left

        /** 时间留在头像列，消息行只补足字形与外侧间距所需的空间。 */
        internal fun place(width: Int, height: Int, left: Int, top: Int, right: Int, bottom: Int,
                           textWidth: Int, first: Int, last: Int, above: Boolean, gap: Int, offset: Int,
                           reserve: Int, edge: Int, applied: Int): Placement {
            val center = (left + right - textWidth) / 2
            val x = if (left + right <= width) (center + offset).coerceIn(0, right - textWidth)
                    else (center - offset).coerceIn(left, width - textWidth)
            val y = if (above) top - gap - last else bottom + gap - first
            val available = (if (above) top else height - bottom) - applied
            val extra = (reserve + gap + edge - available.coerceAtLeast(0)).coerceAtLeast(0)
            return Placement(x, y, extra)
        }

        private fun find(view: View, qq: Boolean): View? {
            if (view.visibility != View.VISIBLE) return null
            val name = view.javaClass.simpleName
            val named = name.contains("ChattingAvatar") || qq && (name.contains("Avatar", true) ||
                    name.contains("HeadIcon", true) || name.contains("HeadImageView", true) ||
                    name.contains("FaceImage", true))
            if (named && view !is ViewGroup) return view
            if (qq && view is android.widget.ImageView && view.id > 0) {
                val id = runCatching { view.resources.getResourceEntryName(view.id) }.getOrNull()
                if (id != null && (id.contains("avatar", true) || id.contains("head_icon", true))) return view
            }
            if (view is ViewGroup) for (i in 0 until view.childCount) find(view.getChildAt(i), qq)?.let { return it }
            return view.takeIf { named }
        }

        fun bind(root: ViewGroup, seconds: Long, style: MessageTimeStyle, qq: Boolean): Boolean {
            val existing = root.getTag(TAG) as? AvatarTime
            val cached = existing?.avatar
            val avatar = if (cached != null && usable(root, cached)) cached else find(root, qq)
            if (avatar == null) {
                clear(root)
                return false
            }
            val state = existing ?: AvatarTime(root).also {
                root.setTag(TAG, it)
                root.addOnAttachStateChangeListener(it)
                root.overlay.add(it.label)
                root.addOnLayoutChangeListener(it)
            }
            state.render(avatar, seconds, style)
            return true
        }

        /** 已缓存头像仍可见且挂在该行下时直接复用，省去每行递归查找。 */
        private fun usable(root: ViewGroup, avatar: View): Boolean {
            if (root.visibility != View.VISIBLE || avatar.visibility != View.VISIBLE) return false
            var parent = avatar.parent
            while (parent is View) {
                if (parent === root) return true
                parent = parent.parent
            }
            return false
        }

        fun clear(root: ViewGroup) {
            val state = root.getTag(TAG) as? AvatarTime ?: return
            root.removeOnAttachStateChangeListener(state)
            root.removeOnLayoutChangeListener(state)
            state.avatar?.removeOnLayoutChangeListener(state)
            state.unschedule()
            state.syncPadding()
            state.setSpacing(0, 0)
            root.overlay.remove(state.label)
            root.setTag(TAG, null)
        }
    }
}
