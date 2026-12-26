package com.x.ui

import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.x.ai.AiCancellation
import com.x.ai.AiConversation
import com.x.ai.AiRuntime
import com.x.ai.AiWorkQueue
import com.x.api.*
import com.x.core.XToast
import com.x.feature.wechat.UiSupport
import com.x.ui.components.*
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.window.WindowDialog

internal object ApiUiWork {
    private val main = Handler(Looper.getMainLooper())
    private val work = AiWorkQueue({ check(main.post(it)) })
    fun <T> run(block: () -> T, callback: (Result<T>) -> Unit): AiCancellation =
            work.submit(null, block = block, callback = callback)
}

internal object ApiUiChanges {
    var revision by mutableIntStateOf(0)
        private set
    fun changed() { revision++ }
}

@Composable
internal fun ApiConfigScreen(scrollBehavior: ScrollBehavior, topInset: Dp, contentBottomPadding: Dp,
                             onOpenService: (String?) -> Unit) {
    val context = LocalContext.current
    val store = remember(context) { ApiStore(context) }
    val operation = remember { AiUiOperation() }
    val dialogs = remember { XUiDialogs() }
    var profiles by remember { mutableStateOf(emptyList<ApiProfile>()) }
    var defaultId by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    val revision = ApiUiChanges.revision
    LaunchedEffect(revision) {
        operation.start("正在读取接口", { done -> ApiUiWork.run({ store.profiles() to store.defaultId() }, done) }) { result ->
            result.onSuccess { profiles = it.first; defaultId = it.second; error = "" }
                    .onFailure { error = it.message ?: "接口读取失败" }
        }
    }
    DisposableEffect(Unit) { onDispose { operation.cancel() } }
    XPage(scrollBehavior, topInset = topInset, contentBottomPadding = contentBottomPadding) {
        group(title = "当前接口") {
            val usable = profiles.filter { it.enabled }
            XArrowRow("默认接口", summary = "调用面板打开时默认选中", icon = XIcons.Settings,
                    value = profiles.firstOrNull { it.id == defaultId && it.enabled }?.name ?: "尚未选择",
                    enabled = !operation.busy && usable.isNotEmpty()) {
                dialogs.choose("选择默认接口", usable.map { XChoiceOverlay.Choice(it.id, it.name, it.method.title) }, defaultId) { id ->
                    operation.start("正在切换默认接口", { done -> ApiUiWork.run({ store.select(id) }, done) }) { result ->
                        result.onSuccess { defaultId = id; ApiUiChanges.changed(); XToast.show(context, "默认接口已切换") }
                                .onFailure { XToast.show(context, it.message ?: "切换失败") }
                    }
                }
            }
            XArrowRow("启用接口", summary = "只有启用的接口出现在调用面板", icon = XIcons.Ok,
                    value = "已启用 ${usable.size} 个", enabled = !operation.busy && profiles.isNotEmpty()) {
                dialogs.selectMany("启用接口", profiles.map {
                    XChoiceOverlay.Choice(it.id, it.name, if (it.id == defaultId) "默认" else it.method.title)
                }, usable.map { it.id }.toSet()) { chosen ->
                    operation.start("正在保存", { done -> ApiUiWork.run({ store.setEnabled(chosen); store.defaultId() }, done) }) { result ->
                        result.onSuccess { defaultId = it; ApiUiChanges.changed() }
                                .onFailure { XToast.show(context, it.message ?: "保存失败") }
                    }
                }
            }
        }
        group(title = "接口列表") {
            profiles.forEach { profile -> key(profile.id) {
                XArrowRow(profile.name, "${profile.method.title} · ${profile.parameters.size} 个参数" +
                        if (profile.trigger != ApiTriggerMode.OFF) " · ${profile.trigger.title}" else "", icon = XIcons.Link,
                        value = when {
                            profile.id == defaultId -> "默认"
                            !profile.enabled -> "已停用"
                            else -> null
                        }, enabled = !operation.busy) { onOpenService(profile.id) }
            } }
            XArrowRow("添加接口", "填写地址与参数，返回内容自动解析", icon = XIcons.AddCircle, enabled = !operation.busy) { onOpenService(null) }
            XArrowRow("导入模板", "从分享文本导入多个接口", icon = XIcons.Notes, enabled = !operation.busy) {
                dialogs.edit("导入模板", "", multiline = true, description = "密钥不会随模板导出，导入后需重新填写。",
                        validate = { if (runCatching { ApiTemplate.decodeAll(it) }.isSuccess) null else "模板格式无效" }) { text ->
                    operation.start("正在导入", { done -> ApiUiWork.run({ ApiTemplate.decodeAll(text).also { list -> list.forEach(store::save) } }, done) }) { result ->
                        result.onSuccess { list -> ApiUiChanges.changed(); XToast.show(context, "已导入 ${list.size} 个接口") }
                                .onFailure { XToast.show(context, it.message ?: "导入失败") }
                    }
                }
            }
        }
        if (error.isNotBlank()) group(key = "api_error") { XTextRow("接口读取失败", error) }
        group(key = "api_help") {
            XHelpContent("接口按请求地址与参数向第三方服务请求内容，响应为文件时直接保存，为 JSON 或文本时自动取出其中的地址或 Base64 并下载。\n\n参数名包含 key、token 等词时按密钥加密保存，导出模板时自动清空。\n\n示例地址：https://example.com/api?text=YOUR_VALUE&voice=YOUR_VALUE&apikey=YOUR_VALUE", summary = "地址与参数按服务文档填写")
        }
    }
    dialogs.Render()
}

