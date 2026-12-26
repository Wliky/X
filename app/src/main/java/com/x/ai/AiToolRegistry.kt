package com.x.ai

import com.x.api.*
import com.x.core.XLog
import kotlinx.serialization.json.*
import java.util.concurrent.CancellationException

/** 模型可调用的本地工具及标准函数声明。 */
internal class AiToolRegistry {
    private data class Tool(val name: String, val description: String, val parameters: JsonObject,
                            val execute: (JsonObject) -> String, val parallel: Boolean, val media: Boolean, val once: Boolean,
                            val validate: (JsonObject) -> Unit)
    private val tools = LinkedHashMap<String, Tool>()
    private var deferred = emptySet<String>()
    var nativeSearch = false
    val isEmpty: Boolean get() = tools.isEmpty() && !nativeSearch

    fun add(name: String, description: String, parameters: JsonObject, parallel: Boolean = false,
            media: Boolean = false, once: Boolean = false, validate: (JsonObject) -> Unit = {}, execute: (JsonObject) -> String) {
        require(name.matches(Regex("[a-zA-Z0-9_-]{1,64}")) && name !in tools) { "工具名称无效或重复" }
        tools[name] = Tool(name, description, parameters, execute, parallel, media, once, validate)
    }

    fun isParallel(name: String): Boolean = tools[name]?.parallel == true
    fun isMedia(name: String): Boolean = tools[name]?.media == true
    fun isOnce(name: String): Boolean = tools[name]?.once == true

    /** 当前请求中按需展开的已授权接口。 */
    fun deferApis(profiles: List<ApiProfile>) {
        val labels = profiles.associate { apiName(it) to it.name }.filterKeys { it in tools }
        if (labels.isEmpty()) return
        deferred = labels.keys
        val names = labels.values.joinToString("、").take(600)
        add(LOAD_APIS, "仅当本轮需要下列接口时调用，下一轮提供参数定义，不会直接执行接口。可选接口：$names",
                objectSchema(emptyMap()), once = true) { "已展开授权接口，按本轮需求选择，缺少必要参数时向用户询问。" }
    }

    fun hidden(consume: Set<String>, canExpand: Boolean): Set<String> = when {
        deferred.isEmpty() -> emptySet()
        !canExpand || LOAD_APIS in consume -> setOf(LOAD_APIS)
        else -> deferred
    }

    /** consume：已经调用过一次的工具，后续轮次不再暴露，避免模型重复执行。 */
    fun schema(format: AiFormat, consume: Set<String> = emptySet(), allowMedia: Boolean = true,
               allowSearch: Boolean = true): JsonArray = buildJsonArray {
        if (nativeSearch && allowSearch && format == AiFormat.RESPONSES) add(buildJsonObject { put("type", "web_search") })
        tools.values.forEach { tool ->
            if (tool.name in consume || tool.media && !allowMedia) return@forEach
            val function = buildJsonObject {
                put("name", tool.name); put("description", tool.description); put("parameters", tool.parameters); put("strict", false)
            }
            add(if (format == AiFormat.CHAT) buildJsonObject { put("type", "function"); put("function", function) }
                else JsonObject(function + ("type" to JsonPrimitive("function"))))
        }
    }

    fun run(name: String, arguments: String, onSuccess: (String) -> Unit = {}, beforeExecute: () -> Unit = {}): String = try {
        val tool = tools[name] ?: error("工具未启用或已不存在")
        XLog.trace("X/AI", "工具调用：name=$name args=${AiToolLog.arguments(arguments)}")
        val args = Json.parseToJsonElement(arguments.ifBlank { "{}" }) as? JsonObject ?: error("工具参数需要 JSON 对象")
        tool.validate(args)
        if (tool.media) for (key in tool.parameters["required"]?.jsonArray.orEmpty()) {
            val value = args[key.jsonPrimitive.content] as? JsonPrimitive
            require(value?.isString == true && value.content.isNotBlank()) { "请补充必填的媒体参数" }
        }
        beforeExecute()
        val result = tool.execute(args).also(onSuccess)
        XLog.trace("X/AI", "工具完成：name=$name resultChars=${result.length}")
        result
    } catch (error: CancellationException) { throw error }
    catch (error: Exception) {
        val message = error.message.orEmpty().replace(Regex("https?://\\S+"), "[接口地址]").take(300)
                .ifBlank { "工具执行失败，请核对参数或服务状态" }
        XLog.trace("X/AI", "工具失败：error=${XLog.errorType(error)}")
        errorResult(message)
    }

