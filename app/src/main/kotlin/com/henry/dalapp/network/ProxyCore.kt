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

private const val REALITY_OPTIONS = "reality-opts"
private const val REALITY_PQ = "support-x25519mlkem768"
private const val FINGERPRINT = "client-fingerprint"

internal fun hasNonChromeRealityFingerprint(node: NetworkNode): Boolean {
    if (node.config[REALITY_OPTIONS] !is JsonObject || FINGERPRINT !in node.config) return false
    val fingerprint = (node.config[FINGERPRINT] as? JsonPrimitive)?.contentOrNull
    return !fingerprint.equals("chrome", ignoreCase = true)
}

internal fun canLearnRealityPq(node: NetworkNode): Boolean {
    val options = node.config[REALITY_OPTIONS] as? JsonObject ?: return false
    return REALITY_PQ !in options && !hasNonChromeRealityFingerprint(node)
}

internal fun needsRealityProbe(node: NetworkNode) = node.realityPq == null && canLearnRealityPq(node)

internal fun NetworkNode.coreOutbound(): JsonObject = buildJsonObject {
    config.forEach { (key, value) -> put(key, value) }
    put("name", "selected")
    if (realityPq != null && canLearnRealityPq(this@coreOutbound)) {
        val options = config.getValue(REALITY_OPTIONS).jsonObject
        put(REALITY_OPTIONS, JsonObject(options + (REALITY_PQ to JsonPrimitive(realityPq))))
        // Use the same deterministic fingerprint for both the probe and the live CLI.
        put(FINGERPRINT, "chrome")
    }
}

/** Each CLI instance accepts only this gateway's random credentials. No LAN or control API. */
internal class ProxyCore(context: Context, node: NetworkNode) : Closeable {
    private val address = loopback().use { it.localSocketAddress as InetSocketAddress }
    private val process: Process
    private val work: File
    private val basic: String
    private val authorization: ByteArray
    @Volatile private var stopped = false
    val alive get() = !stopped && process.isAlive

    init {
        val password = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) })
        basic = "Basic " + Base64.getEncoder().encodeToString("app:$password".toByteArray())
        authorization = "Proxy-Authorization: $basic\r\n".toByteArray(Charsets.US_ASCII)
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
            putJsonArray("proxies") { add(node.coreOutbound()) }
            putJsonArray("rules") { add("MATCH,selected") }
        }
        val path = File(context.applicationInfo.nativeLibraryDir, "libmihomo.so")
        val root = File(context.cacheDir, "network-core").apply { mkdirs() }
        work = java.nio.file.Files.createTempDirectory(root.toPath(), "core-").toFile()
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
        process = try {
            ProcessBuilder("/system/bin/sh", "-c", supervisor, "dalapp", path.absolutePath)
                .directory(work).redirectErrorStream(true).redirectOutput(File("/dev/null")).start()
        } catch (e: Exception) {
            work.delete()
            throw e
        }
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
        val socket = openSocket()
        try {
            socket.getOutputStream().apply { write(firstLine); write(authorization) }
            return socket
        } catch (e: Exception) { socket.close(); throw e }
    }

    /** Only the temporary CLI uses this path. Wait for its listener before the one-shot CONNECT. */
    fun prepareProbe(builder: okhttp3.OkHttpClient.Builder): okhttp3.OkHttpClient.Builder {
        openSocket().close()
        return builder.proxy(Proxy(Proxy.Type.HTTP, address)).proxyAuthenticator { route, response ->
            if (route?.proxy?.address() != address || response.request.method != "CONNECT" ||
                response.request.header("Proxy-Authorization") != null) null
            else response.request.newBuilder().header("Proxy-Authorization", basic).build()
        }
    }

    private fun openSocket(): Socket {
        val deadline = SystemClock.elapsedRealtime() + 4000
        while (alive) {
            val socket = Socket(Proxy.NO_PROXY)
            try {
                socket.connect(address, 300)
                return socket
            } catch (e: IOException) {
                socket.close()
                if (SystemClock.elapsedRealtime() >= deadline) { close(); throw e }
                Thread.sleep(30)
            }
        }
        throw IOException("Proxy core exited")
    }

    @Synchronized override fun close() {
        if (stopped) return
        stopped = true
        try {
            process.outputStream.close()
        } catch (_: IOException) {
            android.util.Log.w("Dalapp", "Proxy supervisor pipe close failed")
        } finally {
            if (!process.waitFor(3, TimeUnit.SECONDS)) {
                android.util.Log.e("Dalapp", "Proxy supervisor did not confirm shutdown")
            } else if (!work.deleteRecursively()) {
                android.util.Log.w("Dalapp", "Proxy cache cleanup failed")
            }
        }
    }
}
