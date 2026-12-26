package com.x.feature.wechat

import android.app.Activity
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.x.config.ConfigSource
import com.x.config.XConfig
import com.x.config.XSettings
import com.x.core.XLog
import com.x.diagnostics.FeatureCapability
import com.x.diagnostics.XDiagnostics
import com.x.feature.Feature
import com.x.feature.FeatureContext
import com.x.feature.FeatureRegistry
import com.x.feature.FeatureSpec
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.regex.Pattern

private const val TAG = "X/FakeBalance"

/** 锚点扫描的节点预算：覆盖整页卡片列表，同时限制单次 UI 线程开销。 */
private const val SCAN_BUDGET = 3000

/** 复扫节奏：首帧、250ms、800ms 各一次，够覆盖列表懒加载出来的标签。 */
private val RESCAN_DELAYS = longArrayOf(0L, 250L, 800L)

/** 兜底文案的最大层数：再远就说明这个金额不在零钱行里。 */
private const val NEARBY_DEPTH = 4

/** 伪造零钱：零钱与钱包首页显示设定金额。 */
class FakeBalanceFeature : Feature {

    /** 功能元数据。 */
    override val spec: FeatureSpec = FeatureRegistry.find("fake_balance")!!

    /** 控件 → 真实金额。字号落定后要按真实金额重算一次。 */
    private data class AmountBinding(val method: Method, val args: Array<Any?>,
                                     val config: ConfigSource, var shown: String? = null)
    private val originals = WeakHashMap<View, AmountBinding>()
    private val observers = WeakHashMap<View, AmountObserver>()
    private val balanceSkips = ConcurrentHashMap.newKeySet<String>()

    /** 控件已判定的归属：1 零钱、0 其它。未知不缓存，等文案落定后再判。 */
    private val matches = WeakHashMap<View, Int>()

    /** 最近一次判定看到的文案证据，只在判定失败时写日志用。 */
    private val lastEvidence = WeakHashMap<View, List<Pair<CharSequence?, Int>>>()

    private val reported = AtomicBoolean()
    private val tickerReported = AtomicBoolean()
    private val cellReported = AtomicBoolean()

    /** 安装零钱金额入口钩子。 */
    override fun install(context: FeatureContext) {
        val money = hookMoneyView(context, context.loader)
        val ticker = hookTicker(context, context.loader)
        val cell = hookWalletCell(context, context.loader)
        if (money + ticker + cell == 0) {
            XLog.w(TAG, "零钱金额锚点全部未命中，功能不可用")
            FeatureCapability.runtimeFailure(spec.id, "零钱金额锚点未命中", required = true)
            return
        }
        if (money > 0 || ticker > 0) FeatureCapability.clearRuntime(spec.id, "零钱金额")
        else FeatureCapability.runtimeFailure(spec.id, "零钱金额控件未接管")
        XLog.i(TAG, "伪造零钱已安装：金额控件 $money, 数字滚动 $ticker, 钱包首页 $cell")
    }

    /** 零钱详情页大字余额控件的三条 setter。 */
    private fun hookMoneyView(context: FeatureContext, loader: ClassLoader?): Int {
        val type = load(loader, "com.tencent.mm.plugin.wallet_core.ui.view.WcPayMoneyLoadingView")
                ?: return 0
        val config = context.config
        var hooked = 0
        for (method in type.declaredMethods) {
            if (!isAmountSetter(method)) continue
            val handle = context.hooks.hook(
                     method,
                     XposedInterface.Hooker { chain ->
                        amount(chain, config, method)
                    },
                    "x.fake_balance.money." + method.name
            )
            if (handle != null) hooked++
        }
        return hooked
    }

