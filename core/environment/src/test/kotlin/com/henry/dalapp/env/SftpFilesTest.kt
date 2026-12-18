package com.henry.dalapp.env

import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.SftpATTRS
import com.jcraft.jsch.SftpException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.NotDirectoryException
import java.util.Vector

class SftpFilesTest {
    @Test
    fun directoryAndFileNamesAreLiteralInEveryOperation() = runTest {
        val channel = FakeSftp()
        val files = channel.files
        files.mkdir("group?*")
        channel.nodes["/tree\\root*/group?*/draft*.md"] = Node(bytes = "draft".encodeToByteArray())
        channel.nodes["/tree\\root*/group?*/draft1.md"] = Node(bytes = "other".encodeToByteArray())

        assertEquals(setOf("group?*/draft*.md", "group?*/draft1.md"), files.list("group?*").map { it.path }.toSet())
        assertEquals("draft", files.read("group?*/draft*.md").decodeToString())
        files.rename("group?*/draft*.md", "group?*/final?.md")
        files.remove("group?*/final?.md", false)
        assertEquals("other", files.read("group?*/draft1.md").decodeToString())
    }

    @Test
    fun commandDirectoryCannotFollowAReplacementLinkOrRetargetTheFileRoot() = runTest {
        val channel = FakeSftp()
        val dir = "${channel.resolvedRoot}/src"
        channel.nodes[dir] = Node(Kind.DIRECTORY)
        assertEquals(dir, channel.files.commandDirectory("src"))
        channel.nodes[dir] = Node(Kind.LINK)
        failure<SecurityException> { channel.files.commandDirectory("src") }
        channel.resolvedRoot = "/new"
        channel.nodes["/new"] = Node(Kind.DIRECTORY)
        channel.nodes["/new/src"] = Node(Kind.DIRECTORY)
        failure<SecurityException> { channel.files.commandDirectory("src") }
        failure<SecurityException> { channel.files.list("") }
    }

    @Test
    fun malformedUtf16NeverReachesJschAndSupplementaryNamesSurvive() = runTest {
        val channel = FakeSftp()
        val files = channel.files
        for (bad in listOf("bad\uD800", "bad\uDC00")) {
            failure<SecurityException> { files.path(bad, allowRoot = true) }
            failure<SecurityException> { files.stat(bad) }
            failure<SecurityException> { files.rename("original", bad) }
            failure<SecurityException> { files.copyMode(bad, "original") }
            failure<SecurityException> { files.put("$TXN_PREFIX-test/$bad", byteArrayOf()) }
            assertEquals(0, channel.channelRequests)

            channel.configuredRoot = "/$bad"
            failure<SecurityException> { files.list("") }
            assertEquals(0, channel.realpathRequests)
            channel.channelRequests = 0
        }
        channel.configuredRoot = "/configured-\uD83D\uDE42"
        channel.openSsh = true
        val name = "draft-\uD83D\uDE42.md"
        assertEquals(name, files.path(name))
        channel.nodes["${channel.resolvedRoot}/$name"] = text("original")
        val target = "final-\uD83D\uDE80.md"
        channel.moveBatch(name to target).commit()
        assertNull(files.stat(name))
        assertEquals("original", files.read(target).decodeToString())
    }

    @Test
    fun posixRenameDoesNotClobberALateFile() = runTest {
        val channel = FakeSftp().apply { openSsh = true }
        val file = channel.files
        val root = channel.resolvedRoot
        channel.nodes["$root/original"] = text("original")
        channel.beforeLink = { target -> if (target == "$root/dest") channel.nodes[target] = text("external") }
        assertEquals(ChannelSftp.SSH_FX_FAILURE,
            failure<SftpException> { channel.moveBatch("original" to "dest").commit() }.id)
        assertEquals("external", file.read("dest").decodeToString())
        assertEquals("original", file.read("original").decodeToString())
        assertTrue(file.list("").none { it.path.startsWith(TXN_PREFIX) })
        assertNull(channel.moveBatch("original" to "new").commit())
        assertEquals("original", file.read("new").decodeToString())
        assertNull(file.stat("original"))
    }

