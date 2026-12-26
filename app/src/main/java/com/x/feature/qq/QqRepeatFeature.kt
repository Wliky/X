package com.x.feature.qq

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import com.x.adapt.qq.QqTargets
import com.x.compat.qq.QqAccess
import com.x.config.ConfigSource
import com.x.config.XConfig
import com.x.core.Reflect
import com.x.core.XLog
import com.x.diagnostics.FeatureCapability
import com.x.diagnostics.XDiagnostics
import com.x.feature.Feature
import com.x.feature.FeatureContext
import com.x.feature.wechat.FeatureSwitch
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.util.WeakHashMap

/**
 * QQ 复读：长按消息弹出菜单时补一项「复读」，点它把这条消息按原内容再发一次。
 *
 * 菜单由宿主按自己的项列表排布，因此往列表里补一项即可；补进去的那一项的文字、
 * 图标与点击都在排完之后由本功能接管，不依赖宿主菜单项的点击分发。
 */
class QqRepeatFeature : Feature {

    override val spec = QqFeatures.REPEAT

    private lateinit var config: ConfigSource
    private lateinit var loader: ClassLoader
    private var diagnostics: SharedPreferences? = null

    private var modelField: Field? = null
    private var modelOwner: Class<*>? = null

    /** 本次菜单补进去的那一项对应的消息记录。 */
    @Volatile
    private var ownRecord: Any? = null

    /** 已经补过项的菜单模型，避免同一次弹窗重复追加。 */
    private val prepared = WeakHashMap<Any, Boolean>()

    private var lastSendAt = 0L

    override fun install(context: FeatureContext) {
        config = context.config
        loader = context.loader
        diagnostics = context.diagnostics
        val rows = context.target(QqTargets.MENU_ROWS)
        if (rows == null) {
            XLog.w(TAG, "长按菜单钩子未命中，复读不可用")
            FeatureCapability.runtimeFailure(ID, "长按菜单钩子未命中", required = true)
            return
        }
        val hooked = context.hooks.hook(
                rows,
                XposedInterface.Hooker { chain ->
                    try {
                        prepare(chain.thisObject)
                    } catch (throwable: Throwable) {
                        XLog.w(TAG, "菜单复读补项失败：${throwable.javaClass.simpleName}")
                    }
                    val result = chain.proceed()
                    try {
                        decorate(chain.thisObject)
                    } catch (throwable: Throwable) {
                        XLog.w(TAG, "菜单复读渲染失败：${throwable.javaClass.simpleName}")
                    }
                    result
                },
                "$ID.prepare"
        )
        if (hooked == null) {
            XLog.w(TAG, "长按菜单钩子安装失败")
            FeatureCapability.runtimeFailure(ID, "长按菜单钩子安装失败", required = true)
        } else {
            FeatureCapability.clearRuntime(ID, "长按菜单")
            XLog.i(TAG, "长按菜单复读已装")
        }
    }

    /** 菜单重排前，把一项复读塞进宿主的菜单项列表。 */
    private fun prepare(layout: Any?) {
        if (layout !is ViewGroup || !enabled()) return
        val model = menuModel(layout)
        if (model == null) {
            XLog.w(TAG, "菜单复读跳过：布局上没有菜单模型")
            return
        }
        if (prepared.containsKey(model)) return
        val count = (call(model, "e") as? Number)?.toInt() ?: 0
        if (count <= 0) {
            XLog.w(TAG, "菜单复读跳过：菜单项数量：$count")
            return
        }
        val first = call(model, "b", 0) ?: run {
            XLog.w(TAG, "菜单复读跳过：取不到第一个菜单项")
            return
        }
        val message = call(first, "d") ?: run {
            XLog.w(TAG, "菜单复读跳过：菜单项里没有消息")
            return
        }
        val record = QqAccess.msgRecord(loader, message) ?: run {
            XLog.w(TAG, "菜单复读跳过：取不到消息记录")
            return
        }
        if (!QqAccess.canResend(loader, record)) {
            XLog.i(TAG, "菜单复读跳过：这类消息发不出去，${QqAccess.profile(loader, record)}")
            return
        }
        val item = newItem(layout.context, message) ?: return
        if (!addToModel(model, item)) {
            XLog.w(TAG, "菜单复读跳过：菜单项加不进去")
            return
        }
        ownRecord = record
        prepared[model] = true
        XLog.i(TAG, "菜单复读已补项：原项：$count")
    }