@Composable
internal fun ApiServiceScreen(profileId: String?, scrollBehavior: ScrollBehavior, topInset: Dp, contentBottomPadding: Dp, onBack: () -> Unit) {
    val context = LocalContext.current
    val store = remember(context) { ApiStore(context) }
    val operation = remember(profileId) { AiUiOperation() }
    val dialogs = remember(profileId) { XUiDialogs() }
    var profile by remember(profileId) { mutableStateOf(ApiProfile()) }
    var keywordsText by remember(profileId) { mutableStateOf("") }
    var loaded by remember(profileId) { mutableStateOf(profileId == null) }
    var field by remember(profileId) { mutableStateOf<ApiParameter?>(null) }
    var fieldVisible by remember(profileId) { mutableStateOf(false) }
    var deleting by remember(profileId) { mutableStateOf(false) }
    var deleteFinished by remember(profileId) { mutableStateOf(false) }
    var conversations by remember(profileId) { mutableStateOf(emptyList<AiConversation>()) }
    var conversationsLoaded by remember(profileId) { mutableStateOf(false) }
    var conversationsStatus by remember(profileId) { mutableStateOf("") }
    fun loadConversations() {
        val service = AiRuntime.current
        if (service == null) {
            conversationsStatus = "通讯录服务暂不可用"
            return
        }
        conversationsStatus = ""
        operation.start("正在读取会话", { callback -> service.conversations(contacts = true, callback = callback) }) { result ->
            result.onSuccess { values ->
                conversations = values
                conversationsLoaded = true
                val valid = values.filter { it.canAutoReply }.map { it.id }.toSet()
                profile = profile.copy(triggerTalkers = profile.triggerTalkers.filter { it in valid })
            }.onFailure {
                conversationsStatus = it.message ?: "通讯录读取失败"
                XToast.show(context, it.message ?: "通讯录读取失败")
            }
        }
    }
    LaunchedEffect(profileId) {
        if (profileId == null) {
            operation.start("正在准备接口", { done -> ApiUiWork.run({ store.nextName() }, done) }) { result ->
                result.onSuccess { name -> if (profile.name == "新接口") profile = profile.copy(name = name) }
            }
            return@LaunchedEffect
        }
        operation.start("正在读取接口", { done -> ApiUiWork.run({
            store.profiles().firstOrNull { it.id == profileId } ?: error("接口不存在")
        }, done) }) { result ->
            result.onSuccess {
                profile = it
                keywordsText = it.keywords.joinToString("/")
                loaded = true
            }.onFailure { XToast.show(context, it.message ?: "读取失败") }
        }
    }
    LaunchedEffect(profile.trigger != ApiTriggerMode.OFF) {
        if (profile.trigger != ApiTriggerMode.OFF && !conversationsLoaded) loadConversations()
    }
    DisposableEffect(Unit) { onDispose { operation.cancel() } }
    val busy = operation.busy || !loaded || field != null || deleting
    fun save() {
        val current = runCatching {
            val normalized = profile.copy(keywords = ApiTrigger.keywords(profile.keywords),
                    triggerTalkers = profile.triggerTalkers.distinct())
            ApiAddressImport.splitAddress(normalized).also { it.validate() }
        }.getOrElse {
            XToast.show(context, it.message ?: "请检查配置"); return
        }
        operation.start("正在保存接口", { done -> ApiUiWork.run({ store.save(current) }, done) }) { result ->
            result.onSuccess { ApiUiChanges.changed(); XToast.show(context, "接口已保存"); onBack() }
                    .onFailure { XToast.show(context, it.message ?: "保存失败") }
        }
    }
    XPage(scrollBehavior, topInset = topInset, contentBottomPadding = contentBottomPadding,
            bottomBar = { XBottomBar("保存接口", enabled = !busy, onPrimary = ::save) }) {
        group(title = "基本信息") {
            XTextFieldRow("名称", value = profile.name, placeholder = "如 语音合成", icon = XIcons.Edit, enabled = !busy,
                    onValueChange = { profile = profile.copy(name = it) })
            XTextFieldRow("请求地址", value = profile.address, placeholder = "https://example.com/api", icon = XIcons.Link,
                    keyboardType = KeyboardType.Uri, enabled = !busy, onValueChange = { profile = profile.copy(address = it.trim()) })
            XDropdownRow("请求方式", icon = XIcons.Tune, items = ApiMethod.entries.map { it.title }, selectedIndex = profile.method.ordinal, enabled = !busy) {
                profile = profile.copy(method = ApiMethod.entries[it])
            }
            XSwitchRow("允许 AI 调用", "设为模型可调用的工具", icon = XIcons.Ai,
                    checked = profile.aiTool, enabled = !busy, onCheckedChange = { profile = profile.copy(aiTool = it) })
        }
        group(title = "消息触发") {
            XDropdownRow("触发方式", summary = "收到他人文字消息时自动调用接口", icon = XIcons.Messages,
                    items = ApiTriggerMode.entries.map { it.title }, selectedIndex = profile.trigger.ordinal, enabled = !busy) {
                profile = profile.copy(trigger = ApiTriggerMode.entries[it])
            }
            if (profile.trigger != ApiTriggerMode.OFF) {
                XTextFieldRow("触发关键词", summary = if (profile.trigger == ApiTriggerMode.AT) "选填；@我 且含关键词才触发"
                        else "用 / 分隔，可写 点歌{参数名} 按顺序传参",
                        value = keywordsText, placeholder = "点歌{ss}/解析", singleLine = false, minLines = 1,
                        icon = XIcons.Tag, enabled = !busy, onValueChange = {
                    keywordsText = it
                    profile = profile.copy(keywords = ApiTrigger.parseKeywords(it))
                })
                XArrowRow("生效会话", summary = when {
                    !conversationsLoaded -> conversationsStatus.ifBlank { "正在读取会话列表…" }
                    profile.triggerTalkers.isEmpty() -> "未选择会话，不会触发"
                    else -> "已选 ${profile.triggerTalkers.size} 个好友或群聊"
                }, icon = XIcons.Members, enabled = !busy) {
                    if (!conversationsLoaded) {
                        loadConversations()
                    } else {
                        dialogs.recipients(conversations.filter { it.canAutoReply }.map { it.choice() },
                                profile.triggerTalkers.toSet()) { chosen ->
                            profile = profile.copy(triggerTalkers = chosen.toList())
                        }
                    }
                }
            }
            XHelpContent("只处理他人 5 分钟内的新文字消息；关键词忽略大小写，群消息忽略开头 @昵称。没取到值的参数不带进请求；结果自动发回原会话。",
                    summary = "关键词与变量说明")
        }
        group(title = "请求参数") {
            profile.parameters.forEach { parameter -> key(parameter.id) {
                XArrowRow(parameter.name, "${parameter.location.title} · ${parameter.source.title}", icon = XIcons.Tag,
                        value = parameterSummary(parameter), enabled = !busy) { field = parameter; fieldVisible = true }
            } }
            XArrowRow("添加参数", "参数名与值，按名称自动识别用法", icon = XIcons.AddCircle, enabled = !busy) {
                field = ApiParameter(location = if (profile.method == ApiMethod.GET) ApiLocation.QUERY else ApiLocation.BODY)
                fieldVisible = true
            }
        }
        group(title = "模板") {
            XArrowRow("复制接口模板", "导出的配置不含密钥", icon = XIcons.Copy, enabled = !busy) {
                runCatching { ApiAddressImport.splitAddress(profile).also { it.validate() } }.onSuccess {
                    XToast.show(context, if (UiSupport.copy(context, "通用接口模板", ApiTemplate(profile = it).encode())) "模板已复制" else "复制失败")
                }.onFailure { XToast.show(context, it.message ?: "请先完善接口配置") }
            }
        }
        if (profileId != null) group(title = "管理") {
            XArrowRow("删除接口", "删除后同时清除该接口的配置与密钥", icon = XIcons.Delete,
                    enabled = !busy) { deleting = true }
        }
    }
    field?.let { current ->
        val isNew = remember(current.id) { profile.parameters.none { it.id == current.id } }
        ApiParameterDialog(fieldVisible, current, isNew, profile.method, onSave = { changed ->
            profile = profile.copy(parameters = if (profile.parameters.any { it.id == changed.id })
                profile.parameters.map { if (it.id == changed.id) changed else it } else profile.parameters + changed)
            fieldVisible = false
        }, onDelete = { profile = profile.copy(parameters = profile.parameters.filterNot { it.id == current.id }); fieldVisible = false },
                onDismiss = { fieldVisible = false }, onDismissFinished = { if (!fieldVisible && field?.id == current.id) field = null })
    }
    WindowDialog(show = deleting, title = "删除接口", onDismissRequest = { if (!operation.busy) deleting = false },
            onDismissFinished = { if (deleteFinished) { deleteFinished = false; ApiUiChanges.changed(); onBack() } }) {
        XDialogForm(actions = { XDialogActions("删除", enabled = !operation.busy, onPrimary = {
            operation.start("正在删除接口", { done -> ApiUiWork.run({ store.delete(profile.id) }, done) }) { result ->
                result.onSuccess { deleteFinished = true; deleting = false }.onFailure {
                    XToast.show(context, it.message ?: "接口删除失败"); deleting = false
                }
            }
        }, onClose = { deleting = false }) }) { XDialogHint("删除后会清除该接口的配置与密钥，且无法撤销。") }
    }
    dialogs.Render()
}