    @Test
    fun whenTheServerDeniesTakingTheOriginalNameNoPublicTargetIsCreated() = runTest {
        val channel = FakeSftp().apply { openSsh = true }
        val root = channel.resolvedRoot
        channel.nodes["$root/original"] = text("original")
        channel.denyTakingName = "$root/original"

        val error = failure<SftpException> { channel.moveBatch("original" to "dest").commit() }

        assertEquals(ChannelSftp.SSH_FX_PERMISSION_DENIED, error.id)
        assertEquals("original", channel.files.read("original").decodeToString())
        assertNull(channel.files.stat("dest"))
        assertTrue(channel.files.list("").none { it.path.startsWith(TXN_PREFIX) })
    }

    @Test
    fun denialOfPrivateCleanupLeavesASuccessfulPublicMoveAndAWarning() = runTest {
        val channel = FakeSftp().apply { openSsh = true }
        val root = channel.resolvedRoot
        channel.nodes["$root/original"] = text("original")
        channel.denyPrivateFileRemoval = true

        assertNotNull(channel.moveBatch("original" to "dest").commit())

        assertNull(channel.files.stat("original"))
        assertEquals("original", channel.files.read("dest").decodeToString())
        assertTrue(channel.files.list("").any { it.path.startsWith(TXN_PREFIX) })
    }

    @Test
    fun aLostWithdrawalReplyKeepsTheOnlyOriginalInRecovery() = runTest {
        val channel = FakeSftp().apply { openSsh = true }
        val root = channel.resolvedRoot
        channel.nodes["$root/original"] = text("original")
        channel.afterRename = { source ->
            if (source == "$root/original") throw SftpException(ChannelSftp.SSH_FX_CONNECTION_LOST, "Lost reply")
        }

        val error = failure<IncompleteCommit> { channel.moveBatch("original" to "dest").commit() }

        assertNull(channel.files.stat("original"))
        assertNull(channel.files.stat("dest"))
        assertTrue(channel.files.list(error.recoveryPath).any { entry ->
            !entry.directory && channel.files.read(entry.path).decodeToString() == "original"
        })
    }

    @Test
    fun aLostPublicationReplyDoesNotWithdrawAnUnconfirmedPublicFile() = runTest {
        val channel = FakeSftp().apply { openSsh = true }
        val root = channel.resolvedRoot
        channel.nodes["$root/original"] = text("original")
        val replacement = text("original") // Same bytes and attributes do not prove ownership.
        channel.afterLink = { target ->
            channel.nodes[target] = replacement
            throw SftpException(ChannelSftp.SSH_FX_CONNECTION_LOST, "Lost reply")
        }

        val error = failure<IncompleteCommit> { channel.moveBatch("original" to "dest").commit() }

        assertSame(replacement, channel.nodes["$root/dest"])
        assertNull(channel.files.stat("original"))
        assertTrue(channel.files.list(error.recoveryPath).any { !it.directory &&
            channel.files.read(it.path).decodeToString() == "original" })
    }

    @Test
    fun rollbackDoesNotReplaceARecreatedSourceOrWithdrawAnEditedPublication() = runTest {
        val channel = FakeSftp().apply { openSsh = true }
        val root = channel.resolvedRoot
        channel.nodes["$root/first"] = text("first")
        channel.nodes["$root/second"] = text("second")
        channel.beforeLink = { target -> if (target == "$root/dest2") {
            channel.nodes["$root/dest1"] = text("edit!")
            channel.nodes["$root/second"] = text("new source")
            channel.nodes[target] = text("new destination")
        } }

        val error = failure<IncompleteCommit> {
            channel.moveBatch("first" to "dest1", "second" to "dest2").commit()
        }

        assertEquals("edit!", channel.files.read("dest1").decodeToString())
        assertEquals("new source", channel.files.read("second").decodeToString())
        assertEquals("new destination", channel.files.read("dest2").decodeToString())
        assertTrue(channel.files.list(error.recoveryPath).any { !it.directory &&
            channel.files.read(it.path).decodeToString() == "second" })
    }

    @Test
    fun aConfirmedUnchangedPublicationCanBeWithdrawnWhenALaterMoveFails() = runTest {
        val channel = FakeSftp().apply { openSsh = true }
        val root = channel.resolvedRoot
        channel.nodes["$root/first"] = text("first")
        channel.nodes["$root/second"] = text("second")
        channel.beforeLink = { target -> if (target == "$root/dest2") channel.nodes[target] = text("external") }

        failure<SftpException> { channel.moveBatch("first" to "dest1", "second" to "dest2").commit() }

        assertEquals("first", channel.files.read("first").decodeToString())
        assertEquals("second", channel.files.read("second").decodeToString())
        assertEquals("external", channel.files.read("dest2").decodeToString())
        assertNull(channel.files.stat("dest1"))
        assertTrue(channel.files.list("").none { it.path.startsWith(TXN_PREFIX) })
    }

