package com.henry.dalapp.env

import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import java.io.IOException

/** The host was pinned but login was not confirmed. Do not retry public-key authentication in a loop. */
class ClientLoginUnconfirmed : IOException("Dalapp client login was not confirmed")

/** Outbound usage only. No workspace configuration, interactive fallback, management launcher,
 * SFTP or SSH agent. The only command is the protocol selector checked by the forced relay. */
class ClientSshHost(private val address: String, private val port: Int, private val user: String,
    private val fingerprint: String, private val login: ClientLoginKey) {
    init { require(isSshHostFingerprint(fingerprint)) }

    fun openRpc(): DalappRpcConnection {
        val lane = Lane()
        return DalappSshHost.RpcConnection(lane::open, lane::close)
    }

    private inner class Lane {
        private val jsch = JSch()
        private val pin = AssistantHostKeys(jsch, fingerprint)
        private var retired = false
        private var session: Session? = null

        private fun connect(): Session {
            val ssh = synchronized(this) {
                if (retired) throw IOException("Closed client")
                session?.let { if (it.isConnected) return it else throw IOException("SSH lease ended") }
                val secret = login.encodeForStorage()
                try { jsch.addIdentity("dalapp-client", secret, null, null) } finally { secret.fill(0) }
                jsch.setHostKeyRepository(pin)
                jsch.getSession(user, address, port).also { session = it }
            }
            ssh.setConfig("StrictHostKeyChecking", "yes")
            ssh.setConfig("PreferredAuthentications", "publickey")
            ssh.setConfig("PubkeyAcceptedAlgorithms", "ssh-ed25519")
            ssh.useNetworkRoute(address)
            try {
                ssh.connect(TIMEOUT)
                if (pin.observed != fingerprint) throw SshHostChanged()
                synchronized(this) { if (retired) throw IOException("Closed client") }
                return ssh
            } catch (_: JSchException) {
                throw when (pin.observed) {
                    null -> IOException("Could not reach Dalapp host")
                    fingerprint -> ClientLoginUnconfirmed()
                    else -> SshHostChanged()
                }
            } finally {
                if (synchronized(this) { retired }) ssh.disconnect()
            }
        }

        fun open(): DalappBridge {
            val channel = connect().openChannel("exec") as ChannelExec
            try {
                channel.setCommand("dalapp-client-v1")
                channel.setErrStream(DalappOutput(discard = true))
                val bridge = DalappBridge(channel.inputStream, channel.outputStream, channel::disconnect)
                channel.connect(TIMEOUT)
                return bridge
            } catch (failure: Throwable) {
                channel.disconnect()
                throw failure
            }
        }

        fun close() {
            val previous = synchronized(this) { retired = true; session.also { session = null } }
            try { previous?.disconnect() } finally { jsch.removeAllIdentity() }
        }
    }

    private companion object { const val TIMEOUT = 15_000 }
}