    /**
     * 新版零钱页直接把文本交给数字滚动控件；同一趟挂上 setTextSize：
     * 字号落定之前改金额会按默认字号排版，要等字号定下后按真实金额重放一次。
     */
    private fun hookTicker(context: FeatureContext, loader: ClassLoader?): Int {
        val type = load(loader, "com.robinhood.ticker.TickerView") ?: return 0
        val config = context.config
        var hooked = 0
        var sizeSetter: Method? = null
        val animated = type.declaredMethods.filter(FakeBalanceLogic::isAnimatedTickerSetter).singleOrNull()
        for (method in type.declaredMethods) {
            if (isTextSizeSetter(method)) {
                sizeSetter = method
                continue
            }
            if (!isTickerText(method) && method != animated) continue
            val handle = context.hooks.hook(
                    method,
                    XposedInterface.Hooker { chain ->
                        val self = chain.getThisObject()
                        if (tickerReported.compareAndSet(false, true)) {
                            XLog.i(TAG, "数字滚动控件命中：页面=" + activityName(self))
                        }
                        amount(chain, config, method)
                    },
                    "x.fake_balance.ticker." + method.name
            )
            if (handle != null) hooked++
        }
        val setter = sizeSetter ?: return hooked
        val handle = context.hooks.hook(
                setter,
                XposedInterface.Hooker { chain ->
                    val result = chain.proceed()
                    val self = chain.getThisObject()
                    if (enabled(config) && self is View) replay(self)
                    result
                },
                "x.fake_balance.ticker_size"
        )
        return if (handle != null) hooked + 1 else hooked
    }

    /** 钱包首页金额单元格的绑定方法。 */
    private fun hookWalletCell(context: FeatureContext, loader: ClassLoader?): Int {
        val type = load(loader, "com.tencent.mm.plugin.mall.ui.MallWalletSectionCellView")
                ?: return 0
        val config = context.config
        val diagnostics = context.diagnostics
        val id = spec.id
        var hooked = 0
        for (method in type.declaredMethods) {
            val index = singleStringIndex(method)
            if (index < 0) continue
            val handle = context.hooks.hook(
                    method,
                    XposedInterface.Hooker { chain ->
                        val args = chain.getArgs()
                        // 钱包首页同屏有「零钱」和「零钱通」两行，只认数据对象里的标识。
                        if (cellReported.compareAndSet(false, true)) {
                            XLog.i(TAG, "钱包首页单元格命中，参数数=${args.size}")
                            XLog.sample(TAG) { "钱包单元格：" + FakeBalanceLogic.describeStrings(args.firstOrNull()) }
                        }
                        if (!enabled(config)) {
                            chain.proceed()
                        } else if (args.isEmpty() || !FakeBalanceLogic.isBalanceCell(args[0])) {
                            chain.proceed()
                        } else {
                            XDiagnostics.hit(diagnostics, id)
                            rewrite(chain, config, index)
                        }
                    },
                    "x.fake_balance.cell." + method.name
            )
            if (handle != null) hooked++
        }
        return hooked
    }

    /** 按记下的真实金额重放一次，返回是否真的写进了控件；没有记录说明这一处还没被改过。 */
    private fun replay(view: View): Boolean {
        val binding = originals[view]
        if (binding == null) {
            if (balanceSkips.add("replay-miss|${activityName(view)}|" + view.javaClass.name)) {
                XLog.i(TAG, "金额重放跳过：页面=" + activityName(view) +
                        " 控件=" + view.javaClass.simpleName + " 原因=没有原始金额记录")
            }
            return false
        }
        val original = binding.args.firstOrNull() as? String
        if (original == null) {
            if (balanceSkips.add("replay-arg|${activityName(view)}|" + view.javaClass.name)) {
                XLog.i(TAG, "金额重放跳过：页面=" + activityName(view) + " 控件=" +
                        view.javaClass.simpleName + " 原因=首次参数不是文本")
            }
            return false
        }
        val enabled = enabled(binding.config)
        val match = balanceMatch(view)
        if (enabled && !match) reportBalanceSkip(view, binding.method)
        val rendered = if (enabled && match)
            FakeBalanceLogic.render(original, binding.config) ?: original else original
        if (binding.shown == rendered) return false
        try {
            val args = binding.args.copyOf().apply { this[0] = rendered }
            FakeBalanceLogic.withReentrancyGuard { binding.method.invoke(view, *args) }
            binding.shown = rendered
            if (rendered != original) report(original, rendered)
            return true
        } catch (error: Exception) {
            XLog.d(TAG, "金额重放失败：${error.javaClass.simpleName}")
            return false
        }
    }

