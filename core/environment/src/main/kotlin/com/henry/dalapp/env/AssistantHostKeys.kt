package com.henry.dalapp.env

import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.security.MessageDigest
import java.util.Base64

class SshHostUnverified : java.io.IOException("请先在设备管理中核对这台服务器的指纹。")
class SshHostChanged : java.io.IOException("服务器指纹已变化，已停止连接。请通过服务器控制台核实身份。")

/** JSch calls check after key exchange and before authentication. A probe always rejects the key. */
internal class AssistantHostKeys(jsch: JSch, private val expected: String?) : HostKeyRepository by jsch.hostKeyRepository {
    var observed: String? = null
        private set

    override fun check(host: String, key: ByteArray): Int {
        val digest = MessageDigest.getInstance("SHA-256").digest(key)
        val fingerprint = "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
        observed = fingerprint
        return when (expected) {
            null -> HostKeyRepository.NOT_INCLUDED
            fingerprint -> HostKeyRepository.OK
            else -> HostKeyRepository.CHANGED
        }
    }
}

internal fun com.jcraft.jsch.Session.useNetworkRoute(host: String): java.net.InetSocketAddress? =
    com.henry.dalapp.network.NetworkRoute.overrideFor(host)?.also { address ->
        setProxy(com.jcraft.jsch.ProxyHTTP(address.hostString, address.port))
    }

/** Explicit enrollment only. Never reuse a login session or supply a password or private key. */
internal suspend fun probeHostKey(host: String, port: Int): String = runInterruptible(Dispatchers.IO) {
    val jsch = JSch()
    val keys = AssistantHostKeys(jsch, null)
    jsch.setHostKeyRepository(keys)
    val session = jsch.getSession("dalapp", host, port)
    session.useNetworkRoute(host)
    session.setConfig("StrictHostKeyChecking", "yes")
    try {
        session.connect(15_000)
        error("Host verification was not invoked")
    } catch (e: JSchException) {
        keys.observed ?: throw e
    } finally {
        session.disconnect()
    }
}
