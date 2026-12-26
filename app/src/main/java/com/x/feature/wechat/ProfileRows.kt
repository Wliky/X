package com.x.feature.wechat

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.x.adapt.wechat.ProfilePageTargets
import com.x.core.Reflect
import com.x.core.XLog
import com.x.diagnostics.XDiagnostics
import java.lang.reflect.Field
import java.lang.reflect.Method

/** 资料页偏好行：定位、插入、排列与渲染后的点击绑定。 */
object ProfileRows {

    private const val TAG = "X/ProfileRows"

    /** 原始 ID 行 key。 */
    const val PROFILE_ID_KEY = "x_profile_id"

    /** 实名校验行 key。 */
    const val REAL_NAME_TAIL_KEY = "x_real_name_tail"

    /** 群成员邀请人行 key。 */
    const val GROUP_INVITER_KEY = "x_group_member_inviter"

    /** 群成员发言历史行 key。 */
    const val GROUP_HISTORY_KEY = "x_group_member_history"

    /** 行数上限，防止宿主返回异常行数时死循环。 */
    private const val MAX_ROWS = 60

    /** 偏好类到 key / 标题字段的缓存，扫描几十行时不必反复找字段。 */
    private val keyFields = HashMap<Class<*>, Field>()

    private val titleFields = HashMap<Class<*>, Field>()

    private val summaryFields = HashMap<Class<*>, Field>()

    /** 行容器的顺序表字段，按类缓存。 */
    private val orderFields = HashMap<Class<*>, Field>()

    /** 宿主方法按类缓存，扫描行时不必反复遍历方法表。 */
    private val methodCache = HashMap<String, Method?>()

    /** 拿不到行顺序表只提示一次，避免每次插入都刷日志。 */
    @Volatile
    private var warnedNoOrder = false

    /** 页面重建后补插。 */
    private val RETRY_DELAYS = longArrayOf(0L, 400L, 1_200L)

    private val ORDER_KEYS = listOf(PROFILE_ID_KEY, REAL_NAME_TAIL_KEY, GROUP_INVITER_KEY, GROUP_HISTORY_KEY)
    private val CONTACT_ANCHORS = listOf("朋友资料", "朋友圈")

    /** 取页面行容器。 */
    fun screen(activity: Activity): Any? = invokeNoArg(activity, "getPreferenceScreen")

    /** 取 key 命中的行。 */
    fun find(screen: Any, key: String): Any? {
        val index = indexOfKey(screen, key)
        return if (index < 0) null else at(screen, index)
    }

    /** 行 key。 */
    fun keyOf(row: Any?): String {
        if (row == null) return ""
        val value = Reflect.read(row, fieldOf(keyFields, row.javaClass, ProfilePageTargets.KEY_FIELD))
        if (value is String) return value
        return invokeNoArg(row, "getKey") as? String ?: ""
    }

    /** 行标题。 */
    fun titleOf(row: Any?): String {
        if (row == null) return ""
        val value = Reflect.read(row, fieldOf(titleFields, row.javaClass, ProfilePageTargets.TITLE_FIELD))
        if (value is CharSequence) return value.toString()
        return (invokeNoArg(row, "getTitle") as? CharSequence)?.toString() ?: ""
    }

    /** 行右侧的值。 */
    fun summaryOf(row: Any?): String {
        if (row == null) return ""
        val value = Reflect.read(row, fieldOf(summaryFields, row.javaClass, ProfilePageTargets.SUMMARY_FIELD))
        if (value is CharSequence) return value.toString()
        return (invokeNoArg(row, "getSummary") as? CharSequence)?.toString() ?: ""
    }

    /** 行下标。 */
    fun indexOfKey(screen: Any, key: String): Int {
        val total = count(screen)
        for (index in 0 until total) {
            val row = at(screen, index) ?: continue
            if (key == keyOf(row)) return index
        }
        return -1
    }

    /** 标题命中的行下标。 */
    fun indexOfTitle(screen: Any, title: String): Int {
        val total = count(screen)
        for (index in 0 until total) {
            val row = at(screen, index) ?: continue
            if (title == titleOf(row)) return index
        }
        return -1
    }