    private fun amount(chain: XposedInterface.Chain, config: ConfigSource, method: Method): Any? {
        if (FakeBalanceLogic.reentrancyDepth() > 0) return chain.proceed()
        val view = chain.getThisObject() as? View ?: return chain.proceed()
        val args = chain.getArgs().toTypedArray()
        val raw = args.firstOrNull() as? String ?: return chain.proceed()
        originals[view] = AmountBinding(method, args, config, raw)
        val enabled = enabled(config)
        val match = balanceMatch(view)
        if (enabled && !match) reportBalanceSkip(view, method)
        val result = if (enabled && match) rewrite(chain, config, 0)
                else FakeBalanceLogic.withReentrancyGuard { chain.proceed() }
        if (!observers.containsKey(view)) {
            val observer = AmountObserver()
            observers[view] = observer
            view.addOnAttachStateChangeListener(observer)
            view.addOnLayoutChangeListener(observer)
        }
        view.post { replay(view) }
        return result
    }

    private inner class AmountObserver : View.OnAttachStateChangeListener, View.OnLayoutChangeListener {
        override fun onViewAttachedToWindow(view: View) { view.post { replay(view) } }
        override fun onViewDetachedFromWindow(view: View) {
            view.removeOnAttachStateChangeListener(this)
            view.removeOnLayoutChangeListener(this)
            observers.remove(view)
            originals.remove(view)
            matches.remove(view)
            lastEvidence.remove(view)
        }
        override fun onLayoutChange(view: View, left: Int, top: Int, right: Int, bottom: Int,
                                    oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int) {
            replay(view)
        }
    }

    private fun rewrite(chain: XposedInterface.Chain, config: ConfigSource, index: Int): Any? {
        val args = chain.getArgs()
        if (index >= args.size || args[index] !is String) return chain.proceed()
        if (FakeBalanceLogic.reentrancyDepth() > 0) return chain.proceed()
        val raw = args[index] as String
        val rendered = FakeBalanceLogic.render(raw, config) ?: return chain.proceed()
        if (rendered == raw) return FakeBalanceLogic.withReentrancyGuard { chain.proceed() }
        val self = chain.getThisObject()
        if (self is View) originals[self]?.shown = rendered
        report(raw, rendered)
        val mutated = args.toTypedArray()
        mutated[index] = rendered
        return FakeBalanceLogic.withReentrancyGuard { chain.proceed(mutated) }
    }

    private fun report(raw: String, rendered: String) {
        if (reported.compareAndSet(false, true)) {
            XLog.i(TAG, "首次改写零钱金额：原长度=${raw.length}，新长度=${rendered.length}")
            XLog.sample(TAG) { "零钱金额：$raw → $rendered" }
        }
    }

    private fun enabled(config: ConfigSource): Boolean =
            FeatureSwitch.on(config, XConfig.KEY_FAKE_BALANCE, XConfig.DEFAULT_FAKE_BALANCE)

    /**
     * 金额控件是不是零钱余额：先按「零钱」标签锚定，锚点说不清时用附近文案兜底，
     * 两处都给不出结论就按零钱处理，避免详情页这类没有标签文字的页面整页失效。
     */
    private fun balanceMatch(view: View): Boolean {
        when (matches[view]) {
            1 -> return true
            0 -> return false
        }
        val evidence = ArrayList<Pair<CharSequence?, Int>>()
        lastEvidence[view] = evidence
        val allowed = anchorMatch(view, evidence) ?: nearbyMatch(view, evidence) ?: true
        matches[view] = if (allowed) 1 else 0
        if (!allowed) scheduleRescan(view)
        return allowed
    }

    private fun reportBalanceSkip(view: View, method: Method) {
        val page = activityName(view)
        val title = pageTitle(view)
        val key = "${view.javaClass.name}|${method.name}|$page|$title"
        if (!balanceSkips.add(key)) return
        val nearby = FakeBalanceLogic.describeEvidence(lastEvidence[view].orEmpty())
        XLog.i(TAG, "零钱判定未命中：入口=${method.name} 页面=$page 标题=$title 附近=$nearby")
    }

    /** 判定用的页面根：控件还没挂到窗口时它的 rootView 只是自己那棵小树。 */
    private fun pageRoot(view: View): View? {
        val decor = try {
            FakeBalanceLogic.activityOf(view)?.window?.decorView
        } catch (_: Throwable) {
            null
        }
        return decor ?: view.rootView
    }

