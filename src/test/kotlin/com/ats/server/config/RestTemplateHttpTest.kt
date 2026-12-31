package com.ats.server.config

import com.ats.server.global.config.RestTemplateConfig
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Test
import org.springframework.http.HttpEntity
import org.springframework.http.HttpHeaders
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlin.test.assertEquals

/** HTTP 라이브러리 버전을 올렸을 때 증권사 호출에 쓰는 RestTemplate이 실제로 주고받는지 확인한다. (이 컴퓨터 안에서만) */
class RestTemplateHttpTest {
    @Test
    fun `JSON을 보내고 받는다`() {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { exchange ->
            val answer = """{"header":"${exchange.requestHeaders.getFirst("appkey")}","body":${exchange.requestBody.readBytes().decodeToString()}}""".toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, answer.size.toLong())
            exchange.responseBody.use { it.write(answer) }
        }
        server.start()
        try {
            val request = HttpEntity(mapOf("code" to "005930"), HttpHeaders().apply { set("appkey", "k") })
            val answer = RestTemplateConfig().restTemplate()
                .postForObject("http://127.0.0.1:${server.address.port}/x", request, Map::class.java)
            assertEquals(mapOf("header" to "k", "body" to mapOf("code" to "005930")), answer)
        } finally {
            server.stop(0)
        }
    }
}
