package com.henry.dalapp.env

import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import java.io.Closeable
import java.io.IOException
import java.nio.charset.StandardCharsets

/*
 * Relay through the owner's VPS. The VPS's sshd forwards bytes between two loopback ends: the
 * Windows host publishes its TLS listener on a fixed VPS loopback port, and the managing phone
 * reaches that port over its own SSH login. The phone still pins the Windows certificate, so
 * the VPS carries only TLS ciphertext and cannot act as the host.
 */

/** Where the Windows host publishes itself on the VPS. The VPS loopback port is chosen by the phone. */
@kotlinx.serialization.Serializable
data class RelayRoute(val address: String, val port: Int, val user: String, val hostKey: String, val listenPort: Int) {
    init {
        require(address.isNotBlank() && address.none { it.isWhitespace() || it.isISOControl() })
        require(port in 1..65535 && listenPort in RELAY_PORTS)
        require(user.matches(Regex("[A-Za-z0-9._][A-Za-z0-9._-]{0,31}")))
        require(isSshHostFingerprint(hostKey))
    }

    companion object {
        val RELAY_PORTS = 20000..39999

        /** Stable per device so a re-enabled relay reuses the same authorization line. */
        fun portFor(serverId: String) = RELAY_PORTS.first + Math.floorMod(serverId.hashCode(), RELAY_PORTS.count())
    }
}

/**
 * Windows side. Keeps one restricted SSH login to the VPS and asks sshd to forward connections on
 * the VPS loopback port to [localPort]. Reconnects with a capped backoff until closed.
 */
class RelayPublisher(
    private val route: RelayRoute,
    private val login: ClientLoginKey,
    private val localPort: Int,
    private val onState: (RelayState) -> Unit,
) : Closeable {
    @Volatile private var closed = false
    @Volatile private var session: Session? = null

    /** Blocks the calling thread until [close]. */
    fun run() {
        var backoff = 5_000L
        while (!closed) {
            onState(RelayState.CONNECTING)
            val failure = try {
                connectAndHold()
                backoff = 5_000L
                null
            } catch (e: SshHostChanged) { RelayState.HOST_CHANGED }
            catch (e: IOException) { RelayState.FAILED }
            catch (e: JSchException) { RelayState.FAILED }
            if (closed) break
            onState(failure ?: RelayState.FAILED)
            try { Thread.sleep(backoff) } catch (_: InterruptedException) { break }
            backoff = (backoff * 2).coerceAtMost(120_000L)
        }
        onState(RelayState.OFF)
    }

    private fun connectAndHold() {
        val jsch = JSch()
        val pin = AssistantHostKeys(jsch, route.hostKey)
        val secret = login.encodeForStorage()
        try { jsch.addIdentity("dalapp-relay", secret, null, null) } finally { secret.fill(0) }
        jsch.setHostKeyRepository(pin)
        val ssh = jsch.getSession(route.user, route.address, route.port)
        ssh.setConfig("StrictHostKeyChecking", "yes")
        ssh.setConfig("PreferredAuthentications", "publickey")
        ssh.setConfig("PubkeyAcceptedAlgorithms", "ssh-ed25519")
        ssh.serverAliveInterval = 25_000
        ssh.serverAliveCountMax = 3
        try {
            try { ssh.connect(15_000) } catch (e: JSchException) {
                if (pin.observed != null && pin.observed != route.hostKey) throw SshHostChanged()
                throw IOException("Relay login failed")
            }
            if (pin.observed != route.hostKey) throw SshHostChanged()
            session = ssh
            if (closed) return
            ssh.setPortForwardingR("127.0.0.1", route.listenPort, "127.0.0.1", localPort)
            onState(RelayState.CONNECTED)
            while (!closed && ssh.isConnected) Thread.sleep(1_000)
        } finally {
            session = null
            ssh.disconnect()
            jsch.removeAllIdentity()
        }
    }

    override fun close() {
        closed = true
        session?.disconnect()
    }
}

enum class RelayState { OFF, CONNECTING, CONNECTED, FAILED, HOST_CHANGED }

/**
 * Phone side. One SSH login with the VPS's existing management credentials and a loopback-only
 * local forward to the relay port. Callers connect a pinned [DalappLanHost] to [localPort].
 */
class RelayTunnel(config: SshEnvironmentConfig, listenPort: Int) : Closeable {
    private val session: Session
    val localPort: Int
    val connected get() = session.isConnected

    init {
        require(listenPort in RelayRoute.RELAY_PORTS)
        if (!config.hostVerified) throw SshHostUnverified()
        val expected = checkNotNull(config.assistantHostKey)
        val jsch = JSch()
        if (config.authType == SshAuthType.PRIVATE_KEY && config.privateKeyPem.isNotBlank()) {
            val key = config.privateKeyPem.toByteArray(StandardCharsets.UTF_8)
            val pass = config.passphrase.takeIf { it.isNotEmpty() }?.toByteArray(StandardCharsets.UTF_8)
            try { jsch.addIdentity("dalapp-relay-${config.id}", key, null, pass) } finally { key.fill(0); pass?.fill(0) }
        }
        val pin = AssistantHostKeys(jsch, expected)
        jsch.setHostKeyRepository(pin)
        val ssh = jsch.getSession(config.username.trim(), config.host.trim(), config.port)
        val proxied = ssh.useNetworkRoute(config.host.trim()) != null
        if (config.authType == SshAuthType.PASSWORD && config.password.isNotEmpty()) ssh.setPassword(config.password)
        ssh.setConfig("StrictHostKeyChecking", "yes")
        ssh.setConfig("PreferredAuthentications", "publickey,keyboard-interactive,password")
        if (!proxied) {
            ssh.serverAliveInterval = 25_000
            ssh.serverAliveCountMax = 3
        }
        try {
            try { ssh.connect(15_000) } catch (e: JSchException) {
                if (pin.observed != null && pin.observed != expected) throw SshHostChanged()
                throw IOException("Relay login failed")
            }
            if (pin.observed != expected) throw SshHostChanged()
            localPort = try { ssh.setPortForwardingL("127.0.0.1", 0, "127.0.0.1", listenPort) }
                catch (e: JSchException) { throw IOException("Relay forward failed") }
        } catch (failure: Throwable) {
            ssh.disconnect()
            throw failure
        }
        session = ssh
    }

    override fun close() = session.disconnect()
}
