package com.x.api

import org.junit.Assert.*
import org.junit.Test

class ApiTriggerTest {
    private fun profile(trigger: ApiTriggerMode = ApiTriggerMode.KEYWORD, keywords: List<String> = listOf("翻译"),
                        talkers: List<String> = listOf("wxid_a"), enabled: Boolean = true,
                        parameters: List<ApiParameter> = emptyList()) =
            ApiProfile(name = "测试", address = "https://example.com/api", enabled = enabled, trigger = trigger,
                    keywords = keywords, triggerTalkers = talkers, parameters = parameters)

    private fun match(profile: ApiProfile, text: String, group: Boolean, atMe: Boolean, talker: String = "wxid_a") =
            ApiTrigger.match(profile, text, group, atMe, talker)

    private fun matches(profile: ApiProfile, text: String, group: Boolean, atMe: Boolean, talker: String = "wxid_a") =
            ApiTrigger.matches(profile, text, group, atMe, talker)

    @Test fun `关键词忽略大小写且任一命中`() {
        val row = profile(keywords = listOf("Translate", "总结"))
        assertTrue(matches(row, "请帮我 TRANSLATE 这句", group = false, atMe = false))
        assertTrue(matches(row, "帮我总结一下", group = true, atMe = false))
        assertFalse(matches(row, "普通聊天", group = false, atMe = false))
        assertFalse(matches(row.copy(trigger = ApiTriggerMode.OFF), "翻译", group = false, atMe = false))
        assertFalse(matches(row.copy(enabled = false), "翻译", group = false, atMe = false))
    }

    @Test fun `群消息去掉发送者前缀和开头艾特后再匹配关键词`() {
        val text = ApiTrigger.body("wxid_alice:\n@机器人\u2005翻译 hello", group = true)
        assertEquals("翻译 hello", text)
        assertFalse(ApiTrigger.hit(listOf("机器人"), text))
        assertEquals("你好", ApiTrigger.body("@张三 你好", group = false))
        assertEquals("wxid_a:\n@x hi", ApiTrigger.body("wxid_a:\n@x hi", group = false))
    }

    @Test fun `艾特模式只在群聊且真实艾特时触发`() {
        val at = profile(trigger = ApiTriggerMode.AT, keywords = emptyList())
        assertTrue(matches(at, "随便说点什么", group = true, atMe = true))
        assertFalse(matches(at, "随便说点什么", group = true, atMe = false))
        assertFalse(matches(at, "随便说点什么", group = false, atMe = true))
        val both = profile(trigger = ApiTriggerMode.AT_KEYWORD, keywords = listOf("翻译"))
        assertTrue(matches(both, "帮我看看", group = true, atMe = true))
        assertTrue(matches(both, "翻译这句", group = false, atMe = false))
        assertFalse(matches(both, "普通聊天", group = true, atMe = false))
    }

    @Test fun `艾特模式填了关键词时需要艾特且命中关键词`() {
        val ss = ApiParameter(name = "ss", source = ApiSource.INPUT)
        val both = profile(trigger = ApiTriggerMode.AT, keywords = listOf("点歌{ss}"), parameters = listOf(ss))
        val match = match(both, "点歌 晴天", group = true, atMe = true)!!
        assertEquals("点歌{ss}", match.keyword)
        assertEquals("晴天", match.params["ss"])
        assertNull(match(both, "今天天气怎么样", group = true, atMe = true))
        assertNull(match(both, "点歌 晴天", group = true, atMe = false))
        assertNull(match(both, "点歌 晴天", group = false, atMe = true))
    }

    @Test fun `生效会话只匹配选中的好友或群聊`() {
        val chosen = profile(talkers = listOf("wxid_a", "123@chatroom"))
        assertTrue(matches(chosen, "翻译", group = false, atMe = false, talker = "wxid_a"))
        assertTrue(matches(chosen, "翻译", group = true, atMe = false, talker = "123@chatroom"))
        assertFalse(matches(chosen, "翻译", group = false, atMe = false, talker = "wxid_b"))
        val none = profile(talkers = emptyList())
        assertFalse(matches(none, "翻译", group = false, atMe = false, talker = "wxid_a"))
    }

    @Test fun `普通关键词后的文字按输入参数顺序填入且没取到的不传`() {
        val ss = ApiParameter(name = "ss", source = ApiSource.INPUT)
        val singer = ApiParameter(name = "singer", source = ApiSource.INPUT)
        val row = profile(keywords = listOf("点歌"), parameters = listOf(ss, singer))
        val match = match(row, "点歌 晴天", group = false, atMe = false)!!
        assertEquals("点歌", match.keyword)
        assertEquals("晴天", match.params["ss"])
        assertEquals("", match.params["singer"] ?: "")
        val inputs = ApiTrigger.inputs(row, match.params)
        assertEquals("晴天", inputs[ss.id])
        assertNull(inputs[singer.id])
        val both = match(row, "点歌 晴天 周杰伦", group = false, atMe = false)!!
        assertEquals("晴天", both.params["ss"])
        assertEquals("周杰伦", both.params["singer"])
        val none = match(row, "点歌", group = false, atMe = false)!!
        assertTrue(ApiTrigger.inputs(row, none.params).isEmpty())
        val signed = profile(keywords = listOf("签到"))
        assertNotNull(match(signed, "签到", group = false, atMe = false))
    }

