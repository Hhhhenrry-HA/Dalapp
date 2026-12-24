package com.henry.dalapp.network

import android.content.Context
import android.os.SystemClock
import kotlinx.serialization.json.*
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit

/** Each CLI instance accepts only this gateway's random credentials. No LAN or control API. */
internal class ProxyCore(context: Context, node: NetworkNode) : Closeable {
    private val address = loopback().use { it.localSocketAddress as InetSocketAddress }
    private val process: Process
    private val authorization: ByteArray
    @Volatile private var stopped = false
    val alive get() = !stopped && process.isAlive

    init {
        val password = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) })
        val credential = Base64.getEncoder().encodeToString("app:$password".toByteArray())
        authorization = "Proxy-Authorization: Basic $credential\r\n".toByteArray(Charsets.US_ASCII)
        val config = buildJsonObject {
            put("mode", "rule")
            put("log-level", "silent")
            put("find-process-mode", "off")
            put("geo-auto-update", false)
            putJsonObject("profile") { put("store-selected", false) }
            putJsonArray("listeners") {
                addJsonObject {
                    put("name", "local")
                    put("type", "http")
                    put("listen", address.hostString)
                    put("port", address.port.toString())
                    put("proxy", "selected")
                    putJsonArray("users") { addJsonObject { put("username", "app"); put("password", password) } }
                }
            }
            putJsonArray("proxies") { add(JsonObject(node.config + ("name" to JsonPrimitive("selected")))) }
            putJsonArray("rules") { add("MATCH,selected") }
        }
        val path = File(context.applicationInfo.nativeLibraryDir, "libmihomo.so")
        val work = File(context.cacheDir, "network-core").apply { mkdirs() }
        // The supervisor waits on the CLI, not stdin. A separate EOF guard also stops the CLI
        // on Android process death. No untrusted input in the script or command line.
        val supervisor = """
            IFS= read -r cfg || exit 1
            exec 3<&0
            CLASH_CONFIG_STRING="${'$'}cfg" "${'$'}1" -d . 3<&- </dev/null &
            child=${'$'}!
            unset cfg
            (read -r stop <&3; kill -KILL "${'$'}child") &
            guard=${'$'}!
            exec 3<&-
            wait "${'$'}child"
            result=${'$'}?
            kill "${'$'}guard" 2>/dev/null
            wait "${'$'}guard"
            exit "${'$'}result"
        """.trimIndent()
        process = ProcessBuilder("/system/bin/sh", "-c", supervisor, "dalapp", path.absolutePath)
            .directory(work).redirectErrorStream(true).redirectOutput(File("/dev/null")).start()
        try {
            process.outputStream.apply {
                write(Base64.getEncoder().encode(config.toString().toByteArray()))
                write(10)
                flush()
            }
        } catch (e: Exception) { close(); throw e }
    }

    /** Read only the first request line. Mihomo retains a successful authentication for the
     * connection; it strips the proxy header on forwarding. Do not parse tunneled data. */
    fun connect(firstLine: ByteArray): Socket {
        val deadline = SystemClock.elapsedRealtime() + 4000
        while (alive) {
            val socket = Socket(Proxy.NO_PROXY)
            try {
                socket.connect(address, 300)
            } catch (e: IOException) {
                socket.close()
                if (SystemClock.elapsedRealtime() >= deadline) { close(); throw e }
                Thread.sleep(30)
                continue
            }
            try {
                socket.getOutputStream().apply { write(firstLine); write(authorization) }
                return socket
            } catch (e: Exception) { socket.close(); throw e }
        }
        throw IOException("Proxy core exited")
    }

    @Synchronized override fun close() {
        if (stopped) return
        stopped = true
        try { process.outputStream.close() } finally {
            if (!process.waitFor(3, TimeUnit.SECONDS)) {
                android.util.Log.e("Dalapp", "Proxy supervisor did not confirm shutdown")
            }
        }
    }
}