    /** 页面标题：零钱详情页与零钱通页同属一个宿主 Activity，靠标题区分。 */
    private fun pageTitle(view: View): String = try {
        FakeBalanceLogic.activityOf(view)?.title?.toString().orEmpty()
    } catch (_: Throwable) {
        ""
    }

    /** 金额入口的两种形态: 公开 setter 与被混淆的「金额 + 动画开关」重载。 */
    private fun isAmountSetter(method: Method): Boolean {
        if (method.returnType != Void.TYPE) return false
        val params = method.parameterTypes
        if (params.isEmpty() || params[0] != String::class.java) return false
        if (params.size == 1) {
            return method.name == "setMoney" || method.name == "setFirstMoney" ||
                    method.name == "setNewMoney"
        }
        for (i in 1 until params.size) {
            if (params[i] != java.lang.Boolean.TYPE) return false
        }
        return true
    }

    /** 金额文本入口: setText(String) 与 setText(String, boolean)。 */
    private fun isTickerText(method: Method): Boolean {
        if (method.name != "setText") return false
        if (method.returnType != Void.TYPE) return false
        val params = method.parameterTypes
        if (params.size == 1) return params[0] == String::class.java
        return params.size == 2 && params[0] == String::class.java &&
                params[1] == java.lang.Boolean.TYPE
    }

    private fun isTextSizeSetter(method: Method): Boolean =
            method.name == "setTextSize" && method.parameterTypes.size == 1 &&
                    method.parameterTypes[0] == java.lang.Float.TYPE

    /** 绑定方法里只有一个字符串参数，就是金额。 */
    private fun singleStringIndex(method: Method): Int {
        if (method.returnType != Void.TYPE) return -1
        val params = method.parameterTypes
        if (params.size < 5) return -1
        var index = -1
        for (i in params.indices) {
            if (params[i] == String::class.java) {
                if (index >= 0) return -1
                index = i
            }
        }
        return index
    }

    private fun activityName(target: Any?): String {
        if (target !is View) return "未知"
        return FakeBalanceLogic.activityOf(target)?.javaClass?.name ?: "未知"
    }

    /**
     * 从页面里的「零钱」标签往下定位：标签与金额共用同一个近祖先（同一行容器）才算零钱。
     * 命中返回 true，看得见标签但都不是零钱返回 false，看不到标签返回 null 交给兜底。
     */
    private fun anchorMatch(
            view: View,
            evidence: MutableList<Pair<CharSequence?, Int>>
    ): Boolean? {
        val root = pageRoot(view) ?: return null
        val anchors = ArrayList<TextView>()
        val budget = intArrayOf(SCAN_BUDGET)
        val allowWallet = FakeBalanceLogic.walletPage(activityName(view))
        collectAnchors(root, 0, anchors, budget, allowWallet)
        val page = activityName(view)
        if (balanceSkips.add("scan|$page|${anchors.size}|${view.isShown}")) {
            XLog.i(TAG, "零钱锚点扫描：页面=$page 标签=${anchors.size} 金额可见=${view.isShown}")
        }
        if (anchors.isEmpty()) return null
        val chain = ancestorChain(view)
        var bestAnchor: TextView? = null
        var bestDistance = Int.MAX_VALUE
        for (anchor in anchors) {
            var node: View? = anchor
            var fromAnchor = 0
            while (node != null && fromAnchor <= 12) {
                val fromView = chain.indexOfFirst { it === node }
                if (fromView >= 0) {
                    val distance = fromAnchor + fromView
                    if (distance < bestDistance) {
                        bestDistance = distance
                        bestAnchor = anchor
                    }
                    break
                }
                node = node.parent as? View
                fromAnchor++
            }
        }
        val anchor = bestAnchor
        if (anchor != null && FakeBalanceLogic.sameRow(bestDistance)) {
            evidence.add(anchor.text to bestDistance)
            reportAnchor(view, anchor.text, bestDistance)
            return true
        }
        val byRect = anchorByGeometry(view, anchors)
        if (byRect != null) {
            evidence.add(byRect.text to -1)
            reportAnchor(view, byRect.text, -1)
            return true
        }
        reportGeometryMiss(view, anchors)
        return null
    }

