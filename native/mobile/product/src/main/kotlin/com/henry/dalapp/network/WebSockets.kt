package com.henry.dalapp.network

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import javax.net.SocketFactory
import okhttp3.Credentials

/** Android socket adapter: CONNECT uses only a resolved endpoint. OkHttp retains
 * the website URL for TLS and HTTP. Proxy authentication stays on loopback. */
internal class WebSockets(private val lease: AndroidProxy.Lease) : SocketFactory() {
    override fun createSocket(): Socket = object : Socket(Proxy.NO_PROXY) {
        override fun connect(endpoint: SocketAddress?, timeout: Int) {
            val remote = endpoint as? InetSocketAddress ?: throw IOException()
            val ip = remote.address?.hostAddress ?: throw IOException()
            val target = if (':' in ip) "[$ip]:${remote.port}" else "$ip:${remote.port}"
            val auth = Credentials.basic("app", lease.password)
            super.connect(lease.address, timeout)
            val previous = soTimeout
            try {
                soTimeout = timeout
                val request = "CONNECT $target HTTP/1.1\r\nHost: $target\r\nProxy-Authorization: $auth\r\n\r\n"
                getOutputStream().write(request.toByteArray(Charsets.US_ASCII))
                val input = getInputStream()
                val line = StringBuilder()
                var status = true
                // Never buffer past the tunnel response into the site's bytes.
                repeat(16_384) {
                    val byte = input.read()
                    if (byte < 0) throw IOException()
                    if (byte == 10) {
                        if (status) {
                            if (line.toString().substringBefore(' ') !in setOf("HTTP/1.1", "HTTP/1.0") ||
                                line.toString().substringAfter(' ').substringBefore(' ') != "200") throw IOException()
                            status = false
                        } else if (line.isEmpty()) return
                        line.setLength(0)
                    } else if (byte != 13) line.append(byte.toChar())
                }
                throw IOException()
            } finally {
                soTimeout = previous
            }
        }
    }

    override fun createSocket(host: String, port: Int): Socket = throw IOException()
    override fun createSocket(host: InetAddress, port: Int): Socket = throw IOException()
    override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = throw IOException()
    override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket = throw IOException()
}
