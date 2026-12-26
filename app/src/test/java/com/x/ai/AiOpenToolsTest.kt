package com.x.ai

import com.sun.net.httpserver.HttpServer
import com.x.api.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream

class AiOpenToolsTest {
    private fun serve(handler: (JsonObject) -> String, status: () -> Int = { 200 }, block: (String) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            try {
                val body = Json.parseToJsonElement(exchange.requestBody.readBytes().toString(Charsets.UTF_8)).jsonObject
                val bytes = handler(body).toByteArray()
                exchange.sendResponseHeaders(status(), bytes.size.toLong()); exchange.responseBody.use { it.write(bytes) }
            } finally { exchange.close() }
        }
        server.start()
        try { block("http://127.0.0.1:${server.address.port}/v1") } finally { server.stop(0) }
    }
    private fun registry(counter: AtomicInteger) = AiToolRegistry().apply {
        add("lookup", "lookup", AiToolRegistry.objectSchema(emptyMap())) { counter.incrementAndGet().toString() }
    }
    private fun toolReply(format: AiFormat, round: Int): String = if (format == AiFormat.CHAT)
        """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"c$round","type":"function","function":{"name":"lookup","arguments":"{}"}}]}}]}"""
    else """{"status":"completed","output":[{"type":"reasoning","id":"r$round","encrypted_content":"encrypted-$round"},{"type":"function_call","call_id":"c$round","name":"lookup","arguments":"{}"}]}"""
    private fun finalReply(format: AiFormat) = if (format == AiFormat.CHAT) """{"choices":[{"finish_reason":"stop","message":{"content":"完整答案"}}]}"""
        else """{"status":"completed","output":[{"type":"message","phase":"final_answer","content":[{"type":"output_text","text":"完整答案"}]}]}"""

    @Test fun `服务明确拒绝原生搜索时仅移除该声明并按模型短时记忆`() {
        val count = AtomicInteger()
        var now = 0L
        val support = AiSearchSupport { now }
        serve({ body ->
            val step = count.incrementAndGet()
            val schemas = body.getValue("tools").jsonArray
            assertEquals(step !in 2..3, schemas.any { it.jsonObject["type"] == JsonPrimitive("web_search") })
            assertTrue(schemas.toString().contains("read_url"))
            assertTrue(body["input"].toString().contains("input_image"))
            if (step == 1) """{"error":{"message":"Unsupported tool type: web_search"}}"""
            else finalReply(AiFormat.RESPONSES)
        }, status = { if (count.get() == 1) 400 else 200 }) { address ->
            fun ask(model: String) {
                val call = AiCall().apply { searchSupport = support }
                val text = call.generate(AiOptions(address, "key", model, AiFormat.RESPONSES), AiTask.REPLY, "识图",
                        images = listOf(byteArrayOf(1)), tools = true)
                assertEquals("完整答案", text)
            }
            ask("first")
            ask("first")
            ask("second")
            now += 600_000L
            ask("first")
        }
        assertEquals(5, count.get())
    }

    @Test fun `普通参数错误和鉴权失败不触发搜索降级`() {
        for (code in listOf(400, 401, 403)) {
            val count = AtomicInteger()
            serve({
                count.incrementAndGet()
                if (code == 400) """{"error":{"message":"invalid value for input_image"}}"""
                else """{"error":{"message":"web_search not supported"}}"""
            }, status = { code }) { address ->
                assertThrows(IllegalStateException::class.java) {
                    AiCall().generate(AiOptions(address, "key", "model", AiFormat.RESPONSES), AiTask.REPLY, "查询", tools = true)
                }
            }
            assertEquals(1, count.get())
        }
    }

    @Test fun `原生搜索后可继续生成媒体并按要求提供配文`() {
        val count = AtomicInteger()
        val media = AtomicInteger()
        val call = AiCall().apply {
            captionRequested = true
            hasMedia = { media.get() > 0 }
            toolRegistry = AiToolRegistry().apply {
                nativeSearch = true
                add("generate_image", "画图", AiToolRegistry.objectSchema(emptyMap()), media = true, once = true) {
                    media.incrementAndGet()
                    "画面已生成"
                }
            }
        }
        serve({ body ->
            val input = body.getValue("input").toString()
            when (count.incrementAndGet()) {
                1 -> {
                    assertTrue(body["tools"].toString().contains("web_search"))
                    """{"status":"completed","output":[{"type":"web_search_call","id":"ws_1","status":"completed","action":{"type":"search","query":"天气"}}]}"""
                }
                2 -> {
                    assertTrue(input.contains("ws_1"))
                    assertFalse(body["tools"].toString().contains("web_search"))
                    toolReply(AiFormat.RESPONSES, 1).replace("lookup", "generate_image")
                }
                else -> {
                    assertTrue(input.contains("ws_1") && input.contains("画面已生成"))
                    assertNull(body["tools"])
                    finalReply(AiFormat.RESPONSES)
                }
            }
        }) { address ->
            assertEquals("完整答案", call.generate(AiOptions(address, "key", "model", AiFormat.RESPONSES),
                    AiTask.REPLY, "查天气再画图并附上文案", tools = true))
        }
        assertEquals(3, count.get())
        assertEquals(1, media.get())
    }

    @Test fun `原生搜索和正文同轮完成时不再追加请求`() {
        val count = AtomicInteger()
        serve({
            count.incrementAndGet()
            """{"status":"completed","output":[{"type":"web_search_call","status":"completed","id":"ws_1"},{"type":"message","content":[{"type":"output_text","text":"查询完成"}]}]}"""
        }) { address ->
            assertEquals("查询完成", AiCall().generate(AiOptions(address, "key", "model", AiFormat.RESPONSES), AiTask.REPLY, "查询", tools = true))
        }
        assertEquals(1, count.get())
    }

    @Test fun `两种协议按需展开授权接口且不向模型提供停用接口`() {
        val enabled = listOf("天气查询", "公交线路", "快递查询", "股票价格", "电影推荐", "音乐搜索")
                .map { ApiProfile(name = it, aiTool = true) }
        val profiles = enabled + ApiProfile(name = "内部接口", aiTool = false) +
                ApiProfile(name = "停用接口", enabled = false, aiTool = true)
        val names = enabled.map(AiToolRegistry::apiName)
        for (format in AiFormat.entries) for (rounds in listOf(2, 4)) {
            val call = AiCall().apply { limits = ToolLimits(rounds = rounds) }
            val registry = AiToolRegistry()
            AiWebTools.register(registry, call)
            AiApiTools.register(registry, profiles, File("."), File("."), call, {}, request = "杭州天气") {}
            call.toolRegistry = registry
            val count = AtomicInteger()
            serve({ body ->
                val round = count.getAndIncrement()
                val schemas = body.getValue("tools").jsonArray
                val tools = schemas.filter { it.jsonObject["type"] == JsonPrimitive("function") }.map { (it.jsonObject["function"] ?: it).jsonObject.getValue("name").jsonPrimitive.content }
                assertFalse(schemas.toString().contains("内部接口") || schemas.toString().contains("停用接口"))
                assertTrue(tools.containsAll(listOf("read_url", names.first())))
                if (round == 0 && rounds > 2) {
                    assertTrue("load_api_tools" in tools)
                    assertTrue(names.drop(1).none { it in tools })
                    toolReply(format, round).replace("lookup", "load_api_tools")
                } else {
                    assertTrue(tools.containsAll(names))
                    assertFalse("load_api_tools" in tools)
                    finalReply(format)
                }
            }) { address ->
                assertEquals("完整答案", call.generate(AiOptions(address, "key", "model", format), AiTask.REPLY, "杭州天气", tools = true))
            }
            assertEquals(if (rounds == 2) 1 else 2, count.get())
        }
    }

    @Test fun `网页超限仅重发精简后的模型请求且不重复执行工具`() {
        for (format in AiFormat.entries) {
            val count = AtomicInteger()
            val reads = AtomicInteger()
            val call = AiCall().apply {
                toolRegistry = AiToolRegistry().apply {
                    add("read_url", "读取", AiToolRegistry.objectSchema(emptyMap())) {
                        reads.incrementAndGet()
                        "标题" + "长网页".repeat(2000) + "结论"
                    }
                }
            }
            serve({ body ->
                when (count.incrementAndGet()) {
                    1 -> toolReply(format, 0).replace("lookup", "read_url")
                    2 -> { assertTrue(body.toString().contains("长网页".repeat(2000))); "{}" }
                    else -> {
                        assertNull(body["tools"])
                        val text = body.toString()
                        assertTrue(text.contains("标题") && text.contains("结论") && text.contains("网页中段已省略"))
                        assertTrue(text.contains("请阅读") && text.contains("c0"))
                        assertFalse(text.contains("长网页".repeat(2000)))
                        finalReply(format)
                    }
                }
            }, status = { if (count.get() == 2) 413 else 200 }) { address ->
                assertEquals("完整答案", call.generate(AiOptions(address, "key", "model", format), AiTask.REPLY, "请阅读", tools = true))
            }
            assertEquals(1, reads.get())
            assertEquals(3, count.get())
        }
    }

    @Test fun `两种接口按独立对话角色传递已提交的问答`() {
        for (format in AiFormat.entries) {
            val call = AiCall().apply {
                replyTurns = listOf(AiReplyTurn("推荐两本书", "第一本小王子，第二本活着"))
                toolRegistry = registry(AtomicInteger())
            }
            serve({ body ->
                val chat = format == AiFormat.CHAT
                val rows = body.getValue(if (chat) "messages" else "input").jsonArray.takeLast(3)
                assertEquals(listOf("user", "assistant", "user"), rows.map { it.jsonObject.getValue("role").jsonPrimitive.content })
                assertEquals("推荐两本书", rows.first().jsonObject.getValue("content").jsonPrimitive.content)
                assertTrue(rows[1].toString().contains("小王子"))
                assertTrue(rows.last().toString().contains("选第二本"))
                finalReply(format)
            }) { address ->
                assertEquals("完整答案", call.generate(AiOptions(address, "key", "model", format), AiTask.REPLY, "选第二本", tools = true))
            }
        }
    }

    @Test fun `两种协议均可超过三轮工具且保留推理与调用输出`() {
        for (format in AiFormat.entries) {
            val count = AtomicInteger(); val executed = AtomicInteger()
            serve({ body ->
                val round = count.getAndIncrement()
                assertTrue(body["tools"]!!.jsonArray.isNotEmpty())
                if (round > 0 && format == AiFormat.RESPONSES) {
                    val items = body["input"]!!.jsonArray
                    assertTrue(items.any { (it as? JsonObject)?.get("encrypted_content") == JsonPrimitive("encrypted-0") })
                    assertTrue(items.any { (it as? JsonObject)?.get("type") == JsonPrimitive("function_call_output") })
                }
                if (round < 6) toolReply(format, round) else finalReply(format)
            }) { address ->
                val call = AiCall().apply { toolRegistry = registry(executed) }
                assertEquals("完整答案", call.generate(AiOptions(address, "key", "model", format), AiTask.REPLY, "问题", tools = true))
                assertEquals(6, executed.get()); assertEquals(7, count.get())
            }
        }
    }

    @Test fun `两种协议参数修正后仍可使用单次工具和最后一个配额`() {
        for (format in AiFormat.entries) {
            val count = AtomicInteger()
            val executed = AtomicInteger()
            val advertised = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
            serve({ body ->
                advertised.add("tools" in body)
                when (val round = count.getAndIncrement()) {
                    0 -> toolReply(format, round)
                    1 -> toolReply(format, round).replace("{}", JsonPrimitive("""{"ok":true}""").toString().removeSurrounding("\""))
                    else -> finalReply(format)
                }
            }) { address ->
                val call = AiCall().apply {
                    limits = ToolLimits(rounds = 3, calls = 1)
                    toolRegistry = AiToolRegistry().apply {
                        add("lookup", "lookup", AiToolRegistry.objectSchema(emptyMap()), once = true,
                                validate = { require(it["ok"] == JsonPrimitive(true)) }) {
                            executed.incrementAndGet().toString()
                        }
                    }
                }
                assertEquals("完整答案", call.generate(AiOptions(address, "key", "model", format), AiTask.REPLY, "问题", tools = true))
                assertEquals(listOf(true, true, false), advertised)
                assertEquals(1, executed.get())
            }
        }
    }

    @Test fun `仅短暂故障允许文本重试`() {
        assertTrue(retryableTextRequest(java.net.SocketTimeoutException()))
        assertTrue(retryableTextRequest(IllegalStateException("模型请求失败（HTTP 503）")))
        assertTrue(retryableTextRequest(IllegalStateException("接口请求过于频繁或额度不足（HTTP 429）")))
        assertFalse(retryableTextRequest(IllegalStateException("模型请求失败（HTTP 400）：HTTP 500")))
    }

    @Test fun `最后一轮保留给答案且不执行额外工具`() {
        for (format in AiFormat.entries) {
            val count = AtomicInteger()
            val executed = AtomicInteger()
            val call = AiCall().apply {
                limits = ToolLimits(rounds = 2)
                toolRegistry = registry(executed)
            }
            serve({ body ->
                if (count.getAndIncrement() == 0) toolReply(format, 0) else {
                    assertNull(body["tools"])
                    toolReply(format, 1)
                }
            }) { address ->
                val failure = runCatching {
                    call.generate(AiOptions(address, "key", "model", format), AiTask.REPLY, "查询", tools = true)
                }.exceptionOrNull()
                assertTrue(failure?.message.orEmpty().contains("上限"))
            }
            assertEquals(1, executed.get())
            assertEquals(2, count.get())
        }
    }

    @Test fun `工具调用超过轮数上限时停止继续请求`() {
        val count = AtomicInteger()
        serve({ body ->
            count.incrementAndGet()
            toolReply(AiFormat.CHAT, 0)
        }) { address ->
            val call = AiCall().apply { toolRegistry = registry(AtomicInteger()) }
            val error = runCatching {
                call.generate(AiOptions(address, "key", "model"), AiTask.REPLY, "问题", tools = true)
            }.exceptionOrNull()
            assertTrue(error?.message.orEmpty().contains("上限"))
            assertEquals(AiCall.MAX_TOOL_ROUNDS, count.get())
        }
    }

    @Test fun `同一响应中的联网工具并行执行并按调用顺序回填`() {
        val count = AtomicInteger()
        val bothStarted = CountDownLatch(2)
        val tools = AiToolRegistry().apply {
            add("lookup_public", "search", AiToolRegistry.objectSchema(emptyMap()), parallel = true) {
                bothStarted.countDown()
                check(bothStarted.await(2, TimeUnit.SECONDS)) { "search tool did not run concurrently" }
                "search result"
            }
            add("read_url", "read", AiToolRegistry.objectSchema(emptyMap()), parallel = true) {
                bothStarted.countDown()
                check(bothStarted.await(2, TimeUnit.SECONDS)) { "read tool did not run concurrently" }
                "read result"
            }
        }
        serve({ body ->
            val round = count.getAndIncrement()
            if (round == 0) {
                val calls = body["tools"]!!.jsonArray
                assertTrue(calls.any { it.toString().contains("lookup_public") })
                assertTrue(calls.any { it.toString().contains("read_url") })
                """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"s","type":"function","function":{"name":"lookup_public","arguments":"{}"}},{"id":"r","type":"function","function":{"name":"read_url","arguments":"{}"}}]}}]}"""
            } else {
                val results = body["messages"]!!.jsonArray.mapNotNull { it as? JsonObject }
                        .filter { it["role"] == JsonPrimitive("tool") }.map { it["content"]!!.jsonPrimitive.content }
                assertEquals(listOf("search result", "read result"), results)
                finalReply(AiFormat.CHAT)
            }
        }) { address ->
            val call = AiCall().apply { toolRegistry = tools }
            assertEquals("完整答案", call.generate(AiOptions(address, "key", "model"), AiTask.REPLY, "问题", tools = true))
            assertEquals(2, count.get())
        }
    }

    @Test fun `同一轮重复工具调用只执行一次并回填同一结果`() {
        val executed = AtomicInteger()
        val tools = AiToolRegistry().apply {
            add("lookup", "lookup", AiToolRegistry.objectSchema(emptyMap())) { executed.incrementAndGet().toString() }
        }
        val count = AtomicInteger()
        serve({ body ->
            val round = count.getAndIncrement()
            if (round == 0) {
                """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"a","type":"function","function":{"name":"lookup","arguments":"{\"a\":1,\"b\":2}"}},{"id":"b","type":"function","function":{"name":"lookup","arguments":"{ \"b\":2, \"a\":1 }"}}]}}]}"""
            } else {
                val results = body["messages"]!!.jsonArray.mapNotNull { it as? JsonObject }
                        .filter { it["role"] == JsonPrimitive("tool") }.map { it["content"]!!.jsonPrimitive.content }
                assertEquals(listOf("1", "1"), results)
                finalReply(AiFormat.CHAT)
            }
        }) { address ->
            val call = AiCall().apply { toolRegistry = tools }
            assertEquals("完整答案", call.generate(AiOptions(address, "key", "model"), AiTask.REPLY, "问题", tools = true))
        }
        assertEquals(1, executed.get())
        assertEquals(2, count.get())
    }

    @Test fun `只读GET接口工具并行调用而写接口不参与并行`() {
        val arrived = CountDownLatch(2)
        val concurrent = java.util.concurrent.atomic.AtomicBoolean(true)
        val api = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val apiWorkers = java.util.concurrent.Executors.newCachedThreadPool { Thread(it, "api-test").apply { isDaemon = true } }
        api.executor = apiWorkers
        api.createContext("/") { exchange ->
            try {
                assertEquals("GET", exchange.requestMethod)
                arrived.countDown()
                if (!arrived.await(2, TimeUnit.SECONDS)) concurrent.set(false)
                val body = when (exchange.requestURI.path) { "/a" -> "A-OK"; else -> "B-OK" }
                val bytes = body.toByteArray()
                exchange.responseHeaders.add("Content-Type", "text/plain")
                exchange.sendResponseHeaders(200, bytes.size.toLong()); exchange.responseBody.use { it.write(bytes) }
            } finally { exchange.close() }
        }
        api.start()
        val root = java.nio.file.Files.createTempDirectory("api-tool-parallel").toFile()
        try {
            val base = "http://127.0.0.1:${api.address.port}"
            val profileA = ApiProfile(id = "get-a", name = "接口A", address = "$base/a", method = ApiMethod.GET, aiTool = true)
            val profileB = ApiProfile(id = "get-b", name = "接口B", address = "$base/b", method = ApiMethod.GET, aiTool = true)
            val call = AiCall()
            val registry = AiToolRegistry()
            AiApiTools.register(registry, listOf(profileA, profileB), root, File(root, "files"), call, {}) {}
            assertTrue(registry.isParallel(AiToolRegistry.apiName(profileA)))
            val post = profileA.copy(id = "post", name = "写接口", method = ApiMethod.JSON)
            val postRegistry = AiToolRegistry()
            AiApiTools.register(postRegistry, listOf(post), root, File(root, "files"), call, {}) {}
            assertFalse(postRegistry.isParallel(AiToolRegistry.apiName(post)))
            call.toolRegistry = registry
            val count = AtomicInteger()
            serve({ body ->
                val round = count.getAndIncrement()
                if (round == 0) {
                    val nameA = AiToolRegistry.apiName(profileA); val nameB = AiToolRegistry.apiName(profileB)
                    """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"a","type":"function","function":{"name":"$nameA","arguments":"{}"}},{"id":"b","type":"function","function":{"name":"$nameB","arguments":"{}"}}]}}]}"""
                } else {
                    val results = body["messages"]!!.jsonArray.mapNotNull { it as? JsonObject }
                            .filter { it["role"] == JsonPrimitive("tool") }.map { it["content"]!!.jsonPrimitive.content }
                    assertTrue(results[0].contains("A-OK")); assertTrue(results[1].contains("B-OK"))
                    finalReply(AiFormat.CHAT)
                }
            }) { address ->
                assertEquals("完整答案", call.generate(AiOptions(address, "key", "model"), AiTask.REPLY, "问题", tools = true))
            }
            assertTrue("只读 GET 接口未并行", concurrent.get())
            assertEquals(2, count.get())
        } finally { api.stop(0); apiWorkers.shutdownNow(); root.deleteRecursively() }
    }

    @Test fun `流式Responses正文增量按累计文本回调`() {
        val deltas = ArrayList<String>()
        val stream = """data: {"type":"response.output_text.delta","delta":"你"}

data: {"type":"response.output_text.delta","delta":"好"}

data: {"type":"response.completed","response":{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"你好"}]}]}}

"""
        val result = AiStreamResponse.read(stream.reader().buffered(), AiFormat.RESPONSES, deltas::add) {}
        assertEquals(listOf("你", "你好"), deltas)
        assertEquals("你好", result["output"]!!.jsonArray[0].jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content)
    }

    @Test fun `两种协议传入真实图片字节并在工具后续请求中保留`() {
        val bytes = byteArrayOf(1, 2, 3, 4, 5)
        val expected = "data:image/jpeg;base64," + java.util.Base64.getEncoder().encodeToString(bytes)
        for (format in AiFormat.entries) {
            val count = AtomicInteger()
            serve({ body ->
                val messages = if (format == AiFormat.CHAT) body["messages"]!!.jsonArray else body["input"]!!.jsonArray
                val user = messages.mapNotNull { it as? JsonObject }.first { it["role"] == JsonPrimitive("user") }
                val images = user["content"]!!.jsonArray.map { it.jsonObject }
                val url = if (format == AiFormat.CHAT) images.single { it["type"] == JsonPrimitive("image_url") }["image_url"]!!.jsonObject["url"]
                        else images.single { it["type"] == JsonPrimitive("input_image") }["image_url"]
                assertEquals(expected, url!!.jsonPrimitive.content)
                val round = count.getAndIncrement()
                if (round == 0) toolReply(format, round) else finalReply(format)
            }) { address ->
                val call = AiCall().apply { toolRegistry = registry(AtomicInteger()) }
                assertEquals("完整答案", call.generate(AiOptions(address, "key", "model", format), AiTask.REPLY,
                        "识别图片", images = listOf(bytes), tools = true))
                assertEquals(2, count.get())
            }
        }
    }

    @Test fun `工具枚举按类型匹配并保留接口选项原值`() {
        val option = ApiParameter(name = "size", source = ApiSource.INPUT, type = ApiType.INTEGER,
                choices = listOf(ApiChoice("01", "小"), ApiChoice("2", "大")))
        val profile = ApiProfile(parameters = listOf(option))
        val schema = AiToolRegistry.apiSchema(profile)["properties"]!!.jsonObject["p0"]!!.jsonObject
        assertTrue(schema["description"]!!.jsonPrimitive.content.contains("小"))
        assertEquals("[1,2]", schema["enum"].toString())
        assertEquals(mapOf(option.id to "01"), AiToolRegistry.apiInputs(profile, buildJsonObject { put("p0", 1) }))
        assertThrows(IllegalArgumentException::class.java) {
            AiToolRegistry.apiInputs(profile, buildJsonObject { put("p0", 3) })
        }
    }

    @Test fun `通用API只声明动态参数且不暴露固定值密钥`() {
        val dynamic = ApiParameter(name = "body.voice", type = ApiType.INTEGER, source = ApiSource.INPUT)
        val profile = ApiProfile(id = "p", address = "https://example.test", parameters = listOf(
                ApiParameter(name = "Authorization", location = ApiLocation.HEADER, value = "private-key", secret = true), dynamic))
        val schema = AiToolRegistry.apiSchema(profile).toString()
        assertTrue(schema.contains("body.voice")); assertFalse(schema.contains("必填"))
        assertFalse(schema.contains("private-key")); assertFalse(schema.contains("Authorization"))
        assertEquals(0, AiToolRegistry.apiSchema(profile)["required"]!!.jsonArray.size)
        val values = AiToolRegistry.apiInputs(profile, buildJsonObject { put("p0", 12) })
        assertEquals(mapOf(dynamic.id to "12"), values)
        assertThrows(IllegalArgumentException::class.java) { AiToolRegistry.apiInputs(profile, buildJsonObject { put("p1", "override-key") }) }
        assertTrue(AiToolRegistry.apiInputs(profile, buildJsonObject {}).isEmpty())
        assertTrue(AiToolRegistry.apiInputs(profile, buildJsonObject { put("p0", " ") }).isEmpty())
        assertThrows(IllegalStateException::class.java) { AiToolRegistry.apiInputs(profile, buildJsonObject { put("p0", "no-number") }) }
    }

    @Test fun `语音生成提交文本并接收二进制音频`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            try {
                assertEquals("/v1/audio/speech", exchange.requestURI.path)
                assertEquals("Bearer key", exchange.requestHeaders.getFirst("Authorization"))
                val body = Json.parseToJsonElement(exchange.requestBody.readBytes().toString(Charsets.UTF_8)).jsonObject
                assertEquals("你好", body["input"]!!.jsonPrimitive.content)
                assertEquals("wav", body["response_format"]!!.jsonPrimitive.content)
                assertFalse(body.containsKey("model"))
                val bytes = byteArrayOf(82, 73, 70, 70, 1, 2, 3, 4)
                exchange.responseHeaders.add("Content-Type", "audio/wav")
                exchange.sendResponseHeaders(200, bytes.size.toLong()); exchange.responseBody.use { it.write(bytes) }
            } finally { exchange.close() }
        }
        server.start()
        try {
            val options = AiOptions("http://127.0.0.1:${server.address.port}/v1", "key", "")
            assertArrayEquals(byteArrayOf(82, 73, 70, 70, 1, 2, 3, 4), AiCall().generateSpeech(options, " 你好 "))
        } finally { server.stop(0) }
    }

    @Test fun `语音接口JSON错误不回显密钥`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            try {
                val bytes = """{"error":{"message":"tts disabled secret-key"}}""".toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, bytes.size.toLong()); exchange.responseBody.use { it.write(bytes) }
            } finally { exchange.close() }
        }
        server.start()
        try {
            val options = AiOptions("http://127.0.0.1:${server.address.port}/v1", "secret-key", "tts")
            val error = runCatching { AiCall().generateSpeech(options, "你好") }.exceptionOrNull()
            assertTrue(error?.message.orEmpty().contains("语音接口返回错误"))
            assertTrue(error?.message.orEmpty().contains("tts disabled"))
            assertFalse(error?.message.orEmpty().contains("secret-key"))
        } finally { server.stop(0) }
    }

    @Test fun `视频任务提交轮询完成并下载成品`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val paths = mutableListOf<String>()
        server.createContext("/") { exchange ->
            try {
                paths += "${exchange.requestMethod} ${exchange.requestURI.path}"
                assertEquals("Bearer key", exchange.requestHeaders.getFirst("Authorization"))
                val path = exchange.requestURI.path
                when {
                    exchange.requestMethod == "POST" && path == "/v1/videos/generations" -> {
                        val body = Json.parseToJsonElement(exchange.requestBody.readBytes().toString(Charsets.UTF_8)).jsonObject
                        assertEquals("video-model", body["model"]!!.jsonPrimitive.content)
                        assertEquals("小猫奔跑", body["prompt"]!!.jsonPrimitive.content)
                        assertFalse(body["wait"]!!.jsonPrimitive.boolean)
                        val bytes = """{"id":"task-1","status":"queued"}""".toByteArray()
                        exchange.responseHeaders.add("Content-Type", "application/json")
                        exchange.sendResponseHeaders(200, bytes.size.toLong()); exchange.responseBody.use { it.write(bytes) }
                    }
                    path == "/v1/videos/task-1" -> {
                        val bytes = """{"id":"task-1","status":"completed"}""".toByteArray()
                        exchange.responseHeaders.add("Content-Type", "application/json")
                        exchange.sendResponseHeaders(200, bytes.size.toLong()); exchange.responseBody.use { it.write(bytes) }
                    }
                    path == "/v1/videos/task-1/content" -> {
                        val bytes = byteArrayOf(0, 0, 0, 24, 102, 116, 121, 112)
                        exchange.responseHeaders.add("Content-Type", "video/mp4")
                        exchange.sendResponseHeaders(200, bytes.size.toLong()); exchange.responseBody.use { it.write(bytes) }
                    }
                    else -> exchange.sendResponseHeaders(404, -1)
                }
            } finally { exchange.close() }
        }
        server.start()
        try {
            val options = AiOptions("http://127.0.0.1:${server.address.port}/v1", "key", "video-model")
            assertArrayEquals(byteArrayOf(0, 0, 0, 24, 102, 116, 121, 112), AiCall().generateVideo(options, "小猫奔跑"))
            assertEquals(listOf("POST /v1/videos/generations", "GET /v1/videos/task-1", "GET /v1/videos/task-1/content"), paths)
        } finally { server.stop(0) }
    }

    @Test fun `视频任务状态失败时报告错误`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            try {
                val bytes = """{"id":"task-2","status":"failed","error":{"message":"policy blocked"}}""".toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, bytes.size.toLong()); exchange.responseBody.use { it.write(bytes) }
            } finally { exchange.close() }
        }
        server.start()
        try {
            val options = AiOptions("http://127.0.0.1:${server.address.port}/v1", "secret-key", "video-model")
            val error = runCatching { AiCall().generateVideo(options, "画面") }.exceptionOrNull()
            assertTrue(error?.message.orEmpty().contains("视频生成失败"))
            assertTrue(error?.message.orEmpty().contains("policy blocked"))
            assertFalse(error?.message.orEmpty().contains("secret-key"))
        } finally { server.stop(0) }
    }

    @Test fun `视频成品可从返回地址下载`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            try {
                val path = exchange.requestURI.path
                when {
                    path == "/v1/videos/generations" -> {
                        val host = exchange.requestHeaders.getFirst("Host")
                        val bytes = """{"id":"task-3","status":"completed","data":[{"url":"http://$host/files/v.mp4"}]}""".toByteArray()
                        exchange.responseHeaders.add("Content-Type", "application/json")
                        exchange.sendResponseHeaders(200, bytes.size.toLong()); exchange.responseBody.use { it.write(bytes) }
                    }
                    path == "/v1/videos/task-3/content" -> exchange.sendResponseHeaders(404, -1)
                    path == "/files/v.mp4" -> {
                        val bytes = byteArrayOf(9, 8, 7)
                        exchange.responseHeaders.add("Content-Type", "video/mp4")
                        exchange.sendResponseHeaders(200, bytes.size.toLong()); exchange.responseBody.use { it.write(bytes) }
                    }
                    else -> exchange.sendResponseHeaders(404, -1)
                }
            } finally { exchange.close() }
        }
        server.start()
        try {
            val options = AiOptions("http://127.0.0.1:${server.address.port}/v1", "key", "video-model")
            assertArrayEquals(byteArrayOf(9, 8, 7), AiCall().generateVideo(options, "画面"))
        } finally { server.stop(0) }
    }

    @Test fun `单轮工具数量超过上限时其余调用返回错误`() {
        val executed = AtomicInteger()
        val tools = AiToolRegistry().apply {
            add("lookup", "lookup", AiToolRegistry.objectSchema(mapOf("n" to AiToolRegistry.string("序号")))) {
                executed.incrementAndGet().toString()
            }
        }
        val count = AtomicInteger()
        serve({ body ->
            val round = count.getAndIncrement()
            if (round == 0) {
                val calls = (1..5).joinToString(",") { index ->
                    """{"id":"c$index","type":"function","function":{"name":"lookup","arguments":"{\"n\":\"$index\"}"}}"""
                }
                """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[$calls]}}]}"""
            } else {
                val results = body["messages"]!!.jsonArray.mapNotNull { it as? JsonObject }
                        .filter { it["role"] == JsonPrimitive("tool") }.map { it["content"]!!.jsonPrimitive.content }
                assertEquals(listOf("1", "2", "3", "4"), results.take(4))
                assertTrue(results[4].contains("单轮工具调用超过上限"))
                finalReply(AiFormat.CHAT)
            }
        }) { address ->
            val call = AiCall().apply { toolRegistry = tools }
            assertEquals("完整答案", call.generate(AiOptions(address, "key", "model"), AiTask.REPLY, "问题", tools = true))
        }
        assertEquals(AiCall.MAX_TOOL_CALLS_PER_ROUND, executed.get())
    }

    @Test fun `媒体工具每条回复只执行一次且媒体生成次数受限`() {
        val executed = AtomicInteger()
        val tools = AiToolRegistry().apply {
            listOf("shot", "voice", "clip").forEach { name ->
                add(name, name, AiToolRegistry.objectSchema(mapOf("n" to AiToolRegistry.string("序号"))),
                        media = true, once = true) {
                    executed.incrementAndGet()
                    "ok-${it["n"]!!.jsonPrimitive.content}"
                }
            }
        }
        val count = AtomicInteger()
        serve({ body ->
            val round = count.getAndIncrement()
            if (round == 0) {
                val calls = listOf("shot" to "1", "shot" to "2", "voice" to "1", "clip" to "1").joinToString(",") { (name, n) ->
                    """{"id":"$name$n","type":"function","function":{"name":"$name","arguments":"{\"n\":\"$n\"}"}}"""
                }
                """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[$calls]}}]}"""
            } else {
                val results = body["messages"]!!.jsonArray.mapNotNull { it as? JsonObject }
                        .filter { it["role"] == JsonPrimitive("tool") }.map { it["content"]!!.jsonPrimitive.content }
                assertEquals("ok-1", results[0])
                assertTrue(results[1].contains("只能调用一次"))
                assertEquals("ok-1", results[2])
                assertTrue(results[3].contains("媒体生成次数已达上限"))
                finalReply(AiFormat.CHAT)
            }
        }) { address ->
            val call = AiCall().apply { toolRegistry = tools }
            assertEquals("完整答案", call.generate(AiOptions(address, "key", "model"), AiTask.REPLY, "问题", tools = true))
        }
        assertEquals(AiCall.MAX_MEDIA_TOOL_CALLS, executed.get())
    }

    @Test fun `两种协议媒体就绪后仅在要求配文时继续生成`() {
        for (format in AiFormat.entries) for (caption in listOf(false, true)) {
            val count = AtomicInteger()
            val delivered = AtomicInteger()
            val call = AiCall().apply {
                captionRequested = caption
                mediaOutput = { _, _ -> delivered.incrementAndGet() }
                hasMedia = { delivered.get() > 0 }
                toolRegistry = AiToolRegistry().apply {
                    add("lookup", "生成语音", AiToolRegistry.objectSchema(emptyMap()), media = true, once = true) {
                        emitMedia(byteArrayOf(1, 2), "audio/wav")
                        "已生成"
                    }
                }
            }
            serve({ if (count.getAndIncrement() == 0) toolReply(format, 0) else finalReply(format) }) { address ->
                val result = call.generate(AiOptions(address, "key", "model", format), AiTask.REPLY, "朗读", tools = true)
                assertEquals(if (caption) "完整答案" else AiCall.MEDIA_ONLY, result)
            }
            assertEquals(1, delivered.get())
            assertEquals(if (caption) 2 else 1, count.get())
        }
    }

    @Test fun `相同联网查询跨轮复用并停止提供工具`() {
        for (format in AiFormat.entries) {
            val count = AtomicInteger()
            val executed = AtomicInteger()
            val call = AiCall().apply {
                toolRegistry = AiToolRegistry().apply {
                    add("read_url", "读取", AiToolRegistry.objectSchema(emptyMap())) { executed.incrementAndGet().toString() }
                }
            }
            serve({ body ->
                val round = count.getAndIncrement()
                if (round < 2) toolReply(format, round).replace("lookup", "read_url")
                else {
                    assertNull(body["tools"])
                    finalReply(format)
                }
            }) { address ->
                assertEquals("完整答案", call.generate(AiOptions(address, "key", "model", format), AiTask.REPLY, "查询", tools = true))
            }
            assertEquals(1, executed.get())
            assertEquals(3, count.get())
        }
    }

    @Test fun `工具参数日志不记录字段名称和内容`() {
        val secret = "sk-secret-value-123"
        val prompt = "很长的私密正文".repeat(10)
        val log = AiToolLog.arguments(buildJsonObject {
            put("api_key", secret)
            put("prompt", prompt)
            put("url", "https://example.com/private?token=abc")
        }.toString())
        assertFalse(log.contains(secret))
        assertFalse(log.contains("api_key"))
        assertFalse(log.contains("私密正文"))
        assertTrue(log.contains("(70字)"))
        assertTrue(log.contains("[接口地址]"))
        assertFalse(log.contains("example.com"))
        assertTrue(log.length <= 200)
    }

    @Test fun `媒体回复按账号会话消息隔离且旧清理不能删除新结果`() {
        val root = java.nio.file.Files.createTempDirectory("ai-media").toFile()
        try {
            val cache = AiReplyMedia(); val key = AiReplyMedia.Key("owner", "friend", 1)
            fun bundle(name: String) = AiReplyMedia.Bundle(File(root, name).apply { mkdirs() }, emptyList(), null)
            val old = cache.publish(key, bundle("old"))
            val current = bundle("new"); cache.publish(key, current); old.cancel()
            assertNull(cache.take(key.copy(owner = "another")))
            assertNull(cache.take(key.copy(message = 2)))
            assertSame(current, cache.take(key)); assertTrue(current.directory.exists())
        } finally { root.deleteRecursively() }
    }

    @Test fun `流式工具参数跨分片完整拼接且提前断流拒绝发送`() {
        val stream = """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c1","type":"function","function":{"name":"lookup","arguments":"{\"a\":"}}]}}]}

data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"1}"}}]},"finish_reason":"tool_calls"}]}

data: [DONE]

"""
        val result = AiStreamResponse.read(stream.reader().buffered(), AiFormat.CHAT) {}
        assertEquals("{\"a\":1}", result["choices"]!!.jsonArray[0].jsonObject["message"]!!.jsonObject["tool_calls"]!!.jsonArray[0].jsonObject["function"]!!.jsonObject["arguments"]!!.jsonPrimitive.content)
        assertThrows(IllegalArgumentException::class.java) { AiStreamResponse.read("data: {\"choices\":[{\"delta\":{\"content\":\"半条\"}}]}\n\n".reader().buffered(), AiFormat.CHAT) {} }
    }

    @Test fun `图片及引用消息按原始身份核对而非改写后的提示`() {
        for (type in listOf(1, 3, 49)) {
            val target = AiReplyTarget(10, 1_234_000, "member", "模型看到的文字", type, rawContent = "member:\n原始内容")
            assertTrue(target.matches(1_234_010, type, false, "member:\n原始内容", true))
            assertFalse(target.matches(1_234_010, type, true, "member:\n原始内容", true))
            assertFalse(target.matches(1_234_010, type + 1, false, "member:\n原始内容", true))
            assertFalse(target.matches(1_234_010, type, false, "编辑后的内容", true))
        }
    }

    @Test fun `原生搜索仅由Responses提供且两种协议都能读取链接`() {
        val registry = AiToolRegistry().apply { AiWebTools.register(this, AiCall()) }
        for (format in AiFormat.entries) {
            val schema = registry.schema(format)
            assertEquals(format == AiFormat.RESPONSES, schema.any { it.jsonObject["type"] == JsonPrimitive("web_search") })
            assertTrue(schema.toString().contains("read_url"))
        }
    }

    @Test fun `无效网页不作为已核实的资料`() {
        for (page in listOf("[]", "{}", "<title>404 Not Found</title>错误", "Please enable JavaScript to run this app.")) {
            assertThrows(IllegalArgumentException::class.java) { AiWebTools.pageText("example.org", page) }
        }
        assertTrue(AiWebTools.pageText("example.org", "气温为 0°C").contains("0°C"))
    }

    @Test fun `网页正文优先文章区且拦截登录和空页面`() {
        val page = AiWebTools.pageText("example.com", "<nav>导航</nav><article>正文</article>")
        assertTrue(page.contains("example.com") && page.contains("正文") && !page.contains("导航"))
        assertTrue(AiWebTools.pageText("example.org", "甲".repeat(12001)).contains("已截断"))
        assertThrows(IllegalArgumentException::class.java) { AiWebTools.pageText("example.org", "<title>请先登录</title>") }
        assertThrows(IllegalArgumentException::class.java) { AiWebTools.pageText("example.org", "<script>onlyCode()</script>") }
    }

    @Test fun `卡片缺少信息时仅使用匹配的歌曲资料`() {
        val meta = ApiCard("甲", "歌手", "", coverUrl = "cover")
        assertEquals("", AiApiTools.merge(ApiCard("乙", "", "url"), meta, "接口").coverUrl)
        assertEquals("", AiApiTools.merge(ApiCard("甲", "另一个人", "url"), meta, "接口").coverUrl)
        assertEquals("cover", AiApiTools.merge(ApiCard("接口", "", "url"), meta, "接口").coverUrl)
    }

    @Test fun `网页读取解压压缩响应并限制解压后的正文大小`() {
        val text = "<html><body>" + "公众号文章正文".repeat(200) + "</body></html>"
        val compressed = ByteArrayOutputStream().also { out ->
            GZIPOutputStream(out).use { it.write(text.toByteArray(Charsets.UTF_8)) }
        }.toByteArray()
        assertEquals(text, AiWebTools.readBody(ByteArrayInputStream(compressed), "gzip", "text/html; charset=utf-8"))
        assertThrows(IllegalArgumentException::class.java) {
            AiWebTools.readBody(ByteArrayInputStream(compressed), "gzip", "text/html; charset=utf-8", maxBytes = 64)
        }
    }

    @Test fun `通用API工具实际提交动态参数并在回填时隐藏密钥`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val root = java.nio.file.Files.createTempDirectory("api-tool").toFile()
        val requests = AtomicInteger()
        server.createContext("/") { exchange ->
            try {
                requests.incrementAndGet()
                assertEquals("local-secret", exchange.requestHeaders.getFirst("X-Key"))
                val body = Json.parseToJsonElement(exchange.requestBody.readBytes().toString(Charsets.UTF_8)).jsonObject
                assertEquals("用户问题", body["question"]!!.jsonPrimitive.content)
                val bytes = """{"code":0,"data":"查询结果 local-secret"}""".toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, bytes.size.toLong()); exchange.responseBody.use { it.write(bytes) }
            } finally { exchange.close() }
        }
        server.start()
        try {
            val profile = ApiProfile(id = "lookup", name = "查询", address = "http://127.0.0.1:${server.address.port}", method = ApiMethod.JSON,
                    aiTool = true, parameters = listOf(ApiParameter(name = "X-Key", value = "local-secret", secret = true, location = ApiLocation.HEADER),
                            ApiParameter(name = "question", source = ApiSource.INPUT, location = ApiLocation.BODY)))
            val call = AiCall(); val registry = AiToolRegistry()
            AiApiTools.register(registry, listOf(profile), root, File(root, "files"), call, {}) { error("不应返回媒体") }
            val result = registry.run(AiToolRegistry.apiName(profile), "{\"p0\":\"用户问题\"}")
            assertTrue(result.contains("查询结果")); assertFalse(result.contains("local-secret")); assertEquals(1, requests.get())
            call.cancel()
            assertThrows(java.util.concurrent.CancellationException::class.java) { registry.run(AiToolRegistry.apiName(profile), "{}") }
            assertEquals(1, requests.get())
        } finally { server.stop(0); root.deleteRecursively() }
    }

    @Test fun `生图保留所有返回图片且不强塞旧模型参数`() {
        serve({ body ->
            assertFalse(body.containsKey("response_format"))
            """{"data":[{"b64_json":"AQI="},{"b64_json":"AwQ="}]}"""
        }) { address ->
            val images = AiCall().generateImages(AiOptions(address, "key", "new-image-model"), "画面")
            assertEquals(2, images.size); assertArrayEquals(byteArrayOf(1, 2), images[0]); assertArrayEquals(byteArrayOf(3, 4), images[1])
        }
    }

    @Test fun `Responses图片优先使用image_generation工具而不是图片模型端点`() {
        serve({ body ->
            assertEquals("model", "model".let { body[it]!!.jsonPrimitive.content })
            assertTrue(body["tools"]!!.jsonArray.any { it.jsonObject["type"]?.jsonPrimitive?.content == "image_generation" })
            assertEquals("image_generation", body["tool_choice"]!!.jsonObject["type"]!!.jsonPrimitive.content)
            assertFalse(body["stream"]!!.jsonPrimitive.boolean)
            "{\"status\":\"completed\",\"output\":[{\"type\":\"image_generation_call\",\"status\":\"completed\",\"result\":\"AQI=\"}]}"
        }) { address ->
            val images = AiCall().generateImages(AiOptions(address, "key", "model", AiFormat.RESPONSES), "画面")
            assertEquals(1, images.size); assertArrayEquals(byteArrayOf(1, 2), images.single())
        }
    }

    @Test fun `聊天响应中的音频不再作为媒体生成结果交付`() {
        val audioReply = """{"choices":[{"finish_reason":"stop","message":{"content":"文字回复","audio":{"data":"AQI=","transcript":"语音正文"}}}]}"""
        serve({ audioReply }) { address ->
            val delivered = ArrayList<String>()
            val call = AiCall().apply { mediaOutput = { _, mime -> delivered.add(mime) } }
            assertEquals("文字回复", call.generate(AiOptions(address, model = "model"), AiTask.REPLY, "提问"))
            assertTrue(delivered.isEmpty())
        }
    }

    @Test fun `HTTP流式Responses只发送完成事件中的最终正文`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            try {
                val bytes = ("data: {\"type\":\"response.output_text.delta\",\"delta\":\"半条\"}\n\n" +
                        "data: {\"type\":\"response.completed\",\"response\":" + finalReply(AiFormat.RESPONSES) + "}\n\n").toByteArray()
                exchange.responseHeaders.add("Content-Type", "text/event-stream")
                exchange.sendResponseHeaders(200, bytes.size.toLong()); exchange.responseBody.use { it.write(bytes) }
            } finally { exchange.close() }
        }
        server.start()
        try {
            val options = AiOptions("http://127.0.0.1:${server.address.port}/v1", "key", "model", AiFormat.RESPONSES)
            assertEquals("完整答案", AiCall().generate(options, AiTask.REPLY, "问题"))
        } finally { server.stop(0) }
    }

    @Test fun `配文阶段拒绝模型自行追加已隐藏的媒体工具`() {
        for (format in AiFormat.entries) {
            val count = AtomicInteger()
            val media = AtomicInteger()
            val call = AiCall().apply {
                captionRequested = true
                hasMedia = { media.get() > 0 }
                toolRegistry = AiToolRegistry().apply {
                    for (name in listOf("picture", "voice")) {
                        add(name, "媒体", AiToolRegistry.objectSchema(emptyMap()), media = true, once = true) {
                            media.incrementAndGet()
                            "已生成"
                        }
                    }
                }
            }
            serve({ body ->
                when (val round = count.getAndIncrement()) {
                    0 -> toolReply(format, round).replace("lookup", "picture")
                    1 -> {
                        assertNull(body["tools"])
                        toolReply(format, round).replace("lookup", "voice")
                    }
                    else -> {
                        assertTrue(body.toString().contains("当前轮未提供"))
                        finalReply(format)
                    }
                }
            }) { address ->
                assertEquals("完整答案", call.generate(AiOptions(address, "key", "model", format), AiTask.REPLY, "画图并配文", tools = true))
            }
            assertEquals(1, media.get())
            assertEquals(3, count.get())
        }
    }
}