    private fun text(content: String) = Node(bytes = content.encodeToByteArray())

    private suspend fun FakeSftp.moveBatch(vararg moves: Pair<String, String>): FileBatch =
        FileBatch(RunFiles(FileSpace(files))).apply {
            for ((from, to) in moves) {
                capture(from)
                capture(to)
                move(from, to)
            }
        }

    @Test
    fun rejectsLinksAndSpecialFilesAndDoesNotConfuseAccessErrorsWithAbsence() = runTest {
        val channel = FakeSftp()
        val files = channel.files
        val root = "/tree\\root*"
        channel.nodes["$root/link"] = Node(Kind.LINK)
        channel.nodes["$root/pipe"] = Node(Kind.SPECIAL)
        channel.nodes["$root/regular"] = Node()
        channel.denied = "$root/denied"
        assertEquals(setOf("link", "pipe"), files.list("").filter { it.blocked }.map { it.path }.toSet())
        for (path in listOf("link/secret", "pipe", "/absolute", "../other", "win\\other", "C:/other")) {
            failure<SecurityException> { files.stat(path) }
        }
        failure<SecurityException> { files.remove("link", false) }
        failure<NotDirectoryException> { files.stat("regular/child") }
        assertEquals(ChannelSftp.SSH_FX_PERMISSION_DENIED, failure<SftpException> { files.stat("denied") }.id)
        assertNull(files.stat("missing/deeper"))
        val revision = files.stat("regular")?.revision
        channel.nodes.getValue("$root/regular").permissions = 0x180
        assertTrue(revision != files.stat("regular")?.revision)
        channel.resolvedRoot = "/other"
        failure<SecurityException> { files.list("") }
    }

    @Test
    fun stagesOnlyNewFilesPreservesPermissionsAndNeverRecursivelyRemoves() = runTest {
        val channel = FakeSftp()
        val files = channel.files
        val stage = TXN_PREFIX + "test"
        val path = "$stage/new"
        channel.nodes["/tree\\root*/original"] = Node(permissions = 0x3ED)
        files.mkdir(stage)
        files.put(path, "new".encodeToByteArray())
        failure<FileAlreadyExistsException> { files.put(path, "clobber".encodeToByteArray()) }
        failure<IllegalArgumentException> { files.put("not-staged", byteArrayOf()) }
        failure<FileAlreadyExistsException> { files.rename(path, "original") }
        files.copyMode("original", path)
        assertEquals(0x1ED, channel.nodes["/tree\\root*/$path"]?.permissions ?: -1)
        channel.denyMode = true
        assertEquals(ChannelSftp.SSH_FX_PERMISSION_DENIED, failure<SftpException> { files.copyMode("original", path) }.id)
        assertEquals(0x3ED, channel.nodes["/tree\\root*/original"]?.permissions ?: -1)
        assertEquals(0x1ED, channel.nodes["/tree\\root*/$path"]?.permissions ?: -1)
        files.mkdir("$stage/old-0")
        files.mkdir("$stage/old-0/nested")
        files.rename(path, "$stage/old-0/nested/new")
        failure<SftpException> { files.remove(stage, true) }
        val nested = files.list("$stage/old-0").single()
        assertTrue(nested.directory && !nested.blocked)
        val file = files.list(nested.path).single()
        assertEquals("new", files.read(file.path).decodeToString())
        files.remove(file.path, false)
        files.remove(nested.path, true)
        files.remove("$stage/old-0", true)
        files.remove(stage, true)
        assertNull(files.stat(stage))
    }

    private suspend inline fun <reified T : Throwable> failure(crossinline block: suspend () -> Unit): T {
        return try {
            block()
            throw AssertionError("Expected ${T::class.java.simpleName}")
        } catch (error: Throwable) {
            if (error is T) error else throw error
        }
    }

    private enum class Kind { DIRECTORY, REGULAR, LINK, SPECIAL }
    private data class Node(
        val kind: Kind = Kind.REGULAR,
        val bytes: ByteArray = byteArrayOf(),
        var permissions: Int = 0x1FF,
    )

