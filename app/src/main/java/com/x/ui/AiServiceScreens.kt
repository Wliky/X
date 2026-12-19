package com.x.ui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import com.x.ai.*
import com.x.core.XToast
import com.x.ui.components.*
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.window.WindowDialog

internal object AiUiConfigChanges {
    var revision by mutableIntStateOf(0)
        private set
    fun changed() { revision++ }
}

private fun routeKey(route: AiModelRoute): String = "${route.providerId}|${route.modelId}"
private fun parseRouteKey(value: String): AiModelRoute? {
    val separator = value.indexOf('|')
    if (separator <= 0) return null
    return AiModelRoute(value.substring(0, separator), value.substring(separator + 1))
}
private fun modelStatus(model: AiModel): String {
    val verified = model.verifiedCapabilities
    fun names(values: Set<AiCapability>) = values.sortedBy { it.ordinal }.joinToString("、") { it.title }
    return if (verified.isEmpty()) "能力以实际请求为准 · 尚未测试" else "已测试 ${names(verified)} · 其它能力以实际请求为准"
}

@Composable
internal fun AiConfigScreen(
        scrollBehavior: ScrollBehavior, topInset: Dp, contentBottomPadding: Dp,
        onOpenService: (String?) -> Unit, onBack: () -> Unit
) {
    val context = LocalContext.current
    val store = remember(context) { AiStore(context) }
    val operation = remember { AiUiOperation() }
    val revision = AiUiConfigChanges.revision
    var loaded by remember { mutableStateOf(false) }
    var profiles by remember { mutableStateOf(emptyList<AiProviderProfile>()) }
    var active by remember { mutableStateOf<AiProviderProfile?>(null) }
    var models by remember { mutableStateOf(emptyList<AiModel>()) }
    var modelId by remember { mutableStateOf("") }
    var routes by remember { mutableStateOf(emptyMap<AiCapability, AiModelRoute>()) }
    val dialogs = remember { XUiDialogs() }
    val busy = operation.busy || !loaded

    fun refresh() {
        operation.run("正在读取 AI 配置", block = {
            val saved = store.profiles()
            val activeId = store.activeProfileId()
            Triple(saved, saved.firstOrNull { it.id == activeId } ?: saved.firstOrNull(), store.routes())
        }) { result ->
            result.onSuccess { (saved, current, configured) ->
                profiles = saved
                active = current
                models = current?.models.orEmpty()
                modelId = current?.defaultModelId.orEmpty()
                routes = configured
            }.onFailure { XToast.show(context, it.message ?: "AI 配置读取失败") }
            loaded = true
        }
    }
    LaunchedEffect(revision) { loaded = false; refresh() }
    DisposableEffect(Unit) { onDispose { operation.cancel() } }

    fun selections() = profiles.map { profile ->
        if (profile.id == active?.id) profile.copy(models = models, defaultModelId = modelId) else profile
    }
    fun selectProfile(id: String) {
        if (busy || id == active?.id) return
        val drafts = selections()
        val selected = drafts.firstOrNull { it.id == id } ?: return
        profiles = drafts
        active = selected
        models = selected.models
        modelId = selected.defaultModelId
    }
    fun save() {
        val current = active ?: run { XToast.show(context, "请先添加 AI 服务"); return }
        val drafts = selections()
        val selectedRoutes = routes
        operation.run("正在保存", block = {
            store.saveSelections(current.id, drafts, selectedRoutes)
            AiRuntime.cancelAll()
        }) { result ->
            result.onSuccess {
                AiUiConfigChanges.changed()
                onBack()
            }.onFailure { XToast.show(context, it.message ?: "AI 配置保存失败") }
        }
    }
    fun chooseDefault(value: String) {
        modelId = value
    }

    XPage(scrollBehavior, topInset = topInset, contentBottomPadding = contentBottomPadding,
            bottomBar = { XBottomBar("保存设置", enabled = !busy, onPrimary = ::save) }) {
        group(title = "当前服务") {
            XArrowRow("默认服务", summary = "保存后切换服务，切换时保留各服务的模型选择", icon = XIcons.Settings,
                    value = active?.name ?: "尚未添加",
                    enabled = !busy && profiles.isNotEmpty(), onClick = {
                dialogs.choose("默认服务",
                        profiles.map { XChoiceOverlay.Choice(it.id, it.name, "${it.kind.title} · ${it.models.size} 个模型") },
                        active?.id.orEmpty()) { selectProfile(it) }
            })
            active?.let { current ->
                val available = models.filter { it.enabled }
                XArrowRow("默认模型", summary = "能力路由未单独指定时使用", icon = XIcons.Ai,
                        value = modelId.ifBlank { "尚未选择" }, enabled = !busy && available.isNotEmpty()) {
                    dialogs.choose("选择默认模型", available.map { XChoiceOverlay.Choice(it.id, it.displayName, modelStatus(it)) }, modelId) {
                        chooseDefault(it)
                    }
                }
                XArrowRow("已启用模型", summary = "只有启用的模型能被路由选中", icon = XIcons.Ok,
                        value = "已启用 ${available.size} 个", enabled = !busy && models.isNotEmpty()) {
                    dialogs.selectMany("启用模型", models.map { XChoiceOverlay.Choice(it.id, it.displayName, modelStatus(it)) },
                            available.map { it.id }.toSet(), models.size.coerceAtLeast(1)) { enabled ->
                        models = models.map { it.copy(enabled = it.id in enabled) }
                        if (modelId !in enabled) modelId = models.firstOrNull { it.enabled }?.id.orEmpty()
                        routes = routes.filterValues { it.providerId != current.id || it.modelId.isBlank() || it.modelId in enabled }
                    }
                }
            }
        }
        group(title = "服务列表") {
            selections().forEach { profile ->
                XArrowRow(profile.name, icon = XIcons.Settings,
                        summary = "${profile.models.size} 个模型 · 当前模型 ${profile.defaultModelId.ifBlank { "尚未选择" }}",
                        value = if (profile.id == active?.id) "默认" else null,
                        enabled = !busy) { onOpenService(profile.id) }
            }
            XArrowRow("添加服务", "填写地址与密钥，获取模型后保存", icon = XIcons.AddCircle,
                    enabled = !busy && profiles.size < 10) { onOpenService(null) }
        }
        group(title = "能力路由") {
            val candidates = selections()
            val fallback = models.firstOrNull { it.id == modelId && it.enabled }
            listOf(AiCapability.CHAT, AiCapability.SUMMARY, AiCapability.IMAGE_GENERATION,
                    AiCapability.AUDIO_GENERATION, AiCapability.VIDEO_GENERATION).forEach { capability ->
                val title = capability.title
                val media = capability !in setOf(AiCapability.CHAT, AiCapability.SUMMARY)
                val pool = candidates.flatMap { provider ->
                    provider.models.filter { it.enabled }
                            .map { model -> provider to model }
                }
                val choices = pool.map { (provider, model) ->
                    XChoiceOverlay.Choice(routeKey(AiModelRoute(provider.id, model.id)), model.displayName,
                            "${provider.name} · ${modelStatus(model)}")
                } + if (capability == AiCapability.AUDIO_GENERATION) {
                    candidates.map { provider ->
                        XChoiceOverlay.Choice(routeKey(AiModelRoute(provider.id, "")), "服务默认语音",
                                "${provider.name} · 不指定模型，由服务选择默认语音")
                    }
                } else emptyList()
                val route = routes[capability]
                val label = route?.let { selected ->
                    candidates.firstOrNull { it.id == selected.providerId }?.let { provider ->
                        if (selected.modelId.isBlank()) "${provider.name} · 服务默认语音"
                        else provider.models.firstOrNull { it.id == selected.modelId && it.enabled }?.let { "${provider.name} · ${it.displayName}" }
                    }
                }
                XArrowRow(title, icon = when (capability) {
                    AiCapability.CHAT -> XIcons.Messages
                    AiCapability.SUMMARY -> XIcons.Notes
                    AiCapability.IMAGE_GENERATION -> XIcons.Image
                    AiCapability.AUDIO_GENERATION -> XIcons.Audio
                    AiCapability.VIDEO_GENERATION -> XIcons.Video
                },
                        summary = when {
                            route != null && label == null -> "原模型已停用或不存在，点此重新选择或清除"
                            route != null -> "已单独指定，优先于默认模型"
                            media -> "按服务实际支持的模型指定，未配置时不调用"
                            else -> "未单独指定时使用默认模型"
                        },
                        value = label ?: if (route != null) "需重新选择" else if (media) "未启用" else fallback?.let { "默认 · ${it.displayName}" } ?: "尚未配置",
                        enabled = !busy && (choices.isNotEmpty() || route != null)) {
                    val follow = if (route == null) emptyList() else listOf(
                            XChoiceOverlay.Choice("", if (media) "不启用" else "跟随默认模型", "清除该能力的单独指定"))
                    dialogs.choose(title, choices + follow, route?.let(::routeKey).orEmpty()) { chosen ->
                        routes = if (chosen.isBlank()) routes - capability
                        else parseRouteKey(chosen)?.let { routes + (capability to it) } ?: routes
                    }
                }
            }
        }
    }
    dialogs.Render()
}