private fun parameterSummary(parameter: ApiParameter): String = when {
    parameter.secret -> if (parameter.value.isBlank()) "待填写" else "已保存"
    parameter.source == ApiSource.INPUT -> "使用时填写"
    else -> parameter.value.take(24).ifBlank { "未填写" }
}

/** 参数名始终可见，固定值参数显示值，取值方式、提交位置与 JSON 数据类型放在更多设置里。 */
@Composable
private fun ApiParameterDialog(show: Boolean, initial: ApiParameter, isNew: Boolean, method: ApiMethod, onSave: (ApiParameter) -> Unit,
                               onDelete: () -> Unit, onDismiss: () -> Unit, onDismissFinished: () -> Unit) {
    var value by remember(initial.id) { mutableStateOf(initial) }
    var advanced by remember(initial.id) { mutableStateOf(initial.type != ApiType.TEXT) }
    var message by remember(initial.id) { mutableStateOf("") }
    val source = value.source
    val secret = ApiParameterRules.secret(value.name, source)
    val jsonBody = value.location == ApiLocation.BODY && method == ApiMethod.JSON
    fun save() {
        runCatching {
            require(value.name.isNotBlank()) { "请填写参数名" }
            val location = if (method == ApiMethod.GET && value.location == ApiLocation.BODY) ApiLocation.QUERY else value.location
            val changed = value.copy(source = source, secret = secret, location = location,
                    value = if (source == ApiSource.INPUT) "" else value.value,
                    type = if (location == ApiLocation.BODY && method == ApiMethod.JSON) value.type else ApiType.TEXT)
            if (changed.value.isNotEmpty()) changed.parsed(changed.value)
            onSave(changed)
        }.onFailure { message = it.message ?: "参数无效" }
    }
    WindowDialog(show = show, title = if (isNew) "添加参数" else "编辑参数", onDismissRequest = { onDismiss() }, onDismissFinished = onDismissFinished) {
        XDialogForm(contentSpacing = 0.dp, actionsSpacing = 16.dp, actions = {
            XDialogActions("保存", onPrimary = ::save, onClose = onDismiss,
                    secondaryText = if (isNew) null else "删除", onSecondary = if (isNew) null else onDelete)
        }) {
            XTextFieldRow("参数名", summary = if (jsonBody) "用 a.b 表示嵌套字段" else null,
                    value = value.name, placeholder = "text", icon = XIcons.Tag, enabled = true, onValueChange = { name ->
                value = value.copy(name = name, secret = ApiParameterRules.secret(name, value.source))
                message = ""
            })
            if (source == ApiSource.FIXED) {
                XTextFieldRow(if (secret) "密钥" else "值",
                        summary = if (secret) "按密钥加密保存，导出模板时清空" else null,
                        value = value.value, icon = if (secret) XIcons.Shield else XIcons.Edit, singleLine = value.type != ApiType.JSON,
                        secret = secret, enabled = true, onValueChange = { value = value.copy(value = it) })
            }
            XExpandRow("更多设置", if (jsonBody) "取值方式、提交位置与数据类型" else "取值方式与提交位置",
                    icon = XIcons.Tune, expanded = advanced) { advanced = !advanced }
            if (advanced) {
                val sources = ApiSource.entries
                XDropdownRow("取值方式", icon = XIcons.Tag, items = sources.map { it.title }, selectedIndex = sources.indexOf(source).coerceAtLeast(0)) {
                    value = value.copy(source = sources[it])
                }
                val locations = ApiLocation.entries.filter { it != ApiLocation.BODY || method != ApiMethod.GET }
                XDropdownRow("提交位置", icon = XIcons.ListView, items = locations.map { it.title }, selectedIndex = locations.indexOf(value.location).coerceAtLeast(0)) {
                    value = value.copy(location = locations[it])
                }
                if (jsonBody) XDropdownRow("数据类型", icon = XIcons.Document, items = ApiType.entries.map { it.title }, selectedIndex = value.type.ordinal) {
                    value = value.copy(type = ApiType.entries[it])
                }
            }
            if (message.isNotBlank()) AiSupportingText(message, Modifier.padding(horizontal = 16.dp))
        }
    }
}

