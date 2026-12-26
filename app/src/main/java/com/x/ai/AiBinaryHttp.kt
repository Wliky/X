package com.x.ai

import com.x.api.ApiRequest
import com.x.core.SecretMask
import kotlinx.serialization.json.*
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/** 可取消的图片二进制下载。 */
internal object AiBinaryHttp {
    private const val MAX_BYTES = 32L * 1024 * 1024

    fun request(call: AiCall, address: String, headers: Map<String, String>, secret: String = ""): ByteArray {
        ApiRequest.address(address); call.check(); call.beforeRequest()
        val http = URL(address).openConnection() as HttpURLConnection
        val detach = call.attach(AiCancellation { http.disconnect() })
        try {
            http.instanceFollowRedirects = false
            http.connectTimeout = 15_000; http.readTimeout = 300_000
            http.requestMethod = "GET"
            headers.forEach(http::setRequestProperty)
            call.check()
            val code = http.responseCode
            if (code !in 200..299) {
                val body = http.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                throw IllegalStateException(errorMessage(code, body, secret))
            }
            val contentType = http.contentType.orEmpty()
            val bytes = http.inputStream.use { input -> ByteArrayOutputStream().use { output ->
                val buffer = ByteArray(16_384)
                while (true) {
                    call.check()
                    val count = input.read(buffer)
                    if (count < 0) break
                    require(output.size().toLong() + count <= MAX_BYTES) { "媒体文件超过本地处理容量" }
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            } }
            require(bytes.isNotEmpty()) { "媒体返回为空" }
            rejectNonMedia(bytes, contentType, secret)
            return bytes
        } catch (error: Exception) { call.check(); throw error }
        finally { detach(); http.disconnect() }
    }

    /** 服务端以 200 返回 JSON 错误或网页时改成可读错误，避免把错误页当作图片或视频落盘。 */
    private fun rejectNonMedia(bytes: ByteArray, contentType: String, secret: String) {
        val type = contentType.lowercase()
        val head = String(bytes, 0, minOf(bytes.size, 64), Charsets.ISO_8859_1).trimStart()
        val json = type.startsWith("application/json") || type.contains("+json") || head.startsWith("{") || head.startsWith("[")
        val html = type.startsWith("text/html") || head.startsWith("<")
        if (!json && !html) return
        val detail = if (json) jsonError(bytes.toString(Charsets.UTF_8)) else ""
        val message = SecretMask.mask(detail, secret).replace(Regex("\\s+"), " ").trim().take(200)
        throw IllegalStateException(if (message.isBlank()) "媒体接口没有返回文件" else "媒体接口返回错误：$message")
    }

    private fun jsonError(text: String): String {
        val root = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return ""
        val error = root["error"]
        return when (error) {
            is JsonObject -> listOf("message", "msg", "detail", "code", "type")
                    .firstNotNullOfOrNull { key -> (error[key] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }.orEmpty()
            is JsonPrimitive -> error.contentOrNull.orEmpty()
            else -> listOf("message", "msg", "detail").firstNotNullOfOrNull { key ->
                (root[key] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
            }.orEmpty()
        }
    }

    private fun errorMessage(code: Int, body: String, secret: String): String {
        val reason = when (code) {
            401 -> "接口鉴权失败（401），请检查密钥与模型权限"
            403 -> "接口拒绝访问（403），请检查模型权限与服务要求的 User-Agent"
            429 -> "接口请求过于频繁或额度不足（HTTP 429）"
            in 300..399 -> "接口发生重定向，请填写最终服务地址"
            else -> "媒体请求失败（HTTP $code）"
        }
        val detail = SecretMask.mask(jsonError(body), secret).replace(Regex("\\s+"), " ").trim().take(200)
        return if (detail.isBlank()) reason else "$reason：$detail"
    }
}