    /** 当前行数。 */
    fun count(screen: Any): Int {
        val value = Reflect.intOf(Reflect.invoke(
                screen, methodOf(screen.javaClass, "getCount", 0)
        )) ?: 0
        return value.coerceIn(0, MAX_ROWS)
    }

    /** 全部行标题，诊断日志用。 */
    fun titles(screen: Any): String {
        val result = ArrayList<String>()
        val total = count(screen)
        for (index in 0 until total) {
            val row = at(screen, index) ?: break
            result.add(titleOf(row))
        }
        return result.joinToString(" | ")
    }

    /** 容器能力摘要，插入失败时写进诊断。 */
    fun describeContainer(screen: Any): String {
        val type = screen.javaClass
        return buildString {
            append(type.name)
            append(" 插入=").append(hasMethod(type, ProfilePageTargets.INSERT_METHOD, 2))
            append(" 删除=").append(hasMethod(type, ProfilePageTargets.REMOVE_METHOD, 1))
            append(" 重建=").append(hasMethod(type, ProfilePageTargets.REFRESH_METHOD, 0))
            append(" 顺序表=").append(fieldOf(orderFields, type, ProfilePageTargets.ORDER_FIELD) != null)
        }
    }

    /** 行插入流程失败：写日志，并让功能页显示失败原因。 */
    fun reportIssue(screen: Any?, preferences: SharedPreferences?, id: String, stage: String) {
        val problem = "资料页 $stage 失败：" +
                (screen?.let { describeContainer(it) } ?: "拿不到 PreferenceScreen")
        XLog.w(TAG, "$problem 现有行=${screen?.let { titles(it) }.orEmpty()}")
        XDiagnostics.recordFeatureIssue(preferences, id, problem, required = true)
    }

    /** 行已经就位，清掉此前记下的插入失败。 */
    fun clearIssue(preferences: SharedPreferences?, id: String) {
        XDiagnostics.clearFeatureIssue(preferences, id, "资料页 ")
    }

    private fun hasMethod(type: Class<*>, name: String, paramCount: Int): Boolean =
            methodOf(type, name, paramCount) != null

    /** 新建偏好行并写入 key、标题与右侧值。 */
    fun newRow(
            activity: Activity,
            preferenceClass: Class<*>,
            key: String,
            title: String,
            summary: String
    ): Any? {
        val row = try {
            preferenceClass.getDeclaredConstructor(Context::class.java).apply { isAccessible = true }
                    .newInstance(activity)
        } catch (_: Throwable) {
            try {
                preferenceClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            } catch (_: Throwable) {
                return null
            }
        }
        write(row, ProfilePageTargets.KEY_FIELD, ProfilePageTargets.KEY_SETTERS, key)
        write(row, ProfilePageTargets.TITLE_FIELD, ProfilePageTargets.TITLE_SETTERS, title)
        write(row, ProfilePageTargets.SUMMARY_FIELD, ProfilePageTargets.SUMMARY_SETTERS, summary)
        return row
    }

    /** 只写行右侧值字段，不碰已渲染的视图。 */
    private fun setSummary(row: Any?, summary: String): Boolean {
        if (row == null) return false
        return write(row, ProfilePageTargets.SUMMARY_FIELD, ProfilePageTargets.SUMMARY_SETTERS, summary)
    }

    /**
     * 改右侧值并同步已渲染的文本。
     *
     * <p>偏好层不会因为字段改动自己重绑视图，这里直接改值字段再替换对应 TextView 的文字。</p>
     */
    fun updateSummary(activity: Activity, row: Any?, oldSummary: String, newSummary: String) {
        setSummary(row, newSummary)
        if (oldSummary.isEmpty() || oldSummary == newSummary) return
        val decor = activity.window?.decorView ?: return
        val matches = ArrayList<TextView>()
        collectTextViews(decor, oldSummary, matches, 0)
        for (textView in matches) textView.text = newSummary
    }

    /** 插到指定下标，-1 追加到末尾。 */
    fun insertAt(screen: Any, row: Any, index: Int): Boolean {
        val method = Reflect.matchingMethods(screen.javaClass) {
            it.name == ProfilePageTargets.INSERT_METHOD &&
                    it.parameterTypes.size == 2 &&
                    it.parameterTypes[0].isAssignableFrom(row.javaClass) &&
                    it.parameterTypes[1] == java.lang.Integer.TYPE
        }.firstOrNull() ?: return false
        val target = if (index < 0) -1 else index.coerceIn(0, count(screen))
        if (!callInsert(screen, method, row, target)) return false
        refresh(screen)
        return true
    }