    private class FakeSftp : ChannelSftp(), SftpConnection {
        var configuredRoot = "/configured"
        var resolvedRoot = "/tree\\root*"
        var channelRequests = 0
        var realpathRequests = 0
        var denied: String? = null
        var denyMode = false
        var denyTakingName: String? = null
        var denyPrivateFileRemoval = false
        val nodes = mutableMapOf(resolvedRoot to Node(Kind.DIRECTORY))
        val files = SftpFiles(this) { configuredRoot }

        override suspend fun <T> withChannel(block: (ChannelSftp) -> T): T {
            channelRequests++
            return block(this)
        }
        override fun realpath(path: String): String {
            realpathRequests++
            assertEquals(configuredRoot, path)
            return resolvedRoot
        }
        override fun lstat(path: String): SftpATTRS = attrs(node(unquote(path)))
        override fun ls(path: String): Vector<LsEntry> {
            val dir = unquote(path).removeSuffix("/.")
            val prefix = "$dir/"
            val constructor = LsEntry::class.java.getDeclaredConstructor(String::class.java, String::class.java, SftpATTRS::class.java)
                .apply { isAccessible = true }
            return Vector(nodes.filterKeys { it.startsWith(prefix) && '/' !in it.removePrefix(prefix) }.map { (key, node) ->
                constructor.newInstance(key.removePrefix(prefix), "", attrs(node))
            })
        }
        override fun mkdir(path: String) { nodes[path] = Node(Kind.DIRECTORY) }
        override fun get(src: String): InputStream = node(unquote(src)).bytes.inputStream()
        override fun put(src: InputStream, dst: String, mode: Int) { nodes[unquote(dst)] = Node(bytes = src.readBytes()) }
        var openSsh = false
        var beforeLink: (String) -> Unit = {}
        var afterLink: (String) -> Unit = {}
        var afterRename: (String) -> Unit = {}
        override fun getExtension(key: String): String? = if (openSsh) "1" else null
        override fun hardlink(oldpath: String, newpath: String) {
            val target = unquote(newpath)
            beforeLink(target)
            if (target in nodes) throw SftpException(SSH_FX_FAILURE, "Existing target")
            nodes[target] = node(unquote(oldpath))
            afterLink(target)
        }
        override fun rename(oldpath: String, newpath: String) {
            val source = unquote(oldpath)
            val destination = unquote(newpath)
            refuseTakingName(source)
            if (!openSsh && destination in nodes) throw SftpException(SSH_FX_FAILURE, "Existing target")
            nodes[destination] = nodes.remove(source) ?: error("Missing source")
            afterRename(source)
        }
        override fun rm(path: String) {
            val source = unquote(path)
            refuseTakingName(source)
            if (denyPrivateFileRemoval && source.removePrefix("$resolvedRoot/").startsWith(TXN_PREFIX)) {
                throw SftpException(SSH_FX_PERMISSION_DENIED, "Release of private name denied")
            }
            nodes.remove(source)
        }
        private fun refuseTakingName(path: String) {
            if (path == denyTakingName) throw SftpException(SSH_FX_PERMISSION_DENIED, "Release of source name denied")
        }
        override fun rmdir(path: String) {
            val dir = unquote(path)
            if (nodes.keys.any { it.startsWith("$dir/") }) throw SftpException(SSH_FX_FAILURE, "Not empty")
            nodes.remove(dir)
        }
        override fun chmod(permissions: Int, path: String) {
            if (denyMode) throw SftpException(SSH_FX_PERMISSION_DENIED, "Denied")
            node(unquote(path)).permissions = permissions
        }
        private fun node(path: String): Node {
            if (path == denied) throw SftpException(SSH_FX_PERMISSION_DENIED, "Denied")
            return nodes[path] ?: throw SftpException(SSH_FX_NO_SUCH_FILE, "Absent")
        }
        private fun attrs(node: Node) = object : SftpATTRS() {
            override fun isDir(): Boolean = node.kind == Kind.DIRECTORY
            override fun isReg(): Boolean = node.kind == Kind.REGULAR
            override fun isLink(): Boolean = node.kind == Kind.LINK
            override fun getPermissions(): Int = node.permissions
            override fun getSize(): Long = node.bytes.size.toLong()
            override fun getMTime(): Int = 42
        }
        private fun unquote(path: String): String = buildString {
            var index = 0
            while (index < path.length) {
                val char = path[index++]
                assertTrue(char != '*' && char != '?')
                append(if (char == '\\') path[index++] else char)
            }
        }
    }
}