    /**
     * 锚点说不清时退回附近文案：标题能判就直接用，附近有零钱标签算命中，
     * 只有别的账户文案算否，什么都没有返回 null 交给默认。
     */
    private fun nearbyMatch(view: View, evidence: MutableList<Pair<CharSequence?, Int>>): Boolean? {
        val title = FakeBalanceLogic.balanceLabel(pageTitle(view))
        if (title != null) return title
        collectEvidence(view, evidence)
        return FakeBalanceLogic.nearestBalanceLabel(evidence)
    }

    /** 从金额控件往上 12 层、横向 4 层收集附近文案作为兜底证据。 */
    private fun collectEvidence(view: View, evidence: MutableList<Pair<CharSequence?, Int>>) {
        var current: View? = view
        var budget = 400
        for (depth in 0 until 12) {
            val node = current ?: break
            evidence.add(node.contentDescription to depth)
            if (node is TextView) evidence.add(node.text to depth)
            val parent = node.parent
            if (parent is ViewGroup) {
                budget = collectNearbyText(parent, node, 0, depth + 1, evidence, budget)
                if (budget <= 0) break
            }
            current = parent as? View
        }
    }

    /** 树距离说不通时按屏幕位置兜底：标签与金额必须同排且水平重叠，取中心最近的那个。 */
    private fun anchorByGeometry(view: View, anchors: List<TextView>): TextView? {
        if (!view.isShown) return null
        val viewRect = Rect()
        if (!view.getGlobalVisibleRect(viewRect)) return null
        val tolerance = maxOf(viewRect.height() / 2, dp(view, 12))
        var best: TextView? = null
        var bestGap = Int.MAX_VALUE
        for (anchor in anchors) {
            if (anchor === view || !anchor.isShown) continue
            val rect = Rect()
            if (!anchor.getGlobalVisibleRect(rect)) continue
            val hit = FakeBalanceLogic.sameRowGeometrically(
                    viewRect.top, viewRect.bottom, viewRect.left, viewRect.right,
                    rect.top, rect.bottom, rect.left, rect.right, tolerance
            )
            if (!hit) continue
            val gap = Math.abs(rect.centerY() - viewRect.centerY())
            if (gap < bestGap) {
                bestGap = gap
                best = anchor
            }
        }
        return best
    }

    /** 几何也没命中时把两边的屏幕位置记下来，便于按真机数据调容差。 */
    private fun reportGeometryMiss(view: View, anchors: List<TextView>) {
        val page = activityName(view)
        val viewRect = Rect()
        val visible = view.isShown && view.getGlobalVisibleRect(viewRect)
        var best: TextView? = null
        var bestRect: Rect? = null
        var bestGap = Int.MAX_VALUE
        for (anchor in anchors) {
            if (anchor === view || !anchor.isShown) continue
            val rect = Rect()
            if (!anchor.getGlobalVisibleRect(rect)) continue
            val gap = Math.abs(rect.centerY() - viewRect.centerY())
            if (gap < bestGap) {
                bestGap = gap
                best = anchor
                bestRect = rect
            }
        }
        val rect = bestRect
        val anchor = best
        if (rect == null || anchor == null) {
            if (balanceSkips.add("geo-miss|$page|none|$visible")) {
                XLog.i(TAG, "零钱几何未命中：页面=$page 金额可见=$visible 标签矩形=无")
            }
            return
        }
        val text = anchor.text?.toString()?.replace(Regex("\\s+"), "").orEmpty()
        val key = "geo-miss|$page|$text|${viewRect.top}|${rect.top}"
        if (!balanceSkips.add(key)) return
        XLog.i(TAG, "零钱几何未命中：页面=$page 金额=$viewRect 标签=$text$rect 中心差=$bestGap")
    }

    private fun dp(view: View, value: Int): Int =
            (value * view.resources.displayMetrics.density).toInt()

