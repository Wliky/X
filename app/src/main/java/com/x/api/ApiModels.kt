package com.x.api

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.UUID

@Serializable
internal enum class ApiMethod(val title: String) {
    GET("GET · 参数拼在地址后"),
    JSON("POST · JSON 请求体"),
    FORM("POST · 表单")
}

@Serializable
internal enum class ApiLocation(val title: String) { QUERY("地址参数"), HEADER("请求头"), BODY("请求体") }

@Serializable
internal enum class ApiType(val title: String) { TEXT("文字"), INTEGER("整数"), DECIMAL("小数"), BOOLEAN("布尔"), JSON("对象 / 数组") }

@Serializable
internal enum class ApiSource(val title: String) {
    FIXED("固定值"),
    INPUT("使用时填写")
}

/** 收到他人文字消息时自动调用接口的方式；「@我」可填关键词，填写后需要 @我 且命中关键词。 */
@Serializable
internal enum class ApiTriggerMode(val title: String) {
    OFF("关闭"),
    KEYWORD("关键词"),
    AT("@我"),
    AT_KEYWORD("@我或关键词")
}

@Serializable
internal data class ApiChoice(val value: String, val label: String = value)

/** 一个请求参数及其取值来源。 */
@Serializable
internal data class ApiParameter(
        val id: String = UUID.randomUUID().toString(), val name: String = "",
        val location: ApiLocation = ApiLocation.QUERY, val type: ApiType = ApiType.TEXT,
        val source: ApiSource = ApiSource.FIXED,
        /** 固定值的取值；「使用时填写」的参数调用时才取值，这里留空。 */
        val value: String = "", val secret: Boolean = false,
        val choices: List<ApiChoice> = emptyList()
) {
    fun parsed(raw: String): JsonElement = when (type) {
        ApiType.TEXT -> JsonPrimitive(raw)
        ApiType.INTEGER -> JsonPrimitive(raw.trim().toLongOrNull() ?: error("$name 需要整数"))
        ApiType.DECIMAL -> JsonPrimitive(raw.trim().toDoubleOrNull()?.takeIf { it.isFinite() } ?: error("$name 需要有效小数"))
        ApiType.BOOLEAN -> JsonPrimitive(raw.trim().toBooleanStrictOrNull() ?: error("$name 需要 true 或 false"))
        ApiType.JSON -> Json.parseToJsonElement(raw).also { require(it is JsonObject || it is JsonArray) { "$name 需要 JSON 对象或数组" } }
    }.also { require(choices.isEmpty() || choices.any { it.value == raw }) { "请选择有效的$name" } }
}