    /** 菜单排完后，把复读项的文字、图标与点击都换成自己的。 */
    private fun decorate(layout: Any?) {
        val root = layout as? ViewGroup ?: return
        val label = findLabel(root) ?: return
        val row = label.parent as? ViewGroup ?: return
        val record = ownRecord
        val icon = row.children().firstOrNull { it is ImageView } as? ImageView
        if (icon != null && icon.drawable !is RepeatGlyph) {
            icon.setImageDrawable(RepeatGlyph(icon.resources.displayMetrics.density))
        }
        // 宿主菜单项的点击由宿主的菜单项分发，这里直接接管这一行的点击，
        // 点下去只做两件事：收起弹窗、把这条消息再发一次。
        row.setOnClickListener {
            dismiss(layout)
            repeat(record)
        }
    }

    /** 按标题找复读项的文本控件，图标就在它所在的项里。 */
    private fun findLabel(root: ViewGroup): TextView? {
        for (child in root.children()) {
            if (child is TextView && child.text?.toString() == TITLE) return child
            if (child is ViewGroup) findLabel(child)?.let { return it }
        }
        return null
    }

    private fun ViewGroup.children(): List<View> =
            (0 until childCount).map { getChildAt(it) }

    /** 收起弹窗；布局类自带 dismiss。 */
    private fun dismiss(layout: Any?) {
        val target = layout ?: return
        val method = findMethod(target.javaClass, "dismiss", 0) ?: run {
            XLog.w(TAG, "复读后收起弹窗失败：找不到 dismiss")
            return
        }
        try {
            method.isAccessible = true
            method.invoke(target)
        } catch (throwable: Throwable) {
            XLog.w(TAG, "复读后收起弹窗失败：${throwable.javaClass.simpleName}")
        }
    }

    /** 造一个宿主菜单项实例，并把它读的字段填好：消息、上下文、标题。 */
    private fun newItem(context: Context, message: Any): Any? {
        val type = Reflect.classOf(QqTargets.MENU_ITEM_CLASS, loader) ?: run {
            XLog.w(TAG, "菜单复读跳过：菜单项类不可用")
            return null
        }
        val item = Reflect.allocate(type) ?: run {
            XLog.w(TAG, "菜单复读跳过：菜单项构造失败")
            return null
        }
        fill(item, message, context)
        return item
    }

    /**
     * 按字段类型填值：消息、标题、上下文各一份，其余包装类型给默认值。
     *
     * 菜单项构造器要一个宿主侧上下文对象，凑不齐参数时只能绕开构造器，
     * 因此它读的字段要在这里补齐，否则渲染时会读到空值。
     */
    private fun fill(item: Any, message: Any, context: Context) {
        var current: Class<*>? = item.javaClass
        while (current != null && current != Any::class.java) {
            for (field in current.declaredFields) {
                if (Modifier.isStatic(field.modifiers)) continue
                val value: Any = when {
                    field.type.isInstance(message) -> message
                    field.type == String::class.java -> TITLE
                    field.type == Context::class.java -> context
                    field.type == Boolean::class.javaObjectType -> false
                    else -> continue
                }
                try {
                    field.isAccessible = true
                    field.set(item, value)
                } catch (_: Throwable) {
                }
            }
            current = current.superclass
        }
    }

