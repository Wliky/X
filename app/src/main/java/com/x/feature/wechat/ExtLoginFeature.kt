package com.x.feature.wechat

import android.app.Activity
import android.app.Dialog
import android.content.SharedPreferences
import android.widget.CheckBox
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
import java.lang.reflect.Field
import java.lang.reflect.Method

private const val TAG = "X/ExtLogin"
private const val ACTIVITY = "com.tencent.mm.plugin.webwx.ui.ExtDeviceWXLoginUI"
private const val AUTO_DELAY_MS = 600L

/** 登录动作方法名候选。 */
private val LOGIN_ACTIONS = arrayOf("G7", "v7")

/** 自动登录确认：确认页按设置勾选并点登录。 */
class ExtLoginFeature : Feature {

    /** 功能元数据。 */
    override val spec: FeatureSpec = FeatureRegistry.find("ext_device_login")!!

    /** 安装登录确认页接管钩子。 */
    override fun install(context: FeatureContext) {
        val page = try {
            Class.forName(ACTIVITY, false, context.loader)
        } catch (t: Throwable) {
            XLog.w(TAG, "登录确认页未找到：${t.message}")
            FeatureCapability.runtimeFailure(spec.id, "登录确认页未找到", required = true)
            return
        }
        val initView = LoginReflection.method(page, "initView")
        if (initView == null) {
            XLog.w(TAG, "登录确认页没有 initView，无法接管")
            FeatureCapability.runtimeFailure(spec.id, "登录确认页没有 initView", required = true)
            return
        }
        val config = context.config
        val diagnostics = context.diagnostics
        val id = spec.id
        val handle = context.hooks.hook(
                initView,
                XposedInterface.Hooker { chain ->
                    val result = chain.proceed()
                    scheduleAutoLogin(chain.getThisObject(), config, diagnostics, id)
                    result
                },
                "x.ext_device_login.init"
        )
        if (handle != null) FeatureCapability.clearRuntime(spec.id, "登录确认页")
        else FeatureCapability.runtimeFailure(spec.id, "登录确认页钩子安装失败", required = true)
        XLog.i(
                TAG,
                if (handle != null) "登录确认页已接管: $ACTIVITY"
                else "登录确认页钩子安装失败"
        )
    }
}

private fun scheduleAutoLogin(
        target: Any?,
        config: ConfigSource,
        diagnostics: SharedPreferences?,
        id: String
) {
    if (target !is Activity) return
    val sync = LoginReflection.checkBox(target, ExtLoginSelection.SYNC_FIELD)
    val auto = LoginReflection.checkBox(target, ExtLoginSelection.AUTO_FIELD)
    if (sync == null && auto == null) {
        XLog.w(TAG, "登录确认页找不到复选框 A/C，跳过自动确认")
        FeatureCapability.runtimeFailure(id, "登录确认页缺少复选框")
        return
    }
    FeatureCapability.clearRuntime(id, "登录确认页缺少复选框")
    val decor = target.window?.decorView ?: return
    decor.postDelayed(Runnable {
        if (!target.isFinishing) {
            try {
                val enabled =
                        FeatureSwitch.on(config, XConfig.KEY_EXT_LOGIN, XConfig.DEFAULT_EXT_LOGIN)
                if (!enabled) {
                    disableAutoLogin(auto)
                } else {
                    applyAutoLogin(target, sync, auto, config, diagnostics, id)
                }
            } catch (t: Throwable) {
                XLog.w(TAG, "自动确认失败：${t.message}")
            }
        }
    }, AUTO_DELAY_MS)
}

private fun disableAutoLogin(auto: CheckBox?) {
    if (auto != null && auto.isChecked) {
        auto.isChecked = false
        XLog.i(TAG, "总开关已关闭，取消自动登录该设备")
    }
}

