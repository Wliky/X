package com.x.ai

import com.sun.net.httpserver.HttpServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress

class AiBinaryHttpTest {
    private fun serve(contentType: String, bytes: ByteArray, block: (String) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            try {
                exchange.responseHeaders.add("Content-Type", contentType)
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            } finally { exchange.close() }
        }
        server.start()
        try { block("http://127.0.0.1:${server.address.port}/media") } finally { server.stop(0) }
    }

    @Test fun `二进制媒体正常下载`() {
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3)
        serve("image/png", png) { address ->
            assertArrayEquals(png, AiBinaryHttp.request(AiCall(), address, emptyMap()))
        }
    }

    @Test fun `200里的JSON错误按文本报错并隐藏密钥且不当作媒体`() {
        val body = """{"error":{"message":"invalid key secret-123"}}""".toByteArray()
        serve("application/json", body) { address ->
            val error = runCatching { AiBinaryHttp.request(AiCall(), address, emptyMap(), "secret-123") }.exceptionOrNull()
            val message = error?.message.orEmpty()
            assertTrue(message, message.contains("媒体接口返回错误"))
            assertTrue(message, message.contains("invalid key"))
            assertFalse(message, message.contains("secret-123"))
        }
    }

    @Test fun `200里的网页错误页按文本报错且不当作媒体`() {
        val body = "<html><body>please login</body></html>".toByteArray()
        serve("text/html", body) { address ->
            val error = runCatching { AiBinaryHttp.request(AiCall(), address, emptyMap()) }.exceptionOrNull()
            assertTrue(error?.message.orEmpty().contains("媒体接口没有返回文件"))
        }
    }

    @Test fun `非2xx响应带服务端说明`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            try {
                val body = """{"error":{"message":"quota exceeded secret-key"}}""".toByteArray()
                exchange.sendResponseHeaders(429, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            } finally { exchange.close() }
        }
        server.start()
        try {
            val address = "http://127.0.0.1:${server.address.port}/media"
            val error = runCatching { AiBinaryHttp.request(AiCall(), address, emptyMap(), "secret-key") }.exceptionOrNull()
            val message = error?.message.orEmpty()
            assertTrue(message, message.contains("HTTP 429"))
            assertTrue(message, message.contains("quota exceeded"))
            assertFalse(message, message.contains("secret-key"))
        } finally { server.stop(0) }
    }
}