@Composable
internal fun AiServiceScreen(
        profileId: String?, scrollBehavior: ScrollBehavior, topInset: Dp, contentBottomPadding: Dp,
        onBack: () -> Unit
) {
    val context = LocalContext.current
    val store = remember(context) { AiStore(context) }
    val isNew = profileId == null
    val id = remember(profileId) { profileId ?: "provider_${java.util.UUID.randomUUID().toString().take(12)}" }
    val operation = remember(id) { AiUiOperation() }
    var loaded by remember(id) { mutableStateOf(false) }
    var name by remember(id) { mutableStateOf(if (isNew) "新 AI 服务" else "") }
    var options by remember(id) { mutableStateOf(AiOptions(
            format = AiProviderKind.OPENAI_COMPATIBLE.defaultFormat)) }
    var models by remember(id) { mutableStateOf(emptyList<AiModel>()) }
    var confirmingDelete by remember(id) { mutableStateOf(false) }
    var deleteFinished by remember(id) { mutableStateOf(false) }
    var connection by remember(id) { mutableStateOf<AiConnectionRequest?>(null) }
    var connectionVisible by remember(id) { mutableStateOf(false) }
    val dialogs = remember(id) { XUiDialogs() }
    val busy = operation.busy || !loaded || connection != null

    LaunchedEffect(id) {
        if (isNew) {
            loaded = true
        } else operation.run("正在读取服务", block = { requireNotNull(store.profile(id)) { "AI 服务不存在" } }) { result ->
            result.onSuccess { profile ->
                name = profile.name
                options = profile.settings.request(profile.defaultModelId)
                models = profile.models
            }.onFailure { XToast.show(context, it.message ?: "服务读取失败"); onBack() }
            loaded = true
        }
    }
    DisposableEffect(id) { onDispose { operation.cancel() } }

    fun startRequest(action: AiConnectionKind) {
        runCatching { options.validate(requireModel = action == AiConnectionKind.TEST) }
                .onFailure { XToast.show(context, it.message ?: "请检查连接配置"); return }
        connection = AiConnectionRequest(action, options, id, name, AiProviderKind.OPENAI_COMPATIBLE)
        connectionVisible = true
    }
    fun save() {
        runCatching { options.validate(requireModel = false) }
                .onFailure { XToast.show(context, it.message ?: "请检查连接配置"); return }
        operation.run("正在保存服务", block = {
            store.saveProfile(id, name, options, models, AiProviderKind.OPENAI_COMPATIBLE, activate = false)
            AiRuntime.cancelAll()
        }) { result ->
            result.onSuccess {
                AiUiConfigChanges.changed()
                onBack()
            }.onFailure { XToast.show(context, it.message ?: "AI 服务保存失败") }
        }
    }
    fun delete() {
        operation.run("正在删除服务", block = { store.deleteProfile(id); AiRuntime.cancelAll() }) { result ->
            result.onSuccess {
                AiUiConfigChanges.changed()
                deleteFinished = true
                confirmingDelete = false
            }.onFailure { XToast.show(context, it.message ?: "AI 服务删除失败"); confirmingDelete = false }
        }
    }

    XPage(scrollBehavior, topInset = topInset, contentBottomPadding = contentBottomPadding,
            bottomBar = { XBottomBar("保存服务", enabled = !busy && loaded && name.isNotBlank(), onPrimary = ::save) }) {
        group(title = "服务信息") {
            XTextFieldRow("服务名称", icon = XIcons.Edit, value = name, placeholder = "例如：工作接口", enabled = !busy,
                    onValueChange = { name = it.take(40) })
            XTextFieldRow("服务地址", icon = XIcons.Link, value = options.address, placeholder = "https://api.example.com",
                    enabled = !busy, keyboardType = KeyboardType.Uri,
                    onValueChange = { options = options.copy(address = it) })
            XTextFieldRow("API Key", icon = XIcons.Lock, value = options.key, placeholder = "服务需要时填写密钥", secret = true,
                    enabled = !busy, keyboardType = KeyboardType.Password,
                    onValueChange = { options = options.copy(key = it) })
            XDropdownRow("请求格式", items = AiFormat.entries.map { it.title },
                    selectedIndex = AiFormat.entries.indexOf(options.format), enabled = !busy,
                    onSelectedIndexChange = { AiFormat.entries.getOrNull(it)?.let { format -> options = options.copy(format = format) } })
            XTextFieldRow("自定义User-Agent", icon = XIcons.Tag, value = options.userAgent, placeholder = AiUserAgent.default,
                    enabled = !busy,
                    supportingText = { value -> if (value.all { it.code in 32..126 }) null else "只能包含单行可见的 ASCII 字符" },
                    onValueChange = { options = options.copy(userAgent = it) })
        }
        group(title = "模型") {
            val enabledModels = models.filter { it.enabled }
            XArrowRow("默认模型", summary = "能力路由未单独指定时使用", icon = XIcons.Ai,
                    value = options.model.ifBlank { "尚未选择" }, enabled = !busy) {
                if (enabledModels.isEmpty()) startRequest(AiConnectionKind.MODELS)
                else dialogs.choose("选择默认模型",
                        enabledModels.map { XChoiceOverlay.Choice(it.id, it.displayName, modelStatus(it)) }, options.model) {
                    options = options.copy(model = it)
                }
            }
            XArrowRow("获取模型列表", "只显示服务端实际返回的模型", icon = XIcons.Refresh,
                    enabled = !busy, onClick = { startRequest(AiConnectionKind.MODELS) })
            XArrowRow("测试连接", "验证所选模型的文本生成能力", icon = XIcons.Ok,
                    enabled = !busy && options.model.isNotBlank(),
                    onClick = { startRequest(AiConnectionKind.TEST) })
            if (!loaded) AiSupportingText("正在读取服务配置…")
        }
        if (!isNew) group(title = "管理") {
            XArrowRow("删除服务", "删除后同时清除该服务的能力路由", icon = XIcons.Delete,
                    enabled = !busy) { deleteFinished = false; confirmingDelete = true }
        }
    }
    dialogs.Render()
    connection?.let { request -> key(request) {
        AiConnectionDialog(show = connectionVisible, request = request, persist = false,
                onModelsLoaded = { ids ->
                    models = (ids.distinct().map { modelId -> models.firstOrNull { it.id == modelId } ?: AiModel(modelId) } + models).distinctBy { it.id }
                },
                onConnectionTested = {
                    models = models.map { model -> if (model.id == options.model)
                        model.copy(verifiedCapabilities = model.verifiedCapabilities + AiCapability.CHAT) else model }
                },
                onSelect = { options = options.copy(model = it) },
                onDismiss = { connectionVisible = false },
                onDismissFinished = { if (connection === request && !connectionVisible) connection = null })
    } }
    WindowDialog(show = confirmingDelete, title = "删除服务",
            onDismissRequest = { if (!busy) confirmingDelete = false },
            onDismissFinished = { if (!confirmingDelete && deleteFinished) onBack() }) {
        XDialogForm(actions = {
            XDialogActions("删除", enabled = !busy, onPrimary = ::delete,
                    onClose = { confirmingDelete = false })
        }) {
            XDialogHint("删除后会清除此服务关联的能力路由，且无法撤销。")
        }
    }
}