    /** 插到 afterKeys 命中的行之后，没有命中就按锚点标题，最后追加到末尾。 */
    fun insertAfter(screen: Any, row: Any, afterKeys: List<String>, anchorTitles: List<String>): Boolean {
        val inserted = insertAt(screen, row, indexAfter(screen, afterKeys, anchorTitles))
        if (inserted) order(screen)
        return inserted
    }

    /** 联系人资料行优先紧邻已显示的模块行。 */
    fun insertContact(screen: Any, row: Any): Boolean {
        val rank = ORDER_KEYS.indexOf(keyOf(row))
        if (rank < 0) return false
        val before = ORDER_KEYS.drop(rank + 1).firstNotNullOfOrNull { key ->
            indexOfKey(screen, key).takeIf { it >= 0 }
        }
        val index = before ?: indexAfter(screen, ORDER_KEYS.take(rank).asReversed(), CONTACT_ANCHORS)
        return insertAt(screen, row, index) && order(screen)
    }

    /** 从最早的模块行开始按原始 ID、实名校验、邀请人、发言历史连续补位。 */
    fun order(screen: Any): Boolean {
        val keys = orderKeys(screen)
        if (keys != null) {
            val present = ORDER_KEYS.filter { keys.contains(it) }
            if (present.size <= 1) return true
            val anchor = present.minOf { keys.indexOf(it) }
            val rest = keys.filterNot { it in ORDER_KEYS }.toMutableList()
            rest.addAll(anchor.coerceIn(0, rest.size), present)
            if (rest == keys) return true
            try {
                keys.clear()
                keys.addAll(rest)
            } catch (_: Throwable) {
                return false
            }
            refresh(screen)
            if (ordered(screen)) return true
            XLog.w(TAG, "重排后顺序仍不对：${titles(screen)}")
            return false
        }
        if (!warnedNoOrder) {
            warnedNoOrder = true
            XLog.w(TAG, "拿不到资料页行顺序表：${screen.javaClass.name}")
        }
        var cursor = (0 until count(screen)).firstOrNull { keyOf(at(screen, it)) in ORDER_KEYS } ?: return true
        for (key in ORDER_KEYS) {
            val index = indexOfKey(screen, key)
            if (index < 0) continue
            if (index == cursor) {
                cursor++
                continue
            }
            val row = at(screen, index) ?: continue
            if (!remove(screen, row)) continue
            if (insertAt(screen, row, cursor)) cursor++
        }
        return ordered(screen)
    }

    /** 现存模块行是否按顺序紧挨排列。 */
    fun ordered(screen: Any): Boolean {
        var previous = -1
        val keys = orderKeys(screen)
        for (key in ORDER_KEYS) {
            val index = if (keys != null) keys.indexOf(key) else indexOfKey(screen, key)
            if (index < 0) continue
            if (previous >= 0 && index != previous + 1) return false
            previous = index
        }
        return true
    }

    /** 从列表里摘掉一行。 */
    fun remove(screen: Any, row: Any): Boolean {
        val method = Reflect.matchingMethods(screen.javaClass) {
            it.name == ProfilePageTargets.REMOVE_METHOD &&
                    it.parameterTypes.size == 1 &&
                    it.parameterTypes[0].isAssignableFrom(row.javaClass) &&
                    Reflect.isBoolean(it)
        }.firstOrNull() ?: return false
        return Reflect.invoke(screen, method, row) == true
    }

    /** 移除一个资料行并重绘页面。 */
    fun removeContact(screen: Any, key: String): Boolean {
        val row = find(screen, key) ?: return true
        if (!remove(screen, row)) return false
        refresh(screen)
        return order(screen)
    }

    /** 计算插入位置。 */
    fun indexAfter(screen: Any, afterKeys: List<String>, anchorTitles: List<String>): Int {
        for (key in afterKeys) {
            val index = indexOfKey(screen, key)
            if (index >= 0) return index + 1
        }
        for (title in anchorTitles) {
            val index = indexOfTitle(screen, title)
            if (index >= 0) return index + 1
        }
        return count(screen)
    }

