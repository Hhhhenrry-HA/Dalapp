package com.henry.dalapp.server

import com.henry.dalapp.env.DalappRpcLimits
import com.henry.dalapp.host.VpsAccess
import com.henry.dalapp.host.VpsLogin
import com.henry.dalapp.host.VpsLogins
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFileAttributes
import java.nio.file.attribute.PosixFilePermission.GROUP_WRITE
import java.nio.file.attribute.PosixFilePermission.OTHERS_WRITE
import java.nio.file.attribute.PosixFilePermissions

/** Optional, dedicated AuthorizedKeysFile, never the account's own login file. The operator must
 * first attest the OpenSSH policy for this specific home. No install, pairing or RPC creates that
 * attestation. Only the sealed directory is authoritative. This disposable projection lives in
 * current/ so uninstall retires it, and a new release regenerates it before admitting clients. */
internal class LinuxClientLogins(private val root: Path) : VpsLogins {
    private val current = root.resolve("current")
    private val keys = current.resolve("client-keys")
    private val policy = root.resolve("client-ssh-v1")
    private val owner by lazy { Files.getOwner(root.resolve("data"), NOFOLLOW_LINKS) }
    private val binary = when (System.getProperty("os.arch")) {
        "amd64", "x86_64" -> current.resolve("libexec/dalapp-rpc-amd64")
        "aarch64", "arm64" -> current.resolve("libexec/dalapp-rpc-arm64")
        else -> null
    }
    private var expected: String? = null
    private var state = VpsAccess.CHECK
    private lateinit var home: String

    // Called under the directory's admission monitor. Never repair a file in response to a guest.
    override val access: VpsAccess get() = checkFiles {
        if (state == VpsAccess.READY) {
            verifyInstallation()
            if (!enabled() || readPrivate(keys) != expected) state = VpsAccess.CHECK
        }
        state
    }

    override fun publish(home: String, logins: Map<String, VpsLogin>) {
        this.home = home
        state = VpsAccess.CHECK
        expected = null
        state = checkFiles {
            check(validUuid(home))
            val active = enabled()
            if (!active && Files.notExists(keys, NOFOLLOW_LINKS)) return@checkFiles VpsAccess.DISABLED
            check(root.isAbsolute && root.toRealPath() == root && current.toRealPath() == current)
            check(root.toString().matches(Regex("/[A-Za-z0-9_./-]+")))
            check(Files.getOwner(current, NOFOLLOW_LINKS) == owner)
            val header = "# dalapp-client-v1 $home\n"
            val content = if (!active) header else {
                verifyInstallation()
                val limits = "${DalappRpcLimits.MAX_REQUEST_BYTES} ${DalappRpcLimits.MAX_REPLY_BYTES}"
                buildString {
                    append(header)
                    for ((id, login) in logins.toSortedMap()) {
                        check(validUuid(id))
                        append("restrict,command=\"$binary client-v1 $home $id $limits\" ssh-ed25519 ${login.publicKey}\n")
                    }
                }
            }
            val old = if (Files.notExists(keys, NOFOLLOW_LINKS)) null else readPrivate(keys).also { check(it.startsWith(header)) }
            if (old != content) replace(content)
            check(readPrivate(keys) == content)
            expected = content
            if (active) VpsAccess.READY else VpsAccess.DISABLED
        }
    }

    // The daemon and OpenSSH both rely on the command path. Check the deployment chain too:
    // a correctly protected key list cannot make a replaceable forced executable safe.
    private fun verifyInstallation() {
        val relay = checkNotNull(binary)
        check(relay.toRealPath() == relay && Files.isExecutable(relay))
        val account = checkNotNull(root.parent?.parent?.parent)
        check(account.resolve(".local/share/dalapp-server") == root)
        for (path in listOf(account, root.parent.parent, root.parent, root, current, relay.parent, relay)) {
            val info = Files.readAttributes(path, PosixFileAttributes::class.java, NOFOLLOW_LINKS)
            check(info.owner() == owner && (if (path == relay) info.isRegularFile else info.isDirectory))
            check(GROUP_WRITE !in info.permissions() && OTHERS_WRITE !in info.permissions())
        }
    }

    private fun enabled(): Boolean {
        if (Files.notExists(policy, NOFOLLOW_LINKS)) return false
        check(readPrivate(policy) == "dalapp-client-v1 $home\n")
        return true
    }

    private fun readPrivate(path: Path): String {
        check(Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.getOwner(path, NOFOLLOW_LINKS) == owner)
        check(Files.getAttribute(path, "unix:nlink", NOFOLLOW_LINKS) == 1)
        check(PosixFilePermissions.toString(Files.getPosixFilePermissions(path, NOFOLLOW_LINKS)) == "rw-------")
        val bytes = Files.newInputStream(path, READ, NOFOLLOW_LINKS).use { it.readNBytes(32 * 1024) }
        check(bytes.size < 32 * 1024)
        return bytes.decodeToString(throwOnInvalidSequence = true)
    }

    private fun replace(text: String) {
        val tmp = Files.createTempFile(current, ".client-keys-", ".part", mode("rw-------"))
        try {
            FileChannel.open(tmp, WRITE, NOFOLLOW_LINKS).use { out ->
                val data = ByteBuffer.wrap(text.encodeToByteArray())
                while (data.hasRemaining()) out.write(data)
                out.force(true)
            }
            Files.move(tmp, keys, ATOMIC_MOVE, REPLACE_EXISTING)
            FileChannel.open(current, READ, NOFOLLOW_LINKS).use { it.force(true) }
        } finally { Files.deleteIfExists(tmp) }
    }

    // A bad optional policy or projection cannot lock the manager out of the original device.
    private inline fun checkFiles(block: () -> VpsAccess): VpsAccess = try { block() }
        catch (_: IOException) { VpsAccess.CHECK }
        catch (_: IllegalStateException) { VpsAccess.CHECK }
        catch (_: SecurityException) { VpsAccess.CHECK }
}