    /** 把项插到宿主菜单项列表首位。 */
    private fun addToModel(model: Any, item: Any): Boolean {
        val list = Reflect.read(model, Reflect.field(model.javaClass, "a"))
        if (list !is MutableList<*>) return false
        return try {
            @Suppress("UNCHECKED_CAST")
            (list as MutableList<Any?>).add(0, item)
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** 按名字与参数个数调用方法，失败返回 null。 */
    private fun call(target: Any, name: String, vararg args: Any?): Any? {
        val method = findMethod(target.javaClass, name, args.size) ?: return null
        return try {
            method.isAccessible = true
            method.invoke(target, *args)
        } catch (_: Throwable) {
            null
        }
    }

    /** 沿继承链找方法；菜单模型的方法不都在同一个类上。 */
    private fun findMethod(type: Class<*>, name: String, count: Int): java.lang.reflect.Method? {
        var current: Class<*>? = type
        while (current != null) {
            current.declaredMethods.firstOrNull { it.name == name && it.parameterCount == count }
                    ?.let { return it }
            current = current.superclass
        }
        return null
    }

    /** 菜单布局持有的菜单模型字段，首次使用时定位并缓存。 */
    private fun menuModel(layout: ViewGroup): Any? {
        val type = layout.javaClass
        if (modelOwner != type) {
            var current: Class<*>? = type
            var found: Field? = null
            while (current != null && current != Any::class.java && found == null) {
                found = current.declaredFields.firstOrNull {
                    it.type.name == QqTargets.MENU_MODEL_CLASS
                }?.apply { isAccessible = true }
                current = current.superclass
            }
            modelField = found
            modelOwner = type
        }
        return Reflect.read(layout, modelField)
    }

    /** 按原内容重发一次，两次触发之间留出间隔避免连点。 */
    private fun repeat(record: Any?) {
        if (record == null) return
        val now = SystemClock.uptimeMillis()
        if (now - lastSendAt < SEND_GAP_MS) return
        lastSendAt = now
        val app = QqAccess.appRuntime(loader) ?: return
        val peerUid = QqAccess.peerUid(loader, record)
        if (peerUid.isEmpty()) return
        val chatType = QqAccess.chatType(loader, record)
        val sent = QqAccess.resend(loader, app, record, peerUid, chatType)
        XLog.i(TAG, "菜单复读：会话类型 $chatType，结果：$sent")
        if (sent) XDiagnostics.hit(diagnostics, ID)
    }

    private fun enabled(): Boolean =
            FeatureSwitch.on(config, XConfig.KEY_REPEAT_MESSAGE, XConfig.DEFAULT_REPEAT_MESSAGE)

    /** 复读图标：圆环中间写 +1，线宽与描边端点按菜单图标的比例给。 */
    private class RepeatGlyph(private val density: Float) : Drawable() {

        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ICON_COLOR
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ICON_COLOR
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
        }

        override fun draw(canvas: Canvas) {
            val size = minOf(bounds.width(), bounds.height()).toFloat()
            if (size <= 0f) return
            stroke.strokeWidth = maxOf(2f * density, size * 0.083f)
            val cx = bounds.exactCenterX()
            val cy = bounds.exactCenterY()
            canvas.drawCircle(cx, cy, size * 0.36f, stroke)
            text.textSize = size * 0.32f
            val baseline = cy - (text.fontMetrics.ascent + text.fontMetrics.descent) / 2f
            canvas.drawText(PLUS_ONE, cx, baseline, text)
        }

        override fun setAlpha(alpha: Int) {
            stroke.alpha = alpha
            text.alpha = alpha
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            stroke.colorFilter = colorFilter
            text.colorFilter = colorFilter
            invalidateSelf()
        }

        @Suppress("OVERRIDE_DEPRECATION")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

        override fun getIntrinsicWidth(): Int = (ICON_DP * density).toInt()

        override fun getIntrinsicHeight(): Int = (ICON_DP * density).toInt()
    }

    companion object {
        private const val ID = "qq_repeat"
        private const val TAG = "X/QqRepeat"

        private const val TITLE = "复读"

        /** 自绘图标边长、圆内文字与颜色；长按菜单是深色底，图标固定白色。 */
        private const val ICON_DP = 24
        private const val ICON_COLOR = 0xFFFFFFFF.toInt()
        private const val PLUS_ONE = "+1"

        /** 两次复读之间的最小间隔，避免连点重复发送。 */
        private const val SEND_GAP_MS = 800L
    }
}