    /** 资料页会重建列表，主线程分几次补插。 */
    fun postInsert(activity: Activity, block: () -> Unit) {
        val task = Runnable {
            try {
                block()
            } catch (_: Throwable) {
            }
        }
        val handler = Handler(Looper.getMainLooper())
        for (delay in RETRY_DELAYS) {
            if (delay == 0L) activity.window?.decorView?.post(task)
            if (delay > 0L) handler.postDelayed(task, delay)
        }
    }

    /** 给渲染出来的行绑点击，偏好点击链路失效时兜底。 */
    fun bind(activity: Activity, title: String, listener: View.OnClickListener) {
        val decor = activity.window?.decorView ?: return
        val matches = ArrayList<TextView>()
        collectTextViews(decor, title, matches, 0)
        for (textView in matches) {
            textView.setOnClickListener(listener)
            var parent: View? = textView
            var depth = 0
            while (depth < 4 && parent != null) {
                parent.setOnClickListener(listener)
                parent = parent.parent as? View
                depth++
            }
        }
    }

    /** 按类缓存字段查找，扫描行时不再重复走类层级。 */
    private fun fieldOf(cache: HashMap<Class<*>, Field>, type: Class<*>, name: String): Field? {
        cache[type]?.let { return it }
        val found = Reflect.field(type, name) ?: return null
        cache[type] = found
        return found
    }

    /** 按类缓存宿主方法。 */
    private fun methodOf(type: Class<*>, name: String, paramCount: Int): Method? {
        val cacheKey = type.name + "#" + name + "/" + paramCount
        if (methodCache.containsKey(cacheKey)) return methodCache[cacheKey]
        val found = Reflect.methodByCount(type, name, paramCount)
        methodCache[cacheKey] = found
        return found
    }

    /** 取行容器的顺序表。 */
    private fun orderKeys(screen: Any): MutableList<String>? {
        val field = fieldOf(orderFields, screen.javaClass, ProfilePageTargets.ORDER_FIELD) ?: return null
        @Suppress("UNCHECKED_CAST")
        return Reflect.read(screen, field) as? MutableList<String>
    }

    private fun at(screen: Any, index: Int): Any? =
            Reflect.invoke(screen, methodOf(screen.javaClass, "getItem", 1), index)

    /** 按顺序表重建行并刷新界面。 */
    private fun refresh(screen: Any) {
        val rebuild = methodOf(screen.javaClass, ProfilePageTargets.REFRESH_METHOD, 0)
        if (rebuild != null && callVoid(screen, rebuild)) return
        val notify = methodOf(screen.javaClass, "notifyDataSetChanged", 0)
        if (notify != null) callVoid(screen, notify)
    }

    private fun write(row: Any, field: String, setters: List<String>, value: String): Boolean {
        if (Reflect.write(row, Reflect.field(row.javaClass, field), value)) return true
        for (name in setters) {
            if (callIfPresent(row, name, CharSequence::class.java, value)) return true
        }
        return false
    }

    private fun callInsert(target: Any, method: Method, vararg args: Any?): Boolean = try {
        method.isAccessible = true
        method.invoke(target, *args)
        true
    } catch (_: Throwable) {
        false
    }

    private fun callVoid(target: Any, method: Method): Boolean = try {
        method.isAccessible = true
        method.invoke(target)
        true
    } catch (_: Throwable) {
        false
    }

    private fun callIfPresent(target: Any, name: String, type: Class<*>, value: Any?): Boolean {
        val method = Reflect.allMethods(target.javaClass).firstOrNull {
            it.name == name && it.parameterTypes.size == 1 && it.parameterTypes[0] == type
        } ?: return false
        return try {
            method.isAccessible = true
            method.invoke(target, value)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun collectTextViews(view: View?, title: String, out: MutableList<TextView>, depth: Int) {
        if (view == null || depth > 24) return
        if (view is TextView && title == view.text?.toString()) out.add(view)
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                collectTextViews(view.getChildAt(index), title, out, depth + 1)
            }
        }
    }

    private fun invokeNoArg(target: Any, name: String): Any? =
            Reflect.invoke(target, Reflect.methodByCount(target.javaClass, name, 0))
}
