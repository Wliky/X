package com.x.ai

import android.content.Context
import android.content.SharedPreferences
import com.x.config.XConfig
import com.x.data.XDataStore
import kotlinx.serialization.json.*
import com.x.feature.wechat.ApiMediaService
import com.x.feature.wechat.FavoriteVoiceFeature
import com.x.host.SelfAccount
import java.security.MessageDigest

/** 宿主私有的 AI 配置和按账号保存的联系人选择。 */
internal class AiStore(
        context: Context,
        private val credentials: AiCredentialCipher = AndroidKeyStoreAiCredentialCipher(),
        private val preferences: SharedPreferences = XDataStore.preferences(
                context.applicationContext, XConfig.AI_DATA_NAMESPACE)
) : AiRouteRepository {
    private val app = context.applicationContext
    private val cacheDirectories = listOf("x-summary-images", "x-summary-send", "x-ai-replies",
            ApiMediaService.CACHE_DIRECTORY, FavoriteVoiceFeature.CACHE_DIRECTORY)

    fun load(): AiOptions = activeProfile()?.let { it.settings.request(it.defaultModelId) } ?: AiOptions()

    fun profiles(): List<AiProviderProfile> {
        val encoded = preferences.getString("api_profiles", "").orEmpty()
        if (encoded.isBlank()) return emptyList()
        return runCatching {
            (Json.parseToJsonElement(encoded) as JsonArray).mapNotNull { it as? JsonObject }.map { decodeProvider(it, false) }
        }.getOrElse { error ->
            throw IllegalStateException("AI 接口配置无法读取，请重新导入或设置（${error.message ?: error.javaClass.simpleName}）", error)
        }
    }

    fun activeProfileId(): String? = preferences.getString("api_active_profile", null)
    fun activeProfile(): AiProviderProfile? {
        val values = profiles()
        val selected = values.firstOrNull { it.id == activeProfileId() } ?: values.firstOrNull() ?: return null
        val row = profileRows().firstOrNull { it["id"]?.jsonPrimitive?.contentOrNull == selected.id } ?: return selected
        return decodeProvider(row, true)
    }
    fun profile(id: String): AiProviderProfile? = profileRows()
            .firstOrNull { it["id"]?.jsonPrimitive?.contentOrNull == id }
            ?.let { decodeProvider(it, true) }

    fun selectProfile(id: String) {
        require(profiles().any { it.id == id }) { "AI 接口不存在" }
        check(preferences.edit().putString("api_active_profile", id).commit()) { "AI 接口切换失败" }
    }

    fun saveProfile(id: String, name: String, options: AiOptions, models: List<AiModel>,
                    kind: AiProviderKind = AiProviderKind.OPENAI_COMPATIBLE, activate: Boolean = true,
                    explicitRoutes: Map<AiCapability, AiModelRoute>? = null) {
        options.validate(requireModel = false)
        require(id.matches(Regex("[a-zA-Z0-9_-]{1,64}")))
        val current = profiles()
        require(id in current.map { it.id } || current.size < 10) { "最多保存 10 个 AI 接口" }
        require(current.none { it.id != id && it.name.trim().equals(name.trim(), ignoreCase = true) }) {
            "已有同名 AI 接口「${name.trim()}」，请换一个名称"
        }
        val previous = current.firstOrNull { it.id == id }
        val catalog = (models + options.model.trim().takeIf(String::isNotBlank)?.let { listOf(AiModel(it)) }.orEmpty()).distinctBy { it.id }
        val defaultModel = options.model.trim().takeIf { id -> catalog.any { it.id == id && it.enabled } }
                ?: previous?.defaultModelId.orEmpty().takeIf { old -> catalog.any { it.id == old && it.enabled } }
                ?: catalog.firstOrNull { it.enabled }?.id.orEmpty()
        val profile = AiProviderProfile(id, name.trim().ifBlank { "AI 接口" }.take(40), kind,
                AiProviderSettings(options.address.trim(), options.key.trim(), options.format,
                        options.userAgent.trim()), catalog, defaultModel)
        val row = encodeProvider(profile)
        val result = profileRows().filterNot { it["id"]?.jsonPrimitive?.contentOrNull == id } + row
        val routeRows = explicitRoutes ?: routes()
        if (explicitRoutes != null) validateRoutes(routeRows, current.associateBy { it.id } + (id to profile))
        val currentActive = activeProfileId()?.takeIf { activeId -> current.any { it.id == activeId } }
        val nextActive = when {
            activate -> id
            currentActive != null -> currentActive
            else -> id
        }
        check(preferences.edit().putString("api_profiles", JsonArray(result).toString())
                .putString("api_active_profile", nextActive).putString("capability_routes", encodeRoutes(routeRows)).commit()) {
            "AI 接口配置保存失败"
        }
    }

    /** 一次提交所有服务的模型草稿与能力路由，保留各服务的连接信息。 */
    fun saveSelections(active: String, selections: List<AiProviderProfile>, routes: Map<AiCapability, AiModelRoute>) {
        val drafts = selections.associateBy { it.id }
        val rows = profileRows()
        val current = rows.map { decodeProvider(it, false) }
        require(active in drafts && drafts.keys == current.map { it.id }.toSet()) { "服务列表已变化，请重新打开设置" }
        val updated = rows.zip(current).map { (row, profile) ->
            val selected = drafts.getValue(profile.id)
            require(selected.models.map { it.id } == profile.models.map { it.id }) { "模型列表已变化，请重新打开设置" }
            require(selected.defaultModelId.isBlank() || selected.models.any { it.enabled && it.id == selected.defaultModelId }) {
                "请为${profile.name}重新选择默认模型"
            }
            JsonObject(row + mapOf("models" to JsonArray(selected.models.map(::encodeModel)),
                    "defaultModelId" to JsonPrimitive(selected.defaultModelId)))
        }
        validateRoutes(routes, drafts)
        check(preferences.edit().putString("api_profiles", JsonArray(updated).toString())
                .putString("api_active_profile", active).putString("capability_routes", encodeRoutes(routes)).commit()) {
            "模型配置保存失败"
        }
    }

    fun deleteProfile(id: String) {
        val current = profiles()
        require(current.any { it.id == id }) { "AI 服务不存在" }
        val remainingRows = profileRows().filterNot { it["id"]?.jsonPrimitive?.contentOrNull == id }
        val remaining = current.filterNot { it.id == id }
        val nextActive = if (activeProfileId() == id) remaining.firstOrNull()?.id.orEmpty() else activeProfileId().orEmpty()
        val nextRoutes = routes().filterValues { it.providerId != id }
        check(preferences.edit().putString("api_profiles", JsonArray(remainingRows).toString())
                .putString("api_active_profile", nextActive)
                .putString("capability_routes", encodeRoutes(nextRoutes)).commit()) { "AI 服务删除失败" }
    }

    fun mergeModels(id: String, modelIds: List<String>, kind: AiProviderKind = AiProviderKind.OPENAI_COMPATIBLE): List<AiModel> {
        val previous = profiles().firstOrNull { it.id == id }?.models.orEmpty().associateBy { it.id }
        return modelIds.distinct().map { previous[it] ?: AiModel(it) }
    }

    fun updateModels(id: String, models: List<AiModel>) {
        val rows = profileRows()
        require(rows.any { it["id"]?.jsonPrimitive?.contentOrNull == id }) { "AI 服务不存在" }
        val updated = rows.map { row ->
            if (row["id"]?.jsonPrimitive?.contentOrNull != id) row
            else JsonObject(row + ("models" to JsonArray(models.distinctBy { it.id }.map(::encodeModel))))
        }
        check(preferences.edit().putString("api_profiles", JsonArray(updated).toString()).commit()) { "模型配置保存失败" }
    }

    fun markModelTested(id: String, modelId: String, capabilities: Set<AiCapability>) {
        val profile = profiles().firstOrNull { it.id == id } ?: error("AI 服务不存在")
        val target = profile.models.firstOrNull { it.id == modelId } ?: error("模型不存在")
        require(capabilities.all { it in target.declaredCapabilities }) { "不能验证模型未声明的能力" }
        val models = profile.models.map { model ->
            if (model.id == modelId) model.copy(verifiedCapabilities = model.verifiedCapabilities + capabilities) else model
        }
        updateModels(id, models)
    }

    fun saveRoutes(routes: Map<AiCapability, AiModelRoute>) {
        validateRoutes(routes, profiles().associateBy { it.id })
        check(preferences.edit().putString("capability_routes", encodeRoutes(routes)).commit()) { "AI 能力路由保存失败" }
    }

    private fun validateRoutes(routes: Map<AiCapability, AiModelRoute>, profiles: Map<String, AiProviderProfile>) {
        routes.forEach { (capability, route) ->
            val profile = profiles[route.providerId] ?: error("${capability.title} 路由服务不存在")
            val provider = AiProviderRouter().supports(profile.kind, capability)
            require(provider) { "${profile.name} 不支持${capability.title}" }
            // 语音生成可让服务使用默认语音模型，允许不指定模型编号。
            if (capability == AiCapability.AUDIO_GENERATION && route.modelId.isBlank()) return@forEach
            val model = profile.models.firstOrNull { it.id == route.modelId && it.enabled }
                    ?: error("${capability.title} 路由模型不存在或已停用")
        }
    }

    fun routes(): Map<AiCapability, AiModelRoute> {
        val encoded = preferences.getString("capability_routes", "").orEmpty()
        if (encoded.isBlank()) return emptyMap()
        return runCatching {
            (Json.parseToJsonElement(encoded) as JsonObject).mapNotNull { (key, value) ->
                val capability = AiCapability.entries.firstOrNull { it.name == key } ?: return@mapNotNull null
                val row = value.jsonObject
                val provider = row["providerId"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val model = row["modelId"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                capability to AiModelRoute(provider, model)
            }.toMap()
        }.getOrElse { throw IllegalStateException("AI 能力路由无法读取", it) }
    }

    /** 只导出接口地址、密钥与请求参数，模型和能力路由由导入后重新配置。 */
    fun exportConfig(): JsonObject {
        val values = profileRows().map { decodeProvider(it, true) }
        return buildJsonObject {
            put("activeProfileId", activeProfileId().orEmpty())
            put("providers", JsonArray(values.map(::encodeTransferProvider)))
        }
    }

    fun importConfig(root: JsonObject): Int {
        val editor = preferences.edit()
        val count = stageImport(root, editor)
        check(editor.commit()) { "AI 接口配置导入失败" }
        return count
    }

    fun stageImport(root: JsonObject, editor: SharedPreferences.Editor): Int {
        val rows = root["providers"] as? JsonArray ?: error("AI 接口列表格式错误")
        require(rows.isNotEmpty()) { "AI 接口列表为空" }
        val profiles = rows.mapIndexed { index, value ->
            decodeTransferProvider(value as? JsonObject ?: error("第 ${index + 1} 个 AI 接口格式错误"))
        }
        require(profiles.size <= 10) { "最多保存 10 个 AI 接口" }
        require(profiles.map { it.id }.distinct().size == profiles.size) { "AI 接口标识重复" }
        require(profiles.map { it.name.trim().lowercase() }.distinct().size == profiles.size) { "AI 接口名称重复" }
        val active = root["activeProfileId"]?.jsonPrimitive?.contentOrNull.orEmpty()
                .takeIf { id -> profiles.any { it.id == id } } ?: profiles.firstOrNull()?.id.orEmpty()
        editor.putString("api_profiles", JsonArray(profiles.map(::encodeProvider)).toString())
                .putString("api_active_profile", active)
                .putString("capability_routes", encodeRoutes(emptyMap()))
        return profiles.size
    }

    fun configuredRoutes(): Map<AiCapability, AiModelRoute> {
        val result = routes().toMutableMap()
        val fallback = activeProfile()
        val modelId = fallback?.defaultModelId.orEmpty()
        if (fallback != null && modelId.isNotBlank()) {
            for (capability in listOf(AiCapability.CHAT, AiCapability.SUMMARY)) {
                result.putIfAbsent(capability, AiModelRoute(fallback.id, modelId))
            }
        }
        return result
    }

    override fun resolve(capability: AiCapability): AiResolvedRoute {
        val route = routes()[capability]
        // 图片、语音、视频生成模型不与文本模型通用，没有显式指定就按未启用处理，不能回落到默认模型。
        if (capability !in setOf(AiCapability.CHAT, AiCapability.SUMMARY) && route == null) error("未配置${capability.title}模型")
        val available = profiles()
        val providerId = route?.providerId ?: activeProfile()?.id ?: available.firstOrNull()?.id
                ?: error("请先配置 AI 服务")
        require(available.any { it.id == providerId }) { "${capability.title} 路由服务不存在" }
        val row = profileRows().firstOrNull { it["id"]?.jsonPrimitive?.contentOrNull == providerId }
                ?: error("${capability.title} 路由服务配置不存在")
        val profile = decodeProvider(row, true)
        val modelId = route?.modelId ?: profile.defaultModelId
        val model = if (capability == AiCapability.AUDIO_GENERATION && modelId.isBlank()) AiModel("", "服务默认语音")
                else profile.models.firstOrNull { it.id == modelId && it.enabled }
                        ?: error("请为${capability.title}选择已启用模型")
        val provider = AiProviderRouter()
        require(provider.supports(profile.kind, capability)) { "${profile.name} 不支持${capability.title}" }
        // /models 不返回能力元数据，非文本生成模型由用户显式指定，不能要求模型列表里声明过。
        return AiResolvedRoute(profile, model, AiModelRoute(providerId, modelId))
    }

    fun cacheFiles(): List<java.io.File> = cacheDirectories.flatMap { name ->
        java.io.File(app.cacheDir, name).walkTopDown().filter { it.isFile }.toList()
    }

    fun cacheBytes(): Long = cacheFiles().sumOf { it.length() }

    fun clearCache(): Long {
        val bytes = cacheBytes()
        cacheDirectories.forEach { name ->
            val directory = java.io.File(app.cacheDir, name)
            if (directory.exists()) check(directory.deleteRecursively() && !directory.exists()) { "AI 缓存清除失败" }
        }
        return bytes
    }

    private fun profileRows(): List<JsonObject> {
        val encoded = preferences.getString("api_profiles", "").orEmpty()
        return if (encoded.isBlank()) emptyList() else (Json.parseToJsonElement(encoded) as JsonArray).map { it.jsonObject }
    }

    private fun decodeProvider(obj: JsonObject, readSecret: Boolean): AiProviderProfile {
        val encrypted = obj["secret"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val key = if (readSecret && encrypted.isNotBlank()) try { credentials.decrypt(encrypted) }
            catch (error: Exception) { throw IllegalStateException("已保存的 AI 密钥不可读取，请重新填写", error) } else ""
        val models = (obj["models"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
                .map(::decodeModel).filter { it.id.isNotBlank() }.distinctBy { it.id }
        val kind = AiProviderKind.entries.firstOrNull { it.name == obj["kind"]?.jsonPrimitive?.contentOrNull }
                ?: AiProviderKind.OPENAI_COMPATIBLE
        val format = AiFormat.entries.firstOrNull { it.name == obj["format"]?.jsonPrimitive?.contentOrNull }
                ?: kind.defaultFormat
        return AiProviderProfile(
                obj["id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                obj["name"]?.jsonPrimitive?.contentOrNull?.ifBlank { "AI 接口" } ?: "AI 接口",
                kind,
                AiProviderSettings(obj["address"]?.jsonPrimitive?.contentOrNull.orEmpty(), key, format,
                        obj["userAgent"]?.jsonPrimitive?.contentOrNull.orEmpty()),
                models, obj["defaultModelId"]?.jsonPrimitive?.contentOrNull.orEmpty())
    }

    private fun decodeModel(value: JsonObject): AiModel {
        fun capabilities(name: String, default: Set<AiCapability>) =
                (value[name] as? JsonArray)?.mapNotNull { item ->
                    val entry = (item as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                    AiCapability.entries.firstOrNull { it.name == entry }
                }?.toSet() ?: default
        val id = value["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
        return AiModel(id, value["displayName"]?.jsonPrimitive?.contentOrNull?.ifBlank { id } ?: id,
                value["enabled"]?.jsonPrimitive?.booleanOrNull ?: true,
                capabilities("declaredCapabilities", setOf(AiCapability.CHAT, AiCapability.SUMMARY)),
                capabilities("verifiedCapabilities", emptySet()))
    }

    private fun encodeModel(model: AiModel): JsonObject = buildJsonObject {
        put("id", model.id); put("displayName", model.displayName); put("enabled", model.enabled)
        put("declaredCapabilities", JsonArray(model.declaredCapabilities.map { JsonPrimitive(it.name) }))
        put("verifiedCapabilities", JsonArray(model.verifiedCapabilities.map { JsonPrimitive(it.name) }))
    }

    private fun encodeProvider(profile: AiProviderProfile): JsonObject = buildJsonObject {
        put("id", profile.id); put("name", profile.name); put("kind", profile.kind.name)
        put("address", profile.settings.address); put("secret", credentials.encrypt(profile.settings.key))
        put("format", profile.settings.format.name); put("userAgent", profile.settings.userAgent)
        put("defaultModelId", profile.defaultModelId)
        put("models", JsonArray(profile.models.map(::encodeModel)))
    }

    private fun encodeTransferProvider(profile: AiProviderProfile): JsonObject = buildJsonObject {
        put("id", profile.id); put("name", profile.name); put("kind", profile.kind.name)
        put("address", profile.settings.address); put("key", profile.settings.key)
        put("format", profile.settings.format.name); put("userAgent", profile.settings.userAgent)
    }

    private fun decodeTransferProvider(value: JsonObject): AiProviderProfile {
        val id = value["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
        require(id.matches(Regex("[a-zA-Z0-9_-]{1,64}"))) { "AI 接口标识格式错误" }
        val name = value["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().ifBlank { "AI 接口" }.take(40)
        val kind = AiProviderKind.entries.firstOrNull {
            it.name == value["kind"]?.jsonPrimitive?.contentOrNull
        } ?: AiProviderKind.OPENAI_COMPATIBLE
        val format = AiFormat.entries.firstOrNull {
            it.name == value["format"]?.jsonPrimitive?.contentOrNull
        } ?: kind.defaultFormat
        val settings = AiProviderSettings(
                value["address"]?.jsonPrimitive?.contentOrNull.orEmpty().trim(),
                value["key"]?.jsonPrimitive?.contentOrNull.orEmpty().trim(),
                format,
                value["userAgent"]?.jsonPrimitive?.contentOrNull.orEmpty().trim())
        settings.request("").validate(requireModel = false)
        return AiProviderProfile(id, name, kind, settings)
    }

    private fun encodeRoutes(routes: Map<AiCapability, AiModelRoute>): String = JsonObject(routes.mapKeys { it.key.name }
            .mapValues { (_, route) -> buildJsonObject { put("providerId", route.providerId); put("modelId", route.modelId) } }).toString()

    override fun snapshot(): List<String?> = listOf("api_profiles", "api_active_profile", "capability_routes")
            .map { preferences.getString(it, "") }

    fun save(options: AiOptions, beforeCommit: () -> Unit = {}) {
        options.validate()
        beforeCommit()
        val current = activeProfile()
        saveProfile(current?.id ?: "default", current?.name ?: "默认接口", options, current?.models.orEmpty(),
                current?.kind ?: AiProviderKind.OPENAI_COMPATIBLE)
    }

    fun contacts(account: String): Set<String> = if (account.isBlank()) emptySet() else
        preferences.getStringSet("contacts_" + digest(account), emptySet()).orEmpty().filter(AiText::conversation).toSet()

    fun setContacts(account: String, values: Set<String>) {
        require(account.isNotBlank() && account == SelfAccount.wxid(app)) { "当前登录账号已变化" }
        require(values.all(AiText::conversation)) { "请选择有效的联系人或群聊" }
        check(preferences.edit().putStringSet("contacts_" + digest(account), values.toSet()).commit()) { "联系人保存失败" }
    }

    fun prompt(): String = preferences.getString("reply_prompt", "").orEmpty()

    fun apiTools(): Boolean = preferences.getBoolean("api_tools", false)

    fun summaryPrompt(): String = preferences.getString("summary_prompt", "").orEmpty()
    fun saveSummaryPrompt(prompt: String) {
        require(prompt.length <= 4_000) { "总结要求过长" }
        check(preferences.edit().putString("summary_prompt", prompt.trim()).commit()) { "总结要求保存失败" }
    }
    fun replyContext(): Int = preferences.getInt("reply_context", DEFAULT_REPLY_CONTEXT)
            .takeIf { it in REPLY_CONTEXT_OPTIONS } ?: DEFAULT_REPLY_CONTEXT
    fun contextSince(account: String, talker: String): Long = maxOf(
            preferences.getLong("context_start_" + digest(account), 0),
            preferences.getLong("context_start_" + digest("$account:$talker"), 0))
    fun clearContext(account: String, talker: String? = null) {
        require(account.isNotBlank() && account == SelfAccount.wxid(app)) { "当前登录账号已变化" }
        val key = digest(if (talker == null) account else "$account:$talker")
        check(preferences.edit().putLong("context_start_$key", System.currentTimeMillis() + 1).commit()) { "上下文清空失败" }
    }
    fun replyPreferences() = ReplyPreferences(
            preferences.getBoolean("combine_reply", false),
            apiTools(), ToolLimits(preferences.getInt("tool_rounds", 8), preferences.getInt("tool_calls", 12),
                    preferences.getInt("media_calls", 2)))

    fun saveReply(account: String, contacts: Set<String>, prompt: String, context: Int,
                  options: ReplyPreferences = replyPreferences()) {
        require(account.isNotBlank() && account == SelfAccount.wxid(app)) { "当前登录账号已变化" }
        require(contacts.all(AiText::conversation)) { "请选择有效的联系人或群聊" }
        require(context in REPLY_CONTEXT_OPTIONS) { "请选择有效的上下文条数" }
        val editor = preferences.edit()
        check(editor.putStringSet("contacts_" + digest(account), contacts.toSet())
                .putBoolean("api_tools", options.apiTools)
                .putBoolean("combine_reply", options.combine).putInt("tool_rounds", options.limits.rounds)
                .putInt("tool_calls", options.limits.calls).putInt("media_calls", options.limits.media)
                .putString("reply_prompt", prompt).putInt("reply_context", context).commit()) { "回复设置保存失败" }
    }

    companion object {
        val REPLY_CONTEXT_OPTIONS = listOf(50, 100, 200, 300, 500)
        const val DEFAULT_REPLY_CONTEXT = 100

        private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
                .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
