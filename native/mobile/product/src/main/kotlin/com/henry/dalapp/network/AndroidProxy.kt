package com.henry.dalapp.network

import android.content.Context
import android.os.SystemClock
import com.henry.dalapp.contract.resident.WireTransportRoute
import com.henry.dalapp.contract.resident.WireWebGateway
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

internal val WireWebGateway.routeId: String get() = when (this) {
    is WireWebGateway.System -> id
    is WireWebGateway.Core -> id
}

/** Only the lifetime of the installed executable lives here. Rust selects the exact outbound. */
internal object AndroidProxy {
    private val random = SecureRandom()
    private val processes = mutableMapOf<String, Instance>()
    private val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun binary(context: Context) = File(context.applicationInfo.nativeLibraryDir, "libmihomo.so")
    fun installed(context: Context) = binary(context).canExecute()

    class Lease internal constructor(
        val address: InetSocketAddress,
        val password: String,
        private val release: () -> Unit,
    ) : Closeable {
        override fun close() = release()
    }

    // Called from an I/O thread after cancellation has been registered.
    fun acquire(context: Context, route: WireTransportRoute.Core, cancelled: () -> Boolean) =
        acquire(context, route.id, route.config.jsonObject, cancelled)

    fun acquire(context: Context, route: WireWebGateway.Core, cancelled: () -> Boolean) =
        acquire(context, route.id, route.config.jsonObject, cancelled)

    private fun acquire(context: Context, key: String, config: JsonObject, cancelled: () -> Boolean): Lease {
        val instance = synchronized(this) {
            if (cancelled()) throw java.io.InterruptedIOException()
            val current = processes[key]
            val running = if (current != null && current.process.isAlive) current else {
                Instance(context, config).also { processes[key] = it }
            }
            running.users++
            running.idle?.cancel()
            running
        }
        val lease = Lease(instance.address, instance.password) {
            synchronized(this) {
                if (--instance.users == 0) {
                    instance.idle = cleanup.launch {
                        if (instance.process.isAlive) delay(60_000)
                        synchronized(this@AndroidProxy) {
                            if (!isActive || instance.users != 0) return@launch
                            processes.remove(key, instance)
                        }
                        instance.close()
                    }
                }
            }
        }
        try {
            instance.awaitReady(cancelled)
            if (cancelled()) throw java.io.InterruptedIOException()
            return lease
        } catch (e: Exception) {
            lease.close()
            throw e
        }
    }

    private class Instance(context: Context, selected: JsonObject) : Closeable {
        var users = 0
        var idle: Job? = null
        val address: InetSocketAddress
        val password = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))
        val process: Process
        private val directory: File
        @Volatile private var ready = false

        init {
            val executable = binary(context)
            if (!executable.canExecute()) throw IOException("missing proxy")
            val ip = ByteArray(4).also { random.nextBytes(it); it[0] = 127 }
            address = ServerSocket(0, 1, InetAddress.getByAddress(ip)).use { it.localSocketAddress as InetSocketAddress }
            val config = org.json.JSONObject(selected.toString())
            val local = config.getJSONArray("listeners").getJSONObject(0)
            local.put("listen", address.hostString).put("port", address.port.toString())
                .getJSONArray("users").getJSONObject(0).put("password", password)
            directory = Files.createTempDirectory(context.cacheDir.toPath(), "outbound-").toFile()
            // Fixed supervisor. The private config travels over stdin, never in a file or argv.
            // Closing stdin (including app death) also terminates the child.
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
                ProcessBuilder("/system/bin/sh", "-c", supervisor, "dalapp", executable.absolutePath)
                    .directory(directory).redirectErrorStream(true).redirectOutput(File("/dev/null")).start()
            } catch (e: IOException) {
                directory.delete()
                throw e
            }
            try {
                process.outputStream.run {
                    write(Base64.getEncoder().encode(config.toString().encodeToByteArray()))
                    write(10)
                    flush()
                }
            } catch (e: IOException) {
                close()
                throw e
            }
        }

        fun awaitReady(cancelled: () -> Boolean) {
            if (ready) return
            val deadline = SystemClock.elapsedRealtime() + 4000
            while (process.isAlive && !cancelled()) {
                try {
                    Socket(Proxy.NO_PROXY).use { it.connect(address, 200) }
                    ready = true
                    return
                } catch (e: IOException) {
                    if (SystemClock.elapsedRealtime() >= deadline) throw e
                    Thread.sleep(30)
                }
            }
            throw IOException("proxy stopped")
        }

        override fun close() {
            try { process.outputStream.close() }
            catch (_: IOException) { android.util.Log.w("Dalapp", "Proxy pipe closed") }
            if (!process.waitFor(3, TimeUnit.SECONDS)) {
                android.util.Log.e("Dalapp", "Proxy process did not exit")
            } else if (!directory.deleteRecursively()) {
                android.util.Log.w("Dalapp", "Proxy scratch directory retained")
            }
        }
    }
}