    @Test fun `关键词模板按占位顺序把内容分段填入多个参数且缺的内容不传`() {
        val song = ApiParameter(name = "ss", source = ApiSource.INPUT)
        val singer = ApiParameter(name = "singer", source = ApiSource.INPUT)
        val row = profile(keywords = listOf("点歌{ss}{singer}"), parameters = listOf(song, singer))
        val match = match(row, "点歌 晴天 周杰伦", group = false, atMe = false)!!
        assertEquals("晴天", match.params["ss"])
        assertEquals("周杰伦", match.params["singer"])
        assertEquals("晴天", match(row, "点歌晴天，周杰伦", group = false, atMe = false)!!.params["ss"])
        assertEquals("周杰伦", match(row, "点歌晴天，周杰伦", group = false, atMe = false)!!.params["singer"])
        assertEquals("晴天", match(row, "点歌|晴天 周杰伦", group = false, atMe = false)!!.params["ss"])
        val partial = match(row, "点歌 晴天", group = false, atMe = false)!!
        assertEquals("晴天", partial.params["ss"])
        assertNull(partial.params["singer"])
        assertEquals(mapOf(song.id to "晴天"), ApiTrigger.inputs(row, partial.params))
        assertTrue(match(row, "点歌", group = false, atMe = false)!!.params.isEmpty())
        assertTrue(ApiTrigger.inputs(row, emptyMap()).isEmpty())
        assertTrue(runCatching { profile(keywords = listOf("点歌{ss}")).validate() }.isFailure)
        assertTrue(runCatching { profile(keywords = listOf("点歌{ss}好听"), parameters = listOf(song)).validate() }.isFailure)
        assertTrue(runCatching {
            profile(keywords = listOf("点歌{ss}"), parameters = listOf(ApiParameter(name = "ss", source = ApiSource.FIXED, value = "x"))).validate()
        }.isFailure)
        assertTrue(runCatching { row.copy(trigger = ApiTriggerMode.KEYWORD).validate() }.isSuccess)
    }

    @Test fun `单占位模板把完整剩余文字填给参数且没有内容时不带该参数`() {
        val ss = ApiParameter(name = "ss", source = ApiSource.INPUT)
        val row = profile(keywords = listOf("点歌{ss}"), parameters = listOf(ss))
        val match = match(row, "点歌 晴天", group = false, atMe = false)!!
        assertEquals("晴天", match.params["ss"])
        assertEquals(mapOf(ss.id to "晴天"), ApiTrigger.inputs(row, match.params))
        assertEquals("晴天", match(row, "点歌晴天", group = false, atMe = false)!!.params["ss"])
        assertEquals("晴天", match(row, "帮我点歌：晴天", group = false, atMe = false)!!.params["ss"])
        val none = match(row, "点歌", group = false, atMe = false)!!
        assertTrue(none.params.isEmpty())
        assertTrue(ApiTrigger.inputs(row, none.params).isEmpty())
        assertNull(match(row, "普通聊天", group = false, atMe = false))
    }

    @Test fun `多个关键词取最早出现同位置取最长或带模板`() {
        val row = profile(keywords = listOf("点歌", "点歌台"))
        val match = match(row, "点歌台 晴天", group = false, atMe = false)
        assertEquals("点歌台", match!!.keyword)
        val later = match(row, "请点歌 晴天", group = false, atMe = false)
        assertEquals("点歌", later!!.keyword)
    }

    @Test fun `没取到值的输入参数不带进请求且固定参数保持不变`() {
        val input = ApiParameter(name = "q", source = ApiSource.INPUT)
        val fixed = ApiParameter(name = "lang", source = ApiSource.FIXED, value = "zh")
        val row = profile(parameters = listOf(input, fixed))
        assertTrue(ApiTrigger.inputs(row, emptyMap()).isEmpty())
        assertEquals(mapOf(input.id to "你好 {text} $1"), ApiTrigger.inputs(row, mapOf("q" to "你好 {text} $1")))
        val request = ApiRequest.build(row, mapOf(input.id to "你好"))
        assertTrue(request.url.contains("lang=zh"))
        val empty = ApiRequest.build(row, emptyMap())
        assertEquals("https://example.com/api?lang=zh", empty.url)
    }

    @Test fun `关键词解析去空白去重并支持斜杠分隔`() {
        assertEquals(listOf("点歌", "解析", "总结", "TL"), ApiTrigger.parseKeywords(" 点歌/解析,总结，点歌； TL \n"))
        assertEquals(listOf("翻译", "总结"), ApiTrigger.keywords(listOf(" 翻译 ", "", "总结", "翻译")))
    }

    @Test fun `触发配置校验与模板导入重置`() {
        assertTrue(runCatching { profile(trigger = ApiTriggerMode.KEYWORD, keywords = emptyList()).validate() }.isFailure)
        assertTrue(runCatching { profile(trigger = ApiTriggerMode.AT_KEYWORD, keywords = listOf(" ")).validate() }.isFailure)
        assertTrue(runCatching { profile(trigger = ApiTriggerMode.AT, keywords = emptyList()).validate() }.isSuccess)
        assertTrue(runCatching { profile(trigger = ApiTriggerMode.AT, keywords = listOf("点歌")).validate() }.isSuccess)
        assertTrue(runCatching { profile(trigger = ApiTriggerMode.AT, keywords = listOf("点歌{ss}")).validate() }.isFailure)
        val shared = ApiTemplate(profile = profile(trigger = ApiTriggerMode.KEYWORD, keywords = listOf("翻译"))).encode()
        val imported = ApiTemplate.decode(shared)
        assertEquals(ApiTriggerMode.OFF, imported.trigger)
        assertTrue(imported.keywords.isEmpty())
        assertTrue(imported.triggerTalkers.isEmpty())
    }
}
