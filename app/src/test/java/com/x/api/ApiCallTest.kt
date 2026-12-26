package com.x.api

import com.sun.net.httpserver.HttpServer
import org.junit.Assert.*
import org.junit.Test
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

class ApiCallTest {
    private val audio = "RIFF".toByteArray() + ByteArray(48)
    private val image = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + ByteArray(24)
    private fun server() = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private fun HttpServer.url(path: String) = "http://127.0.0.1:${address.port}$path"

    @Test fun downloadUsesOneGenerationAndDoesNotForwardCredentialsAcrossOrigins() {
        val first = server(); val second = server()
        val requests = AtomicInteger()
        var leaked: String? = "unchecked"
        second.createContext("/audio") { exchange ->
            leaked = exchange.requestHeaders.getFirst("X-Private-Key")
            exchange.responseHeaders.add("Content-Type", "audio/wav")
            exchange.sendResponseHeaders(200, audio.size.toLong())
            exchange.responseBody.use { it.write(audio) }
        }
        first.createContext("/generate") { exchange ->
            requests.incrementAndGet()
            val body = "{\"url\":\"${second.url("/audio")}\"}".toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        val directory = Files.createTempDirectory("x-api-http-").toFile()
        first.start(); second.start()
        try {
            val profile = ApiProfile(address = first.url("/generate"),
                    parameters = listOf(ApiParameter(name = "X-Private-Key", value = "private", secret = true, location = ApiLocation.HEADER)))
            val media = ApiCall().result(profile, emptyMap(), directory)
            assertEquals(ApiKind.AUDIO, media.kind)
            assertArrayEquals(audio, media.file.readBytes())
            assertEquals(1, requests.get()); assertNull(leaked)
        } finally { first.stop(0); second.stop(0); directory.deleteRecursively() }
    }

    @Test fun resultsAreClassifiedByActualContent() {
        val server = server()
        server.createContext("/base64") { exchange ->
            val body = "{\"b64_json\":\"${Base64.getEncoder().encodeToString(audio)}\"}".toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/image") { exchange ->
            exchange.responseHeaders.add("Content-Type", "image/png")
            exchange.sendResponseHeaders(200, image.size.toLong())
            exchange.responseBody.use { it.write(image) }
        }
        server.createContext("/text") { exchange ->
            val body = "稍后重试".toByteArray()
            exchange.responseHeaders.add("Content-Type", "text/plain; charset=utf-8")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        val directory = Files.createTempDirectory("x-api-kind-").toFile()
        server.start()
        try {
            val base = ApiProfile(address = server.url("/base64"))
            val decoded = ApiCall().result(base, emptyMap(), directory)
            assertEquals(ApiKind.AUDIO, decoded.kind)
            assertArrayEquals(audio, decoded.file.readBytes())

            val picture = ApiCall().result(base.copy(address = server.url("/image")), emptyMap(), directory)
            assertEquals(ApiKind.IMAGE, picture.kind)
            assertArrayEquals(image, picture.file.readBytes())

            val text = ApiCall().result(base.copy(address = server.url("/text")), emptyMap(), directory)
            assertEquals(ApiKind.TEXT, text.kind)
            assertEquals("稍后重试", text.text)
        } finally { server.stop(0); directory.deleteRecursively() }
    }

    @Test fun postRedirectIsNotResubmittedAndCancellationStartsNoRequest() {
        val server = server(); val requests = AtomicInteger()
        server.createContext("/generate") { exchange ->
            requests.incrementAndGet(); exchange.responseHeaders.add("Location", "/generate")
            exchange.sendResponseHeaders(307, -1); exchange.close()
        }
        val directory = Files.createTempDirectory("x-api-redirect-").toFile()
        server.start()
        try {
            val profile = ApiProfile(address = server.url("/generate"), method = ApiMethod.JSON,
                    parameters = listOf(ApiParameter(name = "text", value = "文字", location = ApiLocation.BODY)))
            assertTrue(runCatching { ApiCall().result(profile, emptyMap(), directory) }.isFailure)
            assertEquals(1, requests.get())
            val cancelled = ApiCall().apply { cancel() }
            assertTrue(runCatching { cancelled.result(profile, emptyMap(), directory) }.exceptionOrNull() is java.util.concurrent.CancellationException)
            assertEquals(1, requests.get())
        } finally { server.stop(0); directory.deleteRecursively() }
    }

    @Test fun plainTextResultHidesSecretParameters() {
        val server = server()
        server.createContext("/echo") { exchange ->
            val body = "token=secret-123 hello".toByteArray()
            exchange.responseHeaders.add("Content-Type", "text/plain; charset=utf-8")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        val directory = Files.createTempDirectory("x-api-mask-").toFile()
        server.start()
        try {
            val profile = ApiProfile(address = server.url("/echo"),
                    parameters = listOf(ApiParameter(name = "key", value = "secret-123", secret = true)))
            val text = ApiCall().result(profile, emptyMap(), directory)
            assertEquals(ApiKind.TEXT, text.kind)
            assertEquals("token=[已隐藏] hello", text.text)
            assertFalse(text.file.readText().contains("secret-123"))
        } finally { server.stop(0); directory.deleteRecursively() }
    }
}
