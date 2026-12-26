package com.x.feature.wechat

import android.app.Activity
import android.content.Intent
import android.content.SharedPreferences
import com.x.config.ConfigSource
import com.x.config.XConfig
import com.x.core.XLog
import com.x.diagnostics.FeatureCapability
import com.x.diagnostics.XDiagnostics
import com.x.feature.Feature
import com.x.feature.FeatureContext
import com.x.feature.FeatureRegistry
import com.x.feature.FeatureSpec
import io.github.libxposed.api.XposedInterface

private const val TAG = "X/GroupHistory"
private const val ROW_KEY = ProfileRows.GROUP_HISTORY_KEY
private const val ROW_TITLE = "发言历史"
private const val ROW_VALUE = "点击查看"
private const val RECORD_TITLE = "群成员发言历史"
private const val EXTRA_ROOM = "RoomInfo_Id"
private const val EXTRA_MEMBER = "room_member"
private const val EXTRA_TITLE = "title"

/** 从群成员资料页打开微信自带的成员聊天记录。 */
class GroupMemberHistoryFeature : Feature {

    /** 功能元数据。 */
    override val spec: FeatureSpec = FeatureRegistry.find("group_member_history")!!

    private var config: ConfigSource? = null
    private var diagnostics: SharedPreferences? = null
    private var recordPage: Class<*>? = null

    /** 安装资料页钩子。 */
    override fun install(context: FeatureContext) {
        config = context.config
        diagnostics = context.diagnostics
        val initView = context.target("profile_contact_init")
        val click = context.target("profile_contact_click")
        val preferenceClass = click?.parameterTypes?.getOrNull(1)
        val page = context.targetClass("group_member_record_page")
        if (initView == null || click == null || preferenceClass == null || page == null) {
            XLog.w(TAG, "群成员历史入口未命中，功能不可用")
            FeatureCapability.runtimeFailure(spec.id, "群成员历史入口未命中", required = true)
            return
        }
        recordPage = page
        FeatureCapability.clearRuntime(spec.id, "群成员历史入口")
        context.hooks.hook(
                initView,
                XposedInterface.Hooker { chain ->
                    val result = chain.proceed()
                    if (enabled()) {
                        try {
                            (chain.getThisObject() as? Activity)?.let { inject(it, preferenceClass) }
                        } catch (t: Throwable) {
                            XLog.w(TAG, "群成员历史入口插入失败：${t.message}")
                            FeatureCapability.runtimeFailure(spec.id, "群成员历史入口插入失败")
                        }
                    }
                    result
                },
                "x.group_member_history.init"
        )
        context.hooks.hook(
                click,
                XposedInterface.Hooker { chain ->
                    val args = chain.getArgs()
                    if (args.size > 1 && ROW_KEY == ProfileRows.keyOf(args[1])) {
                        open(chain.getThisObject() as? Activity)
                        true
                    } else {
                        chain.proceed()
                    }
                },
                "x.group_member_history.click"
        )
        XLog.d(TAG, "群成员发言历史已接管")
    }

    private fun enabled(): Boolean {
        val current = config ?: return false
        return FeatureSwitch.on(
                current,
                XConfig.KEY_GROUP_MEMBER_HISTORY,
                XConfig.DEFAULT_GROUP_MEMBER_HISTORY
        )
    }

    private fun inject(activity: Activity, preferenceClass: Class<*>) {
        if (!ProfilePageLogic.isGroupMember(ProfilePageLogic.of(activity.intent))) return
        ProfileRows.postInsert(activity) { addRow(activity, preferenceClass) }
    }

    private fun addRow(activity: Activity, preferenceClass: Class<*>) {
        val extras = ProfilePageLogic.of(activity.intent)
        if (!ProfilePageLogic.isGroupMember(extras)) return
        val screen = ProfileRows.screen(activity)
        if (screen == null) {
            ProfileRows.reportIssue(null, diagnostics, spec.id, "取页面")
            return
        }
        if (ProfileRows.find(screen, ROW_KEY) != null) {
            FeatureCapability.clearRuntime(spec.id, "群成员历史入口插入失败")
            ProfileRows.clearIssue(diagnostics, spec.id)
            ProfileRows.order(screen)
            ProfileRows.bind(activity, ROW_TITLE) { open(activity) }
            return
        }
        val row = ProfileRows.newRow(activity, preferenceClass, ROW_KEY, ROW_TITLE, ROW_VALUE)
        if (row == null) {
            ProfileRows.reportIssue(screen, diagnostics, spec.id, "造行")
            return
        }
        if (!ProfileRows.insertContact(screen, row)) {
            ProfileRows.reportIssue(screen, diagnostics, spec.id, "插入")
            return
        }
        FeatureCapability.clearRuntime(spec.id, "群成员历史入口插入失败")
        ProfileRows.clearIssue(diagnostics, spec.id)
        XLog.i(
                TAG,
                "已插入发言历史行: room=${ProfilePageLogic.room(extras)} " +
                        "member=${ProfilePageLogic.member(extras)}"
        )
        ProfileRows.bind(activity, ROW_TITLE) { open(activity) }
    }

    private fun open(activity: Activity?) {
        if (activity == null) return
        val extras = ProfilePageLogic.of(activity.intent)
        val room = ProfilePageLogic.room(extras)
        val member = ProfilePageLogic.member(extras)
        if (room.isEmpty() || member.isEmpty()) {
            XLog.w(TAG, "缺少群 ID 或成员 ID，跳过打开")
            return
        }
        val page = recordPage
        if (page == null) {
            UiSupport.toast(activity, "当前微信版本不支持该页面")
            return
        }
        val intent = Intent().setClass(activity, page)
        intent.putExtra(EXTRA_ROOM, room)
        intent.putExtra(EXTRA_MEMBER, member)
        intent.putExtra(EXTRA_TITLE, RECORD_TITLE)
        try {
            activity.startActivity(intent)
        } catch (t: Throwable) {
            XLog.w(TAG, "打开群成员聊天记录失败：${t.message}")
            return
        }
        XDiagnostics.hit(diagnostics, spec.id)
        XLog.i(TAG, "打开群成员聊天记录：群=$room 成员=$member")
    }
}