    /** 全树收集零钱行标签；钱包首页的零钱行写「钱包」，其余页面写「零钱」。 */
    private fun collectAnchors(
            view: View,
            depth: Int,
            out: MutableList<TextView>,
            budget: IntArray,
            allowWallet: Boolean
    ) {
        if (depth > 40 || budget[0] <= 0) return
        budget[0]--
        if (view is TextView && view.visibility == View.VISIBLE && view.isShown &&
                hitLabel(view.text, allowWallet)) {
            out.add(view)
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                collectAnchors(view.getChildAt(i), depth + 1, out, budget, allowWallet)
            }
        }
    }

    private fun hitLabel(value: CharSequence?, allowWallet: Boolean): Boolean =
            FakeBalanceLogic.balanceLabel(value) == true ||
                    (allowWallet && FakeBalanceLogic.walletLabel(value))

    /** 判定未命中时安排分帧复扫：金额 setter 常在标签挂上之前就被调用。 */
    private fun scheduleRescan(view: View) {
        val page = activityName(view)
        if (!balanceSkips.add("anchor-rescan|$page|${view.javaClass.name}")) return
        scheduleAnchorRescan(view, page, 0)
    }

    /** 复扫到「零钱」标签就丢掉首帧结论并按锚点重放，避免未命中的结果被缓存定死。 */
    private fun scheduleAnchorRescan(view: View, page: String, attempt: Int) {
        if (attempt >= RESCAN_DELAYS.size) return
        view.postDelayed({
            val root = pageRoot(view) ?: return@postDelayed
            val probes = ArrayList<TextView>()
            collectAnchors(root, 0, probes, intArrayOf(SCAN_BUDGET), FakeBalanceLogic.walletPage(page))
            if (probes.isEmpty()) {
                scheduleAnchorRescan(view, page, attempt + 1)
                return@postDelayed
            }
            val texts = probes.take(4).joinToString(",") {
                it.text?.toString()?.replace(Regex("\\s+"), "").orEmpty().take(8)
            }
            XLog.i(TAG, "零钱锚点复扫命中：页面=$page 标签=${probes.size} 文本=$texts")
            matches.remove(view)
            replay(view)
        }, RESCAN_DELAYS[attempt])
    }

    /** 金额控件到根方向的祖先链，用于求与标签的最近公共祖先。 */
    private fun ancestorChain(view: View): List<View> {
        val chain = ArrayList<View>(10)
        var node = view.parent as? View
        while (node != null && chain.size < 10) {
            chain.add(node)
            node = node.parent as? View
        }
        return chain
    }

    private fun reportAnchor(view: View, label: CharSequence?, distance: Int) {
        val text = label?.toString()?.replace(Regex("\\s+"), "").orEmpty()
        val where = if (distance < 0) "几何同排" else "距离=$distance"
        val key = "anchor|${activityName(view)}|$text|$where"
        if (!balanceSkips.add(key)) return
        XLog.i(TAG, "零钱标签锚定：标签=$text 页面=${activityName(view)} $where")
    }

    private fun collectNearbyText(
            view: View,
            source: View,
            depth: Int,
            distance: Int,
            texts: MutableList<Pair<CharSequence?, Int>>,
            budget: Int
    ): Int {
        var left = budget
        if (depth > 4 || view === source || left <= 0) return left
        left--
        view.contentDescription?.takeIf { it.isNotEmpty() }?.let { texts.add(it to distance) }
        if (view is TextView) {
            view.text?.takeIf { it.isNotEmpty() }?.let { texts.add(it to distance) }
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                left = collectNearbyText(view.getChildAt(i), source, depth + 1, distance + 1, texts, left)
                if (left <= 0) break
            }
        }
        return left
    }

    private fun load(loader: ClassLoader?, name: String): Class<*>? = try {
        Class.forName(name, false, loader)
    } catch (t: Throwable) {
        XLog.w(TAG, "类加载失败：$name (${t.message})")
        null
    }
}

/** 零钱金额计算。 */
object FakeBalanceLogic {

    /** 出现这些文案就绝不动手：它们的页面和零钱长得几乎一样。 */
    val BLOCKED_LABELS = listOf("零钱通", "理财通", "经营账户", "经营账号", "商户账户", "商户余额")

