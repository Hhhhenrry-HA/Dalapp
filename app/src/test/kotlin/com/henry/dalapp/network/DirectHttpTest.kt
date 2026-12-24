package com.henry.dalapp.network

import java.io.ByteArrayOutputStream
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class DirectHttpTest {
    private fun parse(request: String) = GatewayTarget.parse("$request HTTP/1.1\r\n".toByteArray())

    @Test fun onlyAnUnambiguousProxyAuthorityCanChooseDirect() {
        assertEquals(GatewayTarget("example.cn", 443, null), parse("CONNECT EXAMPLE.CN.:443"))
        assertEquals(GatewayTarget("2400:3200::1", 22, null), parse("CONNECT [2400:3200::1]:22"))
        for (bad in listOf("CONNECT example.cn", "CONNECT example.cn:0", "CONNECT example.cn:65536",
            "CONNECT example.cn:443/other", "CONNECT user@example.cn:443", "GET /relative", "GET http://user@example.cn/",
            "GET http://example.cn@elsewhere.test/", "GET http://example.cn\\evil/", "GET https://example.cn/")) {
            assertNull(bad, parse(bad))
        }
    }

    @Test fun tunnelDropsProxyHeadersButPreservesFirstTlsBytes() {
        val target = checkNotNull(parse("CONNECT example.cn:443"))
        val hello = byteArrayOf(22, 3, 1, 0, 1, 0)
        val input = ("Proxy-Authorization: Basic local\r\nHost: example.cn:443\r\n\r\n".toByteArray() + hello)
            .inputStream().buffered()
        assertNull(target.directHead(input))
        assertArrayEquals(hello, input.readBytes())
    }

    @Test fun ordinaryHttpRebuildsAuthorityAndNeverForwardsTheNextProxyRequest() {
        val target = checkNotNull(parse("POST http://example.cn:8080/a%2Fb?x=%2B&x=2"))
        val next = "GET http://elsewhere.test/ HTTP/1.1\r\n\r\n"
        val input = ("Host: elsewhere.test\r\nProXy-Authorization: Basic local\r\nProxy-Connection: keep-alive\r\n" +
            "Connection: keep-alive, X-Hop\r\nX-Hop: drop\r\nAuthorization: Bearer origin\r\nContent-Length: 3\r\n\r\nabc$next")
            .byteInputStream().buffered()
        val head = checkNotNull(target.directHead(input))
        assertEquals("POST /a%2Fb?x=%2B&x=2 HTTP/1.1\r\nHost: example.cn:8080\r\n" +
            "Authorization: Bearer origin\r\nContent-Length: 3\r\nConnection: close\r\n\r\n", head.bytes.decodeToString())
        val output = ByteArrayOutputStream()
        copyHttpBody(checkNotNull(head.bodySize), input, output) {}
        assertEquals("abc", output.toString("US-ASCII"))
        assertEquals(next, input.readBytes().decodeToString())
    }

    @Test fun chunkedBodyStopsAfterTrailersAndAmbiguousFramingIsRejected() {
        val target = checkNotNull(parse("PUT http://example.cn/"))
        val body = "3;foo=1\r\nabc\r\n0\r\nVia: edge\r\n\r\n"
        val input = "Transfer-Encoding: chunked\r\n\r\n${body}next".byteInputStream()
        val head = checkNotNull(target.directHead(input))
        val output = ByteArrayOutputStream()
        copyHttpBody(checkNotNull(head.bodySize), input, output) {}
        assertEquals(body, output.toString("US-ASCII"))
        assertEquals("next", input.readBytes().decodeToString())
        for (bad in listOf("Content-Length: 5\r\nTransfer-Encoding: chunked", "Content-Length: -1",
            "Content-Length: 1\r\nContent-Length: 2", "Proxy-Authorization : secret", "X: " + "x".repeat(65536))) {
            assertThrows(IOException::class.java) { target.directHead("$bad\r\n\r\n".byteInputStream()) }
        }
    }
}