    companion object {
        private const val LOAD_APIS = "load_api_tools"
        /** 接口工具的固定前缀，用于识别只需执行一次的通用接口。 */
        const val API_TOOL_PREFIX = "api_"

        fun errorResult(message: String): String = buildJsonObject {
            put("ok", false); put("error", message)
        }.toString()

        fun objectSchema(properties: Map<String, JsonElement>, required: List<String> = properties.keys.toList()): JsonObject = buildJsonObject {
            put("type", "object"); put("properties", JsonObject(properties))
            put("required", JsonArray(required.map(::JsonPrimitive))); put("additionalProperties", false)
        }

        fun string(description: String): JsonObject = buildJsonObject { put("type", "string"); put("description", description) }

        fun apiName(profile: ApiProfile): String = API_TOOL_PREFIX + java.security.MessageDigest.getInstance("SHA-256")
                .digest(profile.id.toByteArray()).take(12).joinToString("") { "%02x".format(it) }

        private fun inputFields(profile: ApiProfile) = profile.parameters.filter {
            it.source == ApiSource.INPUT && !it.secret
        }

        fun apiSchema(profile: ApiProfile): JsonObject {
            val fields = inputFields(profile)
            val properties = fields.mapIndexed { index, field -> "p$index" to buildJsonObject {
                put("description", apiFieldDescription(field))
                when (field.type) {
                    ApiType.TEXT -> put("type", "string")
                    ApiType.INTEGER -> put("type", "integer")
                    ApiType.DECIMAL -> put("type", "number")
                    ApiType.BOOLEAN -> put("type", "boolean")
                    ApiType.JSON -> put("type", buildJsonArray { add("object"); add("array") })
                }
                if (field.choices.isNotEmpty()) put("enum", JsonArray(field.choices.map { field.parsed(it.value) }.distinct()))
            } }.toMap()
            return objectSchema(properties, emptyList())
        }

        private fun apiFieldDescription(field: ApiParameter): String = buildString {
            append(field.name)
            append("（").append(field.type.title).append("，").append(field.location.title).append("）")
            if (field.choices.isNotEmpty()) {
                append("；可选值：")
                append(field.choices.joinToString("/") { choice ->
                    if (choice.label == choice.value) choice.value else "${choice.value}（${choice.label}）"
                }.take(240))
            }
        }.take(400)

        /** 模型没给或给了空值的参数不传。 */
        fun apiInputs(profile: ApiProfile, args: JsonObject): Map<String, String> {
            val fields = inputFields(profile)
            require(args.keys.all { key -> fields.indices.any { key == "p$it" } }) { "工具参数不存在" }
            val result = LinkedHashMap<String, String>()
            fields.forEachIndexed { index, field ->
                val value = args["p$index"]?.takeUnless { it == JsonNull } ?: return@forEachIndexed
                val raw = if (value is JsonPrimitive && value.isString) value.content else value.toString()
                if (raw.isBlank()) return@forEachIndexed
                result[field.id] = selectedValue(field, raw)
            }
            return result
        }

        private fun selectedValue(field: ApiParameter, raw: String): String {
            if (field.choices.isEmpty() || field.type == ApiType.TEXT) {
                field.parsed(raw)
                return raw
            }
            val parser = field.copy(choices = emptyList())
            val value = parser.parsed(raw)
            return requireNotNull(field.choices.firstOrNull { parser.parsed(it.value) == value }) {
                "请选择有效的${field.name}"
            }.value
        }
    }
}

/** 仅记录工具参数类型、长度与数量。 */
internal object AiToolLog {
    private val urlPattern = Regex("https?://\\S+")

    fun arguments(raw: String): String {
        val obj = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
                ?: return "非对象(${raw.length}字)"
        return obj.values.joinToString(", ", limit = 8) { value ->
            when (value) {
                is JsonPrimitive -> if (urlPattern.containsMatchIn(value.content)) "[接口地址]" else "内容(${value.content.length}字)"
                is JsonObject -> "对象(${value.size}项)"
                is JsonArray -> "数组(${value.size}项)"
            }
        }.take(200)
    }
}
