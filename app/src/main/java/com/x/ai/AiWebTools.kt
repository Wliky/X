package com.x.ai

import kotlinx.serialization.json.*
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.Charset
import java.util.zip.GZIPInputStream

/** 模型原生搜索与指定网页读取。 */
internal object AiWebTools {
    private const val TIMEOUT_MS = 12_000
    private const val MAX_BODY_BYTES = 8 * 1024 * 1024
    private const val MAX_PAGE_CHARS = 12_000
    private const val UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

    fun register(registry: AiToolRegistry, call: AiCall, verify: () -> Unit = {}) {
        registry.nativeSearch = true
        val schema = AiToolRegistry.objectSchema(mapOf("url" to AiToolRegistry.string("完整的 http 或 https 链接")))
        registry.add("read_url", "读取用户指定的公开链接或核实已知来源的正文，不能用来构造搜索引擎查询。",
                schema, parallel = true, validate = { args ->
                    val url = args["url"] as? JsonPrimitive
                    require(url?.isString == true && url.content.isNotBlank()) { "请填写完整的网页链接" }
                }) { args ->
            call.check()
            verify()
            readUrl(args.getValue("url").jsonPrimitive.content, call)
        }
    }

    private val unavailable = Regex("""(?i)^(?:404(?: not found)?|403 forbidden|page not found|service unavailable|页面不存在|网页不存在|页面已删除|请先登录|需要登录|登录后查看|安全验证|访问受限|环境异常|请完成验证|sign in|log in|access denied|just a moment|verify you are human|checking your browser)(?:[\s:：，。！·…|_-]|$)""")
    private val articleTag = Regex("""(?is)<(?:article|main)\b[^>]*>(.*?)</(?:article|main)>""")
    private val titleTag = Regex("""(?is)<title[^>]*>(.*?)</title>""")
    private val pageUnavailable = Regex("""(?i)^(?:please enable javascript|you need to enable javascript|请开启javascript|请启用javascript|请打开微信客户端|该内容已被发布者删除)""")
    private val scriptStyle = Regex("""(?is)<(script|style|noscript)[^>]*>.*?</\1>""")
    private val htmlComment = Regex("""(?s)<!--.*?-->""")
    private val lineBreak = Regex("""(?i)<br\s*/?>|</p>|</div>|</h[1-6]>|</li>""")
    private val anyTag = Regex("""(?s)<[^>]+>""")
    private val horizontalSpace = Regex("""[ \t\u000B\f\r]+""")
    private val multiNewline = Regex("""\n{2,}""")
    private val charsetHeader = Regex("""charset=\s*["']?([^;\s"']+)""", RegexOption.IGNORE_CASE)

    private fun readUrl(raw: String, call: AiCall): String {
        val url = raw.trim().let { if (it.startsWith("http://") || it.startsWith("https://")) it else "https://$it" }
        require(isPublicUrl(url)) { "只能读取公网网页" }
        return pageText(URL(url).host, httpGet(url, call))
    }

    internal fun pageText(source: String, html: String): String {
        val article = articleTag.find(html)?.groupValues?.get(1)
        val body = article?.let(::htmlToText)?.takeIf { it.isNotBlank() }
        val text = body ?: htmlToText(html)
        require(text.isNotBlank()) { "页面没有可读正文" }
        val title = titleTag.find(html)?.groupValues?.get(1).orEmpty()
        val firstLine = text.lineSequence().first().trim()
        require(!unavailable.containsMatchIn(title.trim()) && !unavailable.containsMatchIn(firstLine)) {
            "页面不可用或要求登录验证，请换来源，勿依据提示页总结"
        }
        require(text !in setOf("{}", "[]", "null") &&
                !pageUnavailable.containsMatchIn(text)) {
            "未获取有效正文，请换来源核实"
        }
        val status = if (text.length > MAX_PAGE_CHARS) "已截断" else "未截断"
        return "来源 $source，正文 ${text.length} 字，$status\n" + clip(text, MAX_PAGE_CHARS)
    }

