package com.x.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.view.View
import com.x.core.XLog
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.x.config.XSettings
import com.x.feature.wechat.SnsFakeGeneration
import com.x.feature.wechat.SnsFakePersonas
import com.x.ui.components.XArrowRow
import com.x.ui.components.XChip
import androidx.compose.runtime.key
import com.x.ui.components.XDialogActions
import com.x.ui.components.XDialogForm
import com.x.ui.components.XDialogHint
import com.x.ui.components.XDialogSingleAction
import com.x.ui.components.XDialogSummary
import com.x.ui.components.XFieldLabel
import com.x.ui.components.XLabeledInput
import com.x.ui.components.XTabs
import android.os.Handler
import android.os.Looper
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.window.WindowDialog

object SnsFakeOverlay {

    private class Session(val mount: OverlayMount) {
        var visible by mutableStateOf(true)
        var fallback: Runnable? = null
        val lifecycle = SnsOverlayLifecycle(
                scheduleFinish = { complete ->
                    fallback = Runnable { safely(mount.activity, complete) }
                    main.postDelayed(requireNotNull(fallback), 1_500L)
                },
                release = { release(this) }
        )
        val attachListener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) = Unit
            override fun onViewDetachedFromWindow(view: View) {
                requestClose(this@Session)
                finish(this@Session)
            }
        }
    }

    fun interface CommentCallback {
        fun onConfirm(names: String, contents: String, selected: Set<String>): Boolean
    }

    fun interface LikeCallback {
        fun onGenerate(count: Int, selected: Set<String>)
    }

    fun interface ClearCallback {
        fun onClear()
    }

    /** 转发弹窗展示的朋友圈原文、媒体统计与说明。 */
    data class ForwardContent(
            val subtitle: String,
            val stats: String = "",
            val text: String = "",
            val supported: Boolean = true,
            val hasText: Boolean = false,
            val hasMedia: Boolean = false,
            val card: Boolean = false
    )

    /** 转发弹窗选择的内容范围。 */
    enum class ForwardScope { TEXT, MEDIA, BOTH }

    /** 转发弹窗选择的去向。 */
    enum class ForwardTarget { MOMENTS, CHAT }

    private val main = Handler(Looper.getMainLooper())

    @SuppressLint("StaticFieldLeak")
    @Volatile
    private var current: Session? = null

    internal fun isShowing(): Boolean = current != null

    @JvmStatic
    fun showComment(
        activity: Activity,
        existing: String,
        clearable: Boolean,
        friends: Array<Array<String>>,
        selected: Set<String>,
        onSelectionChanged: (Set<String>) -> Boolean,
        onConfirm: CommentCallback,
        onClear: ClearCallback
    ) {
        open(activity) { session, close, active ->
            CommentContent(
                show = session.visible,
                existing = existing,
                clearable = clearable,
                choices = remember(friends) { snsFriendChoices(friends) },
                initialSelected = selected,
                onSelectionChanged = { active() && onSelectionChanged(it) },
                onConfirm = CommentCallback { names, contents, chosen -> active() && onConfirm.onConfirm(names, contents, chosen) },
                onClear = ClearCallback { if (active()) onClear.onClear() },
                onClose = close,
                onDismissFinished = { finish(session) }
            )
        }
    }

    @JvmStatic
    fun showLike(
        activity: Activity,
        existing: String,
        clearable: Boolean,
        initialCount: Int,
        friends: Array<Array<String>>,
        selected: Set<String>,
        onSelectionChanged: (Set<String>) -> Boolean,
        onGenerate: LikeCallback,
        onClear: ClearCallback
    ) {
        open(activity) { session, close, active ->
            LikeContent(
                show = session.visible,
                existing = existing,
                clearable = clearable,
                initialCount = initialCount,
                choices = remember(friends) { snsFriendChoices(friends) },
                initialSelected = selected,
                onSelectionChanged = { active() && onSelectionChanged(it) },
                onGenerate = LikeCallback { count, chosen -> if (active()) onGenerate.onGenerate(count, chosen) },
                onClear = ClearCallback { if (active()) onClear.onClear() },
                onClose = close,
                onDismissFinished = { finish(session) }
            )
        }
    }

    @JvmStatic
    fun showForward(
        activity: Activity,
        content: ForwardContent,
        onForward: (ForwardScope, ForwardTarget) -> Unit
    ) {
        open(activity) { session, close, active ->
            ForwardDialog(
                show = session.visible,
                content = content,
                onForward = { scope, target ->
                    if (active()) requestClose(session) {
                        if (!activity.isFinishing && !activity.isDestroyed) onForward(scope, target)
                    }
                },
                onClose = close,
                onDismissFinished = { finish(session) }
            )
        }
    }

    /** 立即关闭当前弹窗，用于功能开关关闭时中止交互。 */
    fun dismiss() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { dismiss() }
            return
        }
        val session = current ?: return
        requestClose(session)
        finish(session)
    }

    private fun open(activity: Activity, content: @Composable (Session, close: () -> Unit, active: () -> Boolean) -> Unit) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { open(activity, content) }
            return
        }
        if (activity.isFinishing || activity.isDestroyed) return
        current?.let { previous -> requestClose(previous) { open(activity, content) }; return }
        val mount = OverlayMount.create(activity) ?: return
        val session = Session(mount)
        current = session
        try {
            mount.container.addOnAttachStateChangeListener(session.attachListener)
            mount.attach()
            mount.setThemedContent(activity) {
                content(session, { requestClose(session) }) { current === session && session.visible }
            }
        } catch (error: Throwable) {
            requestClose(session)
            finish(session)
            reportFailure(activity, error)
        }
    }

    private fun requestClose(session: Session, after: (() -> Unit)? = null) {
        if (current !== session) return
        session.visible = false
        session.lifecycle.close(after)
    }

    private fun finish(session: Session) {
        main.post { safely(session.mount.activity) { session.lifecycle.finish() } }
    }

    private fun release(session: Session) {
        session.fallback?.let(main::removeCallbacks)
        session.fallback = null
        session.mount.container.removeOnAttachStateChangeListener(session.attachListener)
        if (current === session) current = null
        safely(session.mount.activity) { session.mount.detach() }
        main.post { com.x.diagnostics.AdaptationCheck.retryPending() }
    }

    private fun safely(activity: Activity, action: () -> Unit) {
        try { action() } catch (error: Throwable) { reportFailure(activity, error) }
    }

    private fun reportFailure(activity: Activity, error: Throwable) {
        XLog.e("X/SnsFake", "朋友圈弹窗操作失败", error)
        if (!activity.isFinishing && !activity.isDestroyed) {
            try { com.x.core.XToast.show(activity, "朋友圈弹窗操作失败，请查看日志") } catch (_: Throwable) { }
        }
    }

    @Composable
    private fun CommentContent(
        show: Boolean,
        existing: String,
        clearable: Boolean,
        choices: List<XChoiceOverlay.Choice>,
        initialSelected: Set<String>,
        onSelectionChanged: (Set<String>) -> Boolean,
        onConfirm: CommentCallback,
        onClear: ClearCallback,
        onClose: () -> Unit,
        onDismissFinished: () -> Unit
    ) {
        var names by remember { mutableStateOf("") }
        var contents by remember { mutableStateOf("") }
        val validatedSelected = remember { snsFriendSelection(choices, initialSelected) }
        var selected by remember { mutableStateOf(validatedSelected) }
        var friendMode by remember { mutableStateOf(initialSelected.isNotEmpty()) }
        var picking by remember { mutableStateOf(false) }
        var pickerSession by remember { mutableIntStateOf(0) }
        var warning by remember { mutableStateOf("") }
        var confirmingClear by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            if (validatedSelected != initialSelected && !onSelectionChanged(validatedSelected)) {
                warning = "选择保存失败，请重试"
            }
        }

        WindowDialog(show = show,
                title = when { picking -> "选择评论好友"; confirmingClear -> "清空本条伪评论"; else -> "伪评论" },
                onDismissRequest = {
                    when { picking -> picking = false; confirmingClear -> confirmingClear = false; else -> onClose() }
                }, onDismissFinished = onDismissFinished) {
            when {
                picking -> key(pickerSession) {
                    XSelectionContent(choices, selected, multiple = true, limit = SnsFakeGeneration.MAX_PER_SUBMIT,
                            friendsOnly = true,
                            onSelect = {
                                if (onSelectionChanged(it)) { selected = it; warning = "" }
                                else warning = "选择保存失败，请重试"
                            }, onDismiss = { picking = false })
                }
                confirmingClear -> ClearForm("伪评论", onClose = { confirmingClear = false }) { onClear.onClear(); onClose() }
                else -> XDialogForm(
                    contentSpacing = 12.dp,
                    actions = {
                        XDialogActions(
                            primaryText = "添加",
                            onPrimary = {
                                if (friendMode && selected.isEmpty()) warning = "请先选择好友"
                                else if (contents.isBlank()) warning = "请填写评论内容"
                                else if (onConfirm.onConfirm(if (friendMode) "" else names, contents,
                                                if (friendMode) selected else emptySet())) onClose()
                                else warning = "请确认评论行数与所选好友匹配，且好友仍可用"
                            },
                            onClose = onClose,
                            secondaryText = if (clearable) "清空本条" else null,
                            onSecondary = { confirmingClear = true }
                        )
                    }
                ) {
                    XDialogSummary(existing)
                    XTabs(listOf("随机生成", "选择好友"), if (friendMode) 1 else 0,
                            onSelected = { friendMode = it == 1; warning = "" }, horizontalPadding = 0.dp)
                    if (friendMode) {
                        XArrowRow("选择好友", value = "已选 ${selected.size} 人",
                                onClick = { pickerSession++; picking = true })
                        XDialogHint("每行一条评论；只填一条时应用到全部已选好友。")
                        if (selected.isNotEmpty()) {
                            XDialogHint("多行评论依次对应：\n" + snsCommentOrder(choices, selected)
                                    .mapIndexed { index, choice -> "${index + 1}. ${choice.title}（${choice.id}）" }
                                    .joinToString("\n"))
                        }
                    } else {
                        XLabeledInput(
                            label = "评论人昵称", value = names, onValueChange = { names = it },
                            placeholder = "每行一个，留空就随机", minLines = 2
                        )
                    }
                    XLabeledInput(
                        label = "评论内容", value = contents, onValueChange = { contents = it },
                        placeholder = if (friendMode) "一条共用，或按所选好友顺序逐行填写" else "每行一条，与上面昵称逐行对应",
                        minLines = 3
                    )
                    XDialogHint(if (friendMode) "仅本机显示，不会发送评论。" else "好友不足时自动用虚构用户补足，仅本机显示。")
                    if (warning.isNotEmpty()) XDialogHint(warning)
                }
            }
        }
    }

    @Composable
    private fun LikeContent(
        show: Boolean,
        existing: String,
        clearable: Boolean,
        initialCount: Int,
        choices: List<XChoiceOverlay.Choice>,
        initialSelected: Set<String>,
        onSelectionChanged: (Set<String>) -> Boolean,
        onGenerate: LikeCallback,
        onClear: ClearCallback,
        onClose: () -> Unit,
        onDismissFinished: () -> Unit
    ) {
        val options = XSettings.SNS_FAKE_LIKE_COUNTS
        var count by remember { mutableIntStateOf(initialCount.takeIf { it in options } ?: options.first()) }
        val validatedSelected = remember { snsFriendSelection(choices, initialSelected) }
        var selected by remember { mutableStateOf(validatedSelected) }
        var friendMode by remember { mutableStateOf(initialSelected.isNotEmpty()) }
        var picking by remember { mutableStateOf(false) }
        var pickerSession by remember { mutableIntStateOf(0) }
        var warning by remember { mutableStateOf("") }
        var confirmingClear by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            if (validatedSelected != initialSelected && !onSelectionChanged(validatedSelected)) {
                warning = "选择保存失败，请重试"
            }
        }

        WindowDialog(show = show,
                title = when { picking -> "选择点赞好友"; confirmingClear -> "清空本条伪点赞"; else -> "伪集赞" },
                onDismissRequest = {
                    when { picking -> picking = false; confirmingClear -> confirmingClear = false; else -> onClose() }
                }, onDismissFinished = onDismissFinished) {
            when {
                picking -> key(pickerSession) {
                    XSelectionContent(choices, selected, multiple = true, limit = SnsFakeGeneration.MAX_PER_SUBMIT,
                            friendsOnly = true,
                            onSelect = {
                                if (onSelectionChanged(it)) { selected = it; warning = "" }
                                else warning = "选择保存失败，请重试"
                            }, onDismiss = { picking = false })
                }
                confirmingClear -> ClearForm("伪点赞", onClose = { confirmingClear = false }) { onClear.onClear(); onClose() }
                else -> XDialogForm(
                    contentSpacing = 12.dp,
                    actions = {
                        XDialogActions(
                            primaryText = if (friendMode) "添加已选好友" else "随机生成",
                            onPrimary = {
                                if (friendMode && selected.isEmpty()) warning = "请先选择好友"
                                else {
                                    onGenerate.onGenerate(count, if (friendMode) selected else emptySet())
                                    onClose()
                                }
                            },
                            onClose = onClose,
                            secondaryText = if (clearable) "清空本条" else null,
                            onSecondary = { confirmingClear = true }
                        )
                    }
                ) {
                    XDialogSummary(existing)
                    XTabs(listOf("随机生成", "选择好友"), if (friendMode) 1 else 0,
                            onSelected = { friendMode = it == 1; warning = "" }, horizontalPadding = 0.dp)
                    if (friendMode) {
                        XArrowRow("选择好友", value = "已选 ${selected.size} 人",
                                onClick = { pickerSession++; picking = true })
                    } else {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            XFieldLabel("点赞人数")
                            FlowRow(
                                modifier = Modifier.fillMaxWidth().selectableGroup(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                options.forEach { option ->
                                    XChip(onClick = { count = option }, selected = option == count) {
                                        Text(text = "$option 人", style = MiuixTheme.textStyles.footnote1)
                                    }
                                }
                            }
                        }
                    }
                    XDialogHint(if (friendMode) "仅本机显示，不会发送点赞。" else "好友不足时自动用虚构用户补足，仅本机显示。")
                    if (warning.isNotEmpty()) XDialogHint(warning)
                }
            }
        }
    }

    @Composable
    private fun ForwardDialog(
        show: Boolean,
        content: ForwardContent,
        onForward: (ForwardScope, ForwardTarget) -> Unit,
        onClose: () -> Unit,
        onDismissFinished: () -> Unit
    ) {
        val scopes = remember(content.hasText, content.hasMedia) {
            buildList {
                if (content.hasText && content.hasMedia) add(ForwardScope.BOTH)
                if (content.hasText) add(ForwardScope.TEXT)
                if (content.hasMedia) add(ForwardScope.MEDIA)
            }
        }
        var scope by remember(scopes) { mutableStateOf(scopes.firstOrNull()) }
        var target by remember { mutableStateOf(ForwardTarget.CHAT) }
        val canForward = content.supported && (content.card || scope in scopes)
        WindowDialog(
            show = show,
            title = "转发朋友圈",
            onDismissRequest = onClose,
            onDismissFinished = onDismissFinished
        ) {
            XDialogForm(
                contentSpacing = 12.dp,
                actions = {
                    if (canForward) {
                        XDialogActions(
                            primaryText = "继续",
                            onPrimary = {
                                if (content.card) onForward(scope ?: ForwardScope.TEXT, target)
                                else scope?.let { onForward(it, target) }
                            },
                            onClose = onClose
                        )
                    } else {
                        XDialogSingleAction(text = "关闭", onClick = onClose)
                    }
                }
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    XDialogHint(text = content.subtitle, modifier = Modifier.fillMaxWidth())
                    if (content.stats.isNotBlank()) {
                        XDialogHint(text = content.stats, modifier = Modifier.fillMaxWidth())
                    }
                }
                if (content.text.isNotBlank()) {
                    Text(
                        text = content.text,
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurface,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                if (canForward) {
                    if (scopes.isNotEmpty()) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            XFieldLabel("转发内容")
                            if (scopes.size > 1) {
                                XTabs(
                                    tabs = listOf("图文", "仅文案", "仅媒体"),
                                    selected = scopes.indexOf(scope),
                                    onSelected = { scope = scopes[it] },
                                    horizontalPadding = 0.dp
                                )
                            } else {
                                XDialogHint(
                                    text = when (scope) {
                                        ForwardScope.TEXT -> "仅文案"
                                        ForwardScope.MEDIA -> "仅媒体"
                                        else -> "图文"
                                    },
                                    modifier = Modifier.padding(start = 4.dp)
                                )
                            }
                        }
                    }
                    Column(modifier = Modifier.fillMaxWidth()) {
                        XFieldLabel("转发去向")
                        XTabs(
                            tabs = listOf("好友", "朋友圈"),
                            selected = if (target == ForwardTarget.CHAT) 0 else 1,
                            onSelected = { target = if (it == 0) ForwardTarget.CHAT else ForwardTarget.MOMENTS },
                            horizontalPadding = 0.dp
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun ClearForm(label: String, onClose: () -> Unit, onConfirm: () -> Unit) {
        XDialogForm(actions = {
            XDialogActions("清空", onConfirm, onClose = onClose, closeText = "返回")
        }) {
            XDialogHint("只清空这条动态的$label，不影响真实互动或其他动态。")
        }
    }
}

internal fun snsFriendChoices(friends: Array<Array<String>>): List<XChoiceOverlay.Choice> =
        friends.mapNotNull { row ->
            val id = row.firstOrNull()?.trim().orEmpty()
            if (id.isEmpty() || id.endsWith("@chatroom") || SnsFakePersonas.isFake(id)) null
            else XChoiceOverlay.Choice(id, row.getOrNull(1)?.trim()?.ifEmpty { id } ?: id, id, "好友")
        }.distinctBy { it.id }

internal fun snsFriendSelection(choices: List<XChoiceOverlay.Choice>, selected: Set<String>): Set<String> {
    val valid = selectionChoices(choices, selected, multiple = true, friendsOnly = true).mapTo(HashSet()) { it.id }
    return selected.filter { it in valid }.take(SnsFakeGeneration.MAX_PER_SUBMIT).toSet()
}

internal fun snsCommentOrder(choices: List<XChoiceOverlay.Choice>, selected: Set<String>): List<XChoiceOverlay.Choice> =
        choices.filter { it.id in selected }