    /** 明确的零钱余额标签；其他文本保持未知。 */
    fun balanceLabel(value: CharSequence?): Boolean? {
        val text = value?.toString()?.replace(Regex("\\s+"), "").orEmpty()
        if (text.isEmpty()) return null
        if (BLOCKED_LABELS.any { text.contains(it) }) return false
        return if (text.contains("零钱") || text.contains("钱包余额")) true else null
    }

    /** 钱包首页把零钱这一行标成「钱包」，其它页面标成「零钱」。 */
    fun walletLabel(value: CharSequence?): Boolean {
        val text = value?.toString()?.replace(Regex("\\s+"), "").orEmpty()
        return text == "钱包" || text == "我的钱包"
    }

    /** 只有钱包首页允许「钱包」当锚点，避免其它页面把入口文案当成余额标签。 */
    fun walletPage(name: String): Boolean = name.lowercase(Locale.ROOT).contains("mall")

    /** 标签与金额共用一个近祖先（同一行容器）才算同一区域。 */
    fun sameRow(distance: Int): Boolean = distance <= 6

    /** 树距离失效时按视觉位置认「同一行」：水平必须重叠，垂直中心差不超过容差。 */
    fun sameRowGeometrically(
            viewTop: Int,
            viewBottom: Int,
            viewLeft: Int,
            viewRight: Int,
            anchorTop: Int,
            anchorBottom: Int,
            anchorLeft: Int,
            anchorRight: Int,
            tolerance: Int
    ): Boolean {
        if (tolerance <= 0) return false
        if (anchorRight < viewLeft || anchorLeft > viewRight) return false
        val viewCenter = (viewTop + viewBottom) / 2
        val anchorCenter = (anchorTop + anchorBottom) / 2
        return Math.abs(viewCenter - anchorCenter) <= tolerance
    }

    /** 最近的明确账户标签；超出兜底层数或等距冲突都不改写。 */
    fun nearestBalanceLabel(evidence: List<Pair<CharSequence?, Int>>): Boolean? {
        val matches = evidence.mapNotNull { (label, distance) ->
            balanceLabel(label)?.let { it to distance }
        }
        val nearest = matches.minOfOrNull { it.second } ?: return null
        if (nearest > NEARBY_DEPTH) return null
        val values = matches.filter { it.second == nearest }.map { it.first }.toSet()
        return if (values.size == 1) values.single() else false
    }

    /** 附近的文案证据：按距离排序，数字打码，只留前 6 条，供判定失败时定位。 */
    fun describeEvidence(evidence: List<Pair<CharSequence?, Int>>): String = evidence
            .mapNotNull { (label, distance) ->
                val text = label?.toString()?.replace(Regex("\\s+"), "") ?: return@mapNotNull null
                if (text.isEmpty()) return@mapNotNull null
                val masked = text.replace(Regex("\\d"), "·").take(12) + "@" + distance
                masked to distance
            }
            .sortedBy { it.second }
            .map { it.first }
            .distinct()
            .take(6)
            .joinToString(" ")

    /** 数字滚动控件的单一双参数金额入口。 */
    fun isAnimatedTickerSetter(method: Method): Boolean =
            !java.lang.reflect.Modifier.isStatic(method.modifiers) && method.returnType == Void.TYPE &&
                    method.parameterTypes.contentEquals(arrayOf(String::class.java, Boolean::class.javaPrimitiveType))

    /** 金额里可能带千分位、负号和小数，抠出第一段数字整体替换。 */
    private val NUMBER = Pattern.compile("-?\\d+(?:,\\d{3})*(?:\\.\\d+)?")

    /** 同一线程内的嵌套调用直接放行，避免「增加/减少」模式叠加成两倍。 */
    private val DEPTH: ThreadLocal<IntArray> = ThreadLocal.withInitial { intArrayOf(0) }

    /** 钱包首页单元格的标识值：只有「零钱」这一行是它，「零钱通」是 lqt_cell。 */
    private const val BALANCE_CELL = "balance_cell"

    /** 当前重入深度。 */
    fun reentrancyDepth(): Int = (DEPTH.get() ?: return 0)[0]

    /** 带重入保护执行。 */
    fun <T> withReentrancyGuard(block: () -> T): T {
        val depth = DEPTH.get() ?: intArrayOf(0)
        depth[0]++
        try {
            return block()
        } finally {
            depth[0]--
            if (depth[0] <= 0) {
                depth[0] = 0
                DEPTH.remove()
            }
        }
    }