private fun applyAutoLogin(
        target: Any,
        sync: CheckBox?,
        auto: CheckBox?,
        config: ConfigSource,
        diagnostics: SharedPreferences?,
        id: String
) {
    val syncChecked = config.getBoolean(XSettings.KEY_EXT_LOGIN_SYNC_RECENT, true)
    val autoChecked = config.getBoolean(XSettings.KEY_EXT_LOGIN_AUTO_DEVICE, true)
    ExtLoginSelection.apply(
            syncChecked = syncChecked,
            autoChecked = autoChecked,
            setSync = { sync?.isChecked = it },
            setAuto = { auto?.isChecked = it }
    )
    XLog.i(
            TAG,
            "按设置勾选: 导入聊天记录=${sync?.isChecked ?: false} " +
                    "自动登录该设备=${auto?.isChecked ?: false}"
    )
    val mode = LoginReflection.field(target, "d")
    val ticket = LoginReflection.field(target, "e")
    val spamUrl = LoginReflection.field(target, "t")
    val dialog = LoginReflection.field(target, "m")
    val showing = dialog is Dialog && dialog.isShowing
    val decision = ExtLoginGate.decide(mode, ticket, spamUrl, showing)
    if (decision != ExtLoginDecision.READY) {
        XLog.i(TAG, "按设置跳过自动确认：${decision.id}")
        return
    }
    val login = LOGIN_ACTIONS.firstNotNullOfOrNull { LoginReflection.method(target.javaClass, it) }
    if (login == null) {
        XLog.w(TAG, "找不到登录处理方法，自动确认不可用")
        FeatureCapability.runtimeFailure(id, "登录处理方法未命中")
        return
    }
    login.isAccessible = true
    login.invoke(target)
    FeatureCapability.clearRuntime(id, "登录处理")
    XDiagnostics.hit(diagnostics, id)
    XLog.i(TAG, "已自动确认登录：导入聊天记录：$syncChecked 自动登录该设备：$autoChecked")
}

/** 按宿主复选框的联动顺序恢复登录确认选项。 */
internal object ExtLoginSelection {
    const val SYNC_FIELD = "C"
    const val AUTO_FIELD = "A"

    fun apply(syncChecked: Boolean, autoChecked: Boolean, setSync: (Boolean) -> Unit, setAuto: (Boolean) -> Unit) {
        setAuto(autoChecked)
        setSync(syncChecked)
    }
}

/** 自动确认判定结果。 */
enum class ExtLoginDecision(val id: String) {
    /** 可以自动确认。 */
    READY("ready"),
    /** 扫码登录页。 */
    SCAN_PAGE("scan_page"),
    /** 票据为空。 */
    EMPTY_TICKET("empty_ticket"),
    /** 命中风控提示。 */
    RISK_HINT("risk_hint"),
    /** 进度框已显示。 */
    DIALOG_SHOWING("dialog_showing")
}

/** 登录确认判定。 */
object ExtLoginGate {

    /** 判定是否可以自动确认。 */
    fun decide(
            mode: Any?,
            ticket: Any?,
            spamUrl: Any?,
            dialogShowing: Boolean
    ): ExtLoginDecision {
        if (mode !is Int || mode != 0) return ExtLoginDecision.SCAN_PAGE
        if (ticket !is String || ticket.isEmpty()) return ExtLoginDecision.EMPTY_TICKET
        if (spamUrl is String && spamUrl.isNotEmpty()) return ExtLoginDecision.RISK_HINT
        if (dialogShowing) return ExtLoginDecision.DIALOG_SHOWING
        return ExtLoginDecision.READY
    }
}

/** 登录确认页反射读取。 */
object LoginReflection {

    /** 按名字读取字段值。 */
    fun field(target: Any, name: String): Any? {
        var current: Class<*>? = target.javaClass
        while (current != null) {
            try {
                val found: Field = current.getDeclaredField(name)
                found.isAccessible = true
                return found.get(target)
            } catch (_: NoSuchFieldException) {
                current = current.superclass
            } catch (t: Throwable) {
                XLog.w(TAG, "读取字段 $name 失败：${t.message}")
                return null
            }
        }
        return null
    }

    /** 按名字读取复选框。 */
    fun checkBox(target: Any, name: String): CheckBox? = field(target, name) as? CheckBox

    /** 按名字查找无参方法。 */
    fun method(owner: Class<*>, name: String): Method? {
        var current: Class<*>? = owner
        while (current != null) {
            try {
                return current.getDeclaredMethod(name)
            } catch (_: NoSuchMethodException) {
                current = current.superclass
            }
        }
        return null
    }
}
