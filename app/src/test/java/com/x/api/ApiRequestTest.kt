package com.x.api

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.net.URLDecoder

class ApiRequestTest {
    private fun profile(vararg fields: ApiParameter, method: ApiMethod = ApiMethod.GET) =
            ApiProfile(address = "https://example.com/tts", parameters = fields.toList(), method = method)

    @Test fun queryUsesExactlyTheConfiguredNameAndPreservesSymbols() {
        val text = "你好 & + #\n下一行😀"
        val request = ApiRequest.build(profile(ApiParameter(name = "content", value = text)))
        assertEquals("content=" + text, URLDecoder.decode(request.url.substringAfter('?'), "UTF-8"))
        assertNull(request.body)
        assertFalse(request.url.contains("voice"))
        assertTrue(request.headers.isEmpty())
    }

    @Test fun inputFieldsWithoutValuesAreOmitted() {
        val tone = ApiParameter(name = "tone", source = ApiSource.INPUT)
        val voice = ApiParameter(name = "voice_no", source = ApiSource.INPUT, type = ApiType.INTEGER)
        val request = ApiRequest.build(profile(ApiParameter(name = "text", value = "正文"), tone, voice), mapOf(voice.id to "8"))
        assertEquals("text=正文&voice_no=8", URLDecoder.decode(request.url.substringAfter('?'), "UTF-8"))
    }

    @Test fun nestedJsonPreservesTypesArraysAndEscapedText() {
        val request = ApiRequest.build(profile(
                ApiParameter(name = "input", value = "\"你好\"\n", location = ApiLocation.BODY),
                ApiParameter(name = "/audio/voices/0/id", type = ApiType.INTEGER, value = "7", location = ApiLocation.BODY),
                ApiParameter(name = "/audio/normalize", type = ApiType.BOOLEAN, value = "true", location = ApiLocation.BODY),
                ApiParameter(name = "/audio/options", type = ApiType.JSON, value = "[1,2]", location = ApiLocation.BODY), method = ApiMethod.JSON))
        val root = Json.parseToJsonElement(String(request.body!!)).jsonObject
        assertEquals("\"你好\"\n", root["input"]!!.jsonPrimitive.content)
        assertEquals(7, ApiJson.get(root, "/audio/voices/0/id")!!.jsonPrimitive.int)
        assertFalse(ApiJson.get(root, "audio.normalize")!!.jsonPrimitive.isString)
        assertEquals(JsonArray(listOf(JsonPrimitive(1), JsonPrimitive(2))), ApiJson.get(root, "audio.options"))
    }

    @Test fun emptyParametersAreSkippedInJsonBody() {
        val request = ApiRequest.build(profile(
                ApiParameter(name = "skip", source = ApiSource.INPUT, location = ApiLocation.BODY),
                ApiParameter(name = "filled", value = "v", location = ApiLocation.BODY), method = ApiMethod.JSON))
        val root = Json.parseToJsonElement(String(request.body!!)).jsonObject
        assertFalse(root.containsKey("skip"))
        assertEquals(JsonPrimitive("v"), root["filled"])
    }

    @Test fun duplicateQueryEntriesArePreserved() {
        val request = ApiRequest.build(profile(ApiParameter(name = "tag", value = "a"), ApiParameter(name = "tag", value = "b")))
        assertTrue(request.url.endsWith("?tag=a&tag=b"))
    }

    @Test fun formAndHeaderUseTheirOwnEncodings() {
        val request = ApiRequest.build(profile(ApiParameter(name = "say", value = "中+文&", location = ApiLocation.BODY),
                ApiParameter(name = "Authorization", value = "Bearer token", location = ApiLocation.HEADER), method = ApiMethod.FORM))
        assertEquals("say=中+文&", URLDecoder.decode(String(request.body!!), "UTF-8"))
        assertEquals(listOf("Authorization" to "Bearer token"), request.headers)
    }

    @Test fun invalidNumbersStopBeforeSending() {
        val field = ApiParameter(name = "speed", type = ApiType.DECIMAL, source = ApiSource.INPUT)
        for (value in listOf("NaN", "Infinity", "abc")) assertTrue(runCatching { ApiRequest.build(profile(field), mapOf(field.id to value)) }.isFailure)
    }

    @Test fun headerInjectionAndJsonPathConflictsAreRejected() {
        assertTrue(runCatching { ApiRequest.build(profile(ApiParameter(name = "X-Key", value = "key\r\nInjected: yes", location = ApiLocation.HEADER))) }.isFailure)
        assertTrue(runCatching { ApiRequest.build(profile(ApiParameter(name = "audio", value = "x", location = ApiLocation.BODY),
                ApiParameter(name = "/audio/id", value = "y", location = ApiLocation.BODY), method = ApiMethod.JSON)) }.isFailure)
    }

    @Test fun templatesNeverExportSecretValuesAndDoNotRequireVoiceOrModel() {
        val original = profile(ApiParameter(name = "content", value = "要说的话"), ApiParameter(name = "X-Secret", value = "my-private-value", secret = true, location = ApiLocation.HEADER))
        val encoded = ApiTemplate(profile = original).encode()
        assertFalse(encoded.contains("my-private-value"))
        val restored = ApiTemplate.decode(encoded)
        assertEquals("", restored.parameters.last().value)
        assertNotEquals(original.id, restored.id)
    }

    @Test fun addressImportSeparatesQueryAndMarksLikelySecrets() {
        val profile = ApiAddressImport.splitAddress(ApiProfile(address = "https://example.com/say?content=%E4%BD%A0%E5%A5%BD&access_token=secret&voice=7&voice=8"))
        assertEquals("https://example.com/say", profile.address)
        assertEquals("你好", profile.parameters.first().value)
        assertTrue(profile.parameters[1].secret)
        assertEquals(listOf("7", "8"), profile.parameters.filter { it.name == "voice" }.map { it.value })
    }

    @Test fun templateArrayImportsEveryProfileWithFreshIds() {
        val first = ApiTemplate(profile = profile(ApiParameter(name = "key", source = ApiSource.INPUT)))
        val second = ApiTemplate(profile = profile(ApiParameter(name = "text", value = "hi")))
        val restored = ApiTemplate.decodeAll("[" + first.encode() + "," + second.encode() + "]")
        assertEquals(listOf("key", "text"), restored.map { it.parameters.first().name })
        assertTrue(restored.all { it.enabled && !it.aiTool })
        assertEquals(2, restored.map { it.id }.distinct().size)
    }
}