    /** 设定金额。 */
    fun amountOf(config: ConfigSource): Double =
            config.getString(
                    XSettings.KEY_FAKE_BALANCE_AMOUNT,
                    XSettings.DEFAULT_FAKE_BALANCE_AMOUNT
            ).toDoubleOrNull() ?: 0.0

    /** 金额模式。 */
    fun modeOf(config: ConfigSource): String =
            config.getString(
                    XSettings.KEY_FAKE_BALANCE_MODE,
                    XSettings.FAKE_BALANCE_MODE_FIXED
            )

    /** 按模式计算金额。 */
    fun compute(mode: String, original: Double, amount: Double): Double = when (mode) {
        XSettings.FAKE_BALANCE_MODE_INCREASE -> original + amount
        XSettings.FAKE_BALANCE_MODE_DECREASE -> (original - amount).coerceAtLeast(0.0)
        else -> amount
    }

    /** 金额格式。 */
    fun format(value: Double): String =
            "¥" + String.format(Locale.getDefault(), "%.2f", value)

    /** 是否为金额文本。 */
    fun isAmountText(text: String): Boolean =
            Regex("^[¥￥]?\\d+\\.\\d{2}$").matches(text.trim())

    /** 解析金额文本。 */
    fun parseAmount(text: String): Double =
            text.trim().replace(Regex("[¥￥,\\s]"), "").toDoubleOrNull() ?: 0.0

    /** 保留货币符号与文字，只替换数字本身。 */
    fun render(raw: String, config: ConfigSource): String? {
        if (raw.isEmpty()) return null
        val amount = parse(amountOf(config).toString()) ?: return null
        val matcher = NUMBER.matcher(raw)
        if (!matcher.find()) return null
        val actual = parse(matcher.group()) ?: return null
        val target = when (modeOf(config)) {
            XSettings.FAKE_BALANCE_MODE_INCREASE -> actual.add(amount)
            XSettings.FAKE_BALANCE_MODE_DECREASE -> actual.subtract(amount)
            else -> amount
        }
        val safe = if (target.signum() < 0) BigDecimal.ZERO else target
        return raw.substring(0, matcher.start()) +
                safe.setScale(2, RoundingMode.HALF_UP).toPlainString() +
                raw.substring(matcher.end())
    }

    /** 数据对象的实例标识为 balance_cell 时匹配零钱行。 */
    fun isBalanceCell(data: Any?): Boolean {
        if (data == null) return false
        var type: Class<*>? = data.javaClass
        while (type != null && type != Any::class.java) {
            for (field in type.declaredFields) {
                if (field.type != String::class.java || java.lang.reflect.Modifier.isStatic(field.modifiers)) continue
                try {
                    field.isAccessible = true
                    if (BALANCE_CELL == field.get(data)) return true
                } catch (_: Throwable) {
                }
            }
            type = type.superclass
        }
        return false
    }

    /** 列出数据对象的字符串字段，用于锚点诊断。 */
    fun describeStrings(data: Any?): String {
        if (data == null) return "null"
        val text = StringBuilder()
        var type: Class<*>? = data.javaClass
        while (type != null && type != Any::class.java) {
            for (field in type.declaredFields) {
                if (field.type != String::class.java) continue
                try {
                    field.isAccessible = true
                    val value = field.get(data) ?: continue
                    if (text.isNotEmpty()) text.append(", ")
                    text.append(field.name).append('=').append(value)
                } catch (_: Throwable) {
                }
            }
            type = type.superclass
        }
        return if (text.isEmpty()) "（没有字符串字段）" else text.toString()
    }

    /** 从控件上下文找 Activity。 */
    fun activityOf(view: View): Activity? {
        return UiSupport.activityOf(view)
    }

    private fun parse(text: String?): BigDecimal? {
        if (text == null) return null
        val cleaned = text.trim().replace(",", "").replace("，", "")
        if (cleaned.isEmpty()) return null
        return try {
            BigDecimal(cleaned)
        } catch (_: NumberFormatException) {
            null
        }
    }
}

