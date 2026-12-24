package com.henry.dalapp.network

import android.content.Context
import android.net.ConnectivityManager
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

internal const val NETWORK_TEST_URL = "https://www.gstatic.com/generate_204"
private const val ATTEMPT_MS = 8_000

/** No shared route selector, cookies, redirects, connection reuse or application traffic. */
private val testClient by lazy {
    OkHttpClient.Builder().connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .build()
}

private suspend fun OkHttpClient.testStatus(): Int = suspendCancellableCoroutine { result ->
    val call = newCall(Request.Builder().url(NETWORK_TEST_URL).build())
    result.invokeOnCancellation { call.cancel() }
    call.enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) = result.resumeWith(Result.failure(e))
        override fun onResponse(call: Call, response: Response) {
            val code = response.use { it.code }
            result.resumeWith(Result.success(code))
        }
    })
}

/** Test exactly the gateway selected by the user, even if another route is installed in the meantime. */
internal suspend fun testGateway(address: InetSocketAddress): Boolean = testClient.newBuilder()
    .proxy(Proxy(Proxy.Type.HTTP, address)).callTimeout(20, TimeUnit.SECONDS).build().testStatus() == 204

internal object RealityProbe {
    // Leave room for each temporary CLI to start and for its bounded cleanup between attempts.
    const val STARTUP_MS = 2 * ATTEMPT_MS + 8_000

    suspend fun probe(context: Context, node: NetworkNode): Boolean? {
        if (!canLearnRealityPq(node)) return null
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        return try {
            choose(failedMode = node.realityPq) { mode ->
                if (connectivity?.activeNetwork == null) return null
                ProxyCore(context, node.copy(realityPq = mode)).use { core ->
                    withTimeoutOrNull(ATTEMPT_MS.toLong()) {
                        val client = runInterruptible { core.prepareProbe(testClient.newBuilder()).build() }
                        try { client.testStatus() } catch (_: IOException) { null }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            null // The local CLI failed to start or shut down. This says nothing about the server.
        } catch (_: SecurityException) {
            null
        }
    }

    internal suspend inline fun choose(failedMode: Boolean? = null, status: (Boolean) -> Int?): Boolean? {
        for (mode in booleanArrayOf(false, true)) {
            if (mode == failedMode) continue
            currentCoroutineContext().ensureActive()
            val code = status(mode)
            currentCoroutineContext().ensureActive()
            if (code == 204) return mode
        }
        return null
    }
}

/** One in-flight decision per gateway. A cancelled waiter cannot cancel another client's handshake. */
internal class RealityFlight(private val scope: CoroutineScope) {
    private var active: Deferred<Boolean?>? = null
    private var waiting = 0

    suspend fun join(check: suspend () -> Boolean?): Boolean? {
        val pending = synchronized(this) {
            waiting++
            active ?: scope.async(start = CoroutineStart.LAZY) { check() }.also { active = it }
        }
        try {
            return pending.await()
        } finally {
            synchronized(this) {
                if (--waiting == 0) {
                    active = null
                    pending.cancel()
                }
            }
        }
    }
}