/** 通用 HTTP 接口配置。 */
@Serializable
internal data class ApiProfile(
        val id: String = UUID.randomUUID().toString(), val name: String = "新接口", val address: String = "",
        val method: ApiMethod = ApiMethod.GET,
        val parameters: List<ApiParameter> = emptyList(),
        /** 停用的接口不出现在聊天加号的调用面板里。 */
        val enabled: Boolean = true,
        val aiTool: Boolean = false,
        /** 视频结果的最大时长（秒），0 表示不限；超过时不发送，改为说明原因。 */
        val maxVideoSeconds: Int = 0,
        /** 收到他人文字消息时自动调用的触发方式。 */
        val trigger: ApiTriggerMode = ApiTriggerMode.OFF,
        /** 触发时命中的词，任一命中即可；匹配时忽略大小写，「@我」模式下选填。 */
        val keywords: List<String> = emptyList(),
        /** 自动触发生效的会话 ID。 */
        val triggerTalkers: List<String> = emptyList()
) {
    fun validate(requireValues: Boolean = false) {
        require(name.isNotBlank() && name.length <= 80) { "请填写接口名称" }
        require(maxVideoSeconds in 0..1800) { "视频时长限制需要留空或在 1 到 1800 秒之间" }
        require(keywords.size <= 50 && keywords.all { it.isNotBlank() && it.length <= 200 }) { "触发关键词过多或过长" }
        require(triggerTalkers.size <= 5000 && triggerTalkers.all { it.length <= 128 }) { "生效会话配置无效" }
        if (trigger == ApiTriggerMode.KEYWORD || trigger == ApiTriggerMode.AT_KEYWORD) {
            require(keywords.isNotEmpty()) { "请填写触发关键词" }
        }
        ApiTrigger.validateKeywords(keywords, parameters)?.let { require(false) { it } }
        require(id.matches(Regex("[a-zA-Z0-9_-]{1,64}"))) { "接口编号无效" }
        ApiRequest.address(address)
        require(URI(address).rawQuery == null) { "请先拆分地址中的参数" }
        require(parameters.size <= 128 && parameters.map { it.id }.distinct().size == parameters.size) { "请求参数过多或编号重复" }
        val headers = HashSet<String>()
        parameters.forEach { field ->
            require(field.name.isNotBlank() && field.name.length <= 256 && field.name.none { it.isISOControl() }) { "请输入有效的参数名" }
            require(field.value.length <= 100_000 && field.choices.size <= 2000) { "参数内容或选项过多" }
            require(!field.secret || field.source == ApiSource.FIXED) { "密钥需要固定值来源" }
            require(field.location != ApiLocation.BODY || method != ApiMethod.GET) { "GET 不支持请求体参数" }
            if (field.location == ApiLocation.HEADER) {
                require(field.name.matches(Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")) && headers.add(field.name.lowercase())) { "请求头名称无效或重复" }
                require(field.name.lowercase() !in setOf("host", "content-length", "transfer-encoding", "connection")) { "此请求头由网络层管理" }
            }
            if (field.value.isNotEmpty()) field.parsed(field.value)
            if (requireValues && field.source == ApiSource.FIXED) require(field.value.isNotEmpty()) { "请填写${field.name}" }
        }
    }
}

internal data class ApiRequest(val url: String, val headers: List<Pair<String, String>>, val body: ByteArray?, val contentType: String?) {
    companion object {
        fun address(value: String): URI {
            val uri = runCatching { URI(value.trim()) }.getOrNull()
            require(value == value.trim() && value.length <= 4096 && uri != null && uri.scheme?.lowercase() in setOf("http", "https") &&
                    !uri.host.isNullOrBlank() && uri.rawUserInfo == null && uri.rawFragment == null && uri.port in -1..65535) { "请输入有效的 HTTP 或 HTTPS 地址" }
            return uri
        }

        fun build(profile: ApiProfile, inputs: Map<String, String> = emptyMap()): ApiRequest {
            profile.validate(true)
            val query = ArrayList<Pair<String, String>>()
            val headers = ArrayList<Pair<String, String>>()
            val form = ArrayList<Pair<String, String>>()
            var body: JsonElement = JsonObject(emptyMap())
            val bodyPaths = HashSet<List<String>>()
            for (field in profile.parameters) {
                val raw = when (field.source) {
                    ApiSource.FIXED -> field.value
                    ApiSource.INPUT -> inputs[field.id].orEmpty()
                }
                if (raw.isEmpty()) continue
                val value = field.parsed(raw)
                val wire = if (value is JsonPrimitive && value.isString) value.content else value.toString()
                when (field.location) {
                    ApiLocation.QUERY -> query.add(field.name to wire)
                    ApiLocation.HEADER -> { require(wire.none { it == '\r' || it == '\n' || it == '\u0000' }) { "请求头不能包含换行" }; headers.add(field.name to wire) }
                    ApiLocation.BODY -> if (profile.method == ApiMethod.FORM) form.add(field.name to wire) else {
                        val path = ApiJson.path(field.name)
                        require(bodyPaths.none { old -> old.take(path.size) == path || path.take(old.size) == old }) { "JSON 参数路径冲突" }
                        bodyPaths.add(path)
                        body = ApiJson.put(body, path, value)
                    }
                }
            }
            val url = profile.address + if (query.isEmpty()) "" else "?" + encoded(query)
            require(url.length <= 32_768) { "地址参数过长，请按接口要求改用 POST" }
            return when (profile.method) {
                ApiMethod.GET -> ApiRequest(url, headers, null, null)
                ApiMethod.JSON -> ApiRequest(url, headers, body.toString().toByteArray(Charsets.UTF_8), "application/json; charset=utf-8")
                ApiMethod.FORM -> ApiRequest(url, headers, encoded(form).toByteArray(Charsets.UTF_8), "application/x-www-form-urlencoded; charset=utf-8")
            }
        }

        private fun encoded(values: List<Pair<String, String>>): String = values.joinToString("&") {
            URLEncoder.encode(it.first, "UTF-8") + "=" + URLEncoder.encode(it.second, "UTF-8")
        }
    }
}

/** JSON 路径与结构化参数。 */
internal object ApiJson {
    val format = Json { encodeDefaults = true; prettyPrint = true; ignoreUnknownKeys = true }
    fun path(value: String): List<String> = if (value.startsWith('/')) value.drop(1).split('/').map { it.replace("~1", "/").replace("~0", "~") }
            else value.split('.').filter(String::isNotEmpty)
    fun get(root: JsonElement, value: String): JsonElement? = path(value).fold(root as JsonElement?) { node, key ->
        when (node) { is JsonObject -> node[key]; is JsonArray -> key.toIntOrNull()?.let { node.getOrNull(it) }; else -> null }
    }
    fun put(root: JsonElement?, path: List<String>, value: JsonElement): JsonElement {
        if (path.isEmpty()) return value
        val key = path.first()
        val tail = path.drop(1)
        return when (root) {
            is JsonArray -> {
                val index = key.toIntOrNull()?.takeIf { it in 0..1024 } ?: error("JSON 数组下标无效")
                val entries = root.toMutableList()
                while (entries.size <= index) entries.add(JsonNull)
                entries[index] = put(entries[index].takeUnless { it == JsonNull }, tail, value)
                JsonArray(entries)
            }
            null, is JsonObject -> {
                if (root == null && key.toIntOrNull() != null) put(JsonArray(emptyList()), path, value)
                else {
                    val entries = (root as? JsonObject).orEmpty().toMutableMap()
                    entries[key] = put(entries[key], tail, value)
                    JsonObject(entries)
                }
            }
            else -> error("JSON 参数路径冲突")
        }
    }
}

/** 参数名里出现这些词就按密钥处理，加密保存且在分享模板时清空。 */
internal object ApiSensitiveNames {
    private val words = setOf("key", "apikey", "token", "secret", "password", "passwd", "sign", "signature", "auth", "authorization")
    fun isSecret(name: String): Boolean = name.lowercase().split('_', '-', '.').any { it in words }
}

/** 由参数名推断取值方式，避免逐个选择。 */
internal object ApiParameterRules {
    fun secret(name: String, source: ApiSource): Boolean = source == ApiSource.FIXED && ApiSensitiveNames.isSecret(name)
}

/** 可分享的无密钥接口配置。 */
@Serializable
internal data class ApiTemplate(val version: Int = 1, val profile: ApiProfile) {
    fun encode(): String = ApiJson.format.encodeToString(copy(profile = profile.copy(parameters = profile.parameters.map {
        if (it.secret || it.source == ApiSource.INPUT) it.copy(value = "") else it
    })))
    private fun install(): ApiProfile = profile.copy(id = UUID.randomUUID().toString(), enabled = true, aiTool = false,
            trigger = ApiTriggerMode.OFF, keywords = emptyList(), triggerTalkers = emptyList(),
            parameters = profile.parameters.map {
                if (it.secret || it.source == ApiSource.INPUT) it.copy(value = "") else it
            }).also { it.validate() }
    companion object {
        fun decode(value: String): ApiProfile {
            require(value.length <= 500_000) { "模板内容过大" }
            val template = ApiJson.format.decodeFromString<ApiTemplate>(value)
            require(template.version == 1) { "不支持此接口模板版本" }
            return template.install()
        }

        /** 以方括号开头按模板数组解析，可一次导入多个接口；否则按单个模板解析。 */
        fun decodeAll(value: String): List<ApiProfile> {
            require(value.length <= 500_000) { "模板内容过大" }
            if (!value.trim().startsWith("[")) return listOf(decode(value))
            val templates = ApiJson.format.decodeFromString<List<ApiTemplate>>(value)
            require(templates.isNotEmpty() && templates.size <= 20) { "一次最多导入 20 个接口" }
            require(templates.all { it.version == 1 }) { "不支持此接口模板版本" }
            return templates.map { it.install() }
        }
    }
}

internal object ApiAddressImport {
    fun splitAddress(profile: ApiProfile): ApiProfile {
        val uri = ApiRequest.address(profile.address)
        val query = uri.rawQuery ?: return profile
        val parameters = query.split('&').filter(String::isNotEmpty).map { part ->
            val name = URLDecoder.decode(part.substringBefore('='), "UTF-8")
            val value = URLDecoder.decode(part.substringAfter('=', ""), "UTF-8")
            ApiParameter(name = name, value = value, source = ApiSource.FIXED,
                    secret = ApiParameterRules.secret(name, ApiSource.FIXED))
        }
        return profile.copy(address = profile.address.substringBefore('?'), parameters = profile.parameters.filterNot { old ->
            old.location == ApiLocation.QUERY && parameters.any { it.name == old.name }
        } + parameters)
    }
}