@Composable
internal fun ApiInvocationFields(profile: ApiProfile, values: Map<String, String>, dialogs: XUiDialogs, enabled: Boolean = true, onChange: (String, String) -> Unit) {
    profile.parameters.filter { it.source == ApiSource.INPUT }.forEach { field -> key(field.id) {
        val value = values[field.id].orEmpty()
        when {
            field.choices.isNotEmpty() -> XArrowRow(field.name, value = field.choices.firstOrNull { it.value == value }?.label ?: "请选择", icon = XIcons.Tag, enabled = enabled) {
                dialogs.choose(field.name, field.choices.map { XChoiceOverlay.Choice(it.value, it.label, it.value) }, value) { onChange(field.id, it) }
            }
            field.type == ApiType.BOOLEAN -> XSwitchRow(field.name, icon = XIcons.Ok, checked = value == "true", enabled = enabled,
                    onCheckedChange = { onChange(field.id, it.toString()) })
            else -> XTextFieldRow(field.name, value = value, singleLine = field.type != ApiType.JSON, icon = XIcons.Edit,
                    keyboardType = if (field.type in setOf(ApiType.INTEGER, ApiType.DECIMAL)) KeyboardType.Decimal else KeyboardType.Text,
                    enabled = enabled, onValueChange = { onChange(field.id, it) })
        }
    } }
}
