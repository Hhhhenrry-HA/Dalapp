package com.henry.dalapp.env

import com.henry.dalapp.network.NetworkRoute
import com.jcraft.jsch.SocketFactory
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SshGatewayProxyTest {
    @Test fun connectEncodesOnlyTheAuthorityAndRestoresTheOriginalSshTimeout() {
        val gateway = InetSocketAddress("127.0.0.1", 9020)
        val fixtures = mapOf("fd12::1" to "[fd12::1]", "[fd12::1]" to "[fd12::1]", "edge.example" to "edge.example")
        try {
            NetworkRoute.install(gateway, directSetupMillis = { host -> if (':' in host) 9_000 else null }) { 24_000 }
            for ((host, authority) in fixtures) {
                val transport = FakeTransport()
                val proxy = SshGatewayProxy(gateway)
                try {
                    proxy.connect(transport, host, 22, 15_000)
                    assertEquals("CONNECT $authority:22 HTTP/1.0\r\n\r\n", transport.request.toString("US-ASCII"))
                    assertEquals(if (':' in host) listOf(15_000) else listOf(39_000, 15_000), transport.timeouts.distinct())
                    assertEquals(15_000, proxy.getSocket().soTimeout)
                } finally { proxy.close() }
            }
        } finally { NetworkRoute.install(null) }
    }

    @Test fun aRouteChangeDuringConnectClosesTheOldTransport() {
        val gateway = InetSocketAddress("127.0.0.1", 9020)
        try {
            NetworkRoute.install(gateway)
            val transport = FakeTransport { NetworkRoute.install(InetSocketAddress("127.0.0.1", 9021)) }
            assertThrows(java.io.IOException::class.java) { SshGatewayProxy(gateway).connect(transport, "edge.example", 22, 15_000) }
            assertEquals(true, transport.socket.isClosed)
        } finally { NetworkRoute.install(null) }
    }

    private class FakeTransport(onResponse: () -> Unit = {}) : SocketFactory {
        val request = ByteArrayOutputStream()
        val timeouts = mutableListOf<Int>()
        val socket = object : Socket() {
            override fun setSoTimeout(timeout: Int) { timeouts.add(timeout) }
            override fun getSoTimeout() = timeouts.lastOrNull() ?: 0
            override fun setTcpNoDelay(on: Boolean) = Unit
        }
        private val response = object : InputStream() {
            private val bytes = "HTTP/1.1 200 Connection Established\r\n\r\n".byteInputStream()
            override fun read(): Int = bytes.read().also { if (bytes.available() == 0) onResponse() }
        }
        override fun createSocket(host: String, port: Int): Socket = socket
        override fun getInputStream(socket: Socket): InputStream = response
        override fun getOutputStream(socket: Socket): OutputStream = request
    }
}