    private fun clip(value: String, limit: Int): String {
        if (value.length <= limit) return value
        var end = limit.coerceAtLeast(0)
        if (end > 0 && value[end - 1].isHighSurrogate()) end--
        return value.substring(0, end) + "…（后文已省略）"
    }

    private fun httpGet(url: String, call: AiCall, redirects: Int = 0): String {
        call.check()
        require(isPublicUrl(url)) { "只能读取公网网页" }
        val addresses = java.net.InetAddress.getAllByName(URL(url).host)
        require(addresses.isNotEmpty() && addresses.none { it.isAnyLocalAddress || it.isLoopbackAddress || it.isLinkLocalAddress ||
                it.isSiteLocalAddress || it.isMulticastAddress || it.address.size == 16 && it.address[0].toInt() and 0xfe == 0xfc }) { "只能读取公网网页" }
        val connection = URL(url).openConnection() as HttpURLConnection
        val detach = call.attach(AiCancellation { connection.disconnect() })
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.setRequestProperty("User-Agent", UA)
            connection.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9")
            connection.setRequestProperty("Accept-Encoding", "gzip")
            val code = connection.responseCode
            if (code in 300..399) {
                require(redirects < 5) { "网页重定向次数过多" }
                val next = URL(URL(url), connection.getHeaderField("Location") ?: error("网页重定向缺少地址")).toString()
                require(!url.startsWith("https://") || next.startsWith("https://")) { "网页地址不能降为 HTTP" }
                return httpGet(next, call, redirects + 1)
            }
            require(code in 200..299) { "HTTP $code" }
            return readBody(connection.inputStream, connection.contentEncoding, connection.contentType, check = call::check)
        } finally {
            detach()
            connection.disconnect()
        }
    }

    /** 读取响应正文，按声明解压并限制解压后的字节数。 */
    internal fun readBody(stream: InputStream, contentEncoding: String?, contentType: String?,
                          maxBytes: Int = MAX_BODY_BYTES, check: () -> Unit = {}): String {
        val input = if (contentEncoding.orEmpty().contains("gzip", ignoreCase = true)) GZIPInputStream(stream) else stream
        val output = ByteArrayOutputStream()
        input.use { source ->
            val buffer = ByteArray(8192)
            while (true) {
                check()
                val count = source.read(buffer)
                if (count < 0) break
                output.write(buffer, 0, count)
                require(output.size() <= maxBytes) { "网页内容过大" }
            }
        }
        val encoding = charsetHeader.find(contentType.orEmpty())?.groupValues?.get(1)
        val charset = encoding?.let { runCatching { Charset.forName(it) }.getOrNull() } ?: Charsets.UTF_8
        return String(output.toByteArray(), charset)
    }

    private fun htmlToText(html: String): String = html
            .replace(scriptStyle, " ")
            .replace(htmlComment, " ")
            .replace(lineBreak, "\n")
            .replace(anyTag, " ")
            .replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">")
            .replace("&quot;", "\"").replace("&#39;", "'").replace("&amp;", "&")
            .replace(horizontalSpace, " ")
            .replace(multiNewline, "\n")
            .trim()

    private fun isPublicUrl(url: String): Boolean = runCatching {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return@runCatching false
        val uri = java.net.URI(url)
        val host = uri.host.orEmpty().lowercase().removePrefix("[").removeSuffix("]")
        uri.rawUserInfo == null && host.isNotBlank() && host != "localhost" && host != "::1" && !host.endsWith(".local") &&
                !PRIVATE_HOST.containsMatchIn(host)
    }.getOrDefault(false)

    private val PRIVATE_HOST = Regex("^(127\\.|10\\.|192\\.168\\.|169\\.254\\.|172\\.(1[6-9]|2\\d|3[01])\\.|0\\.)")
}
