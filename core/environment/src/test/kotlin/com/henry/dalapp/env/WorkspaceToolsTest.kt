package com.henry.dalapp.env

import com.henry.dalapp.agent.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.file.Files

class WorkspaceToolsTest {
    @get:Rule val tempFolder = TemporaryFolder()
    private fun args(text: String) = Json.parseToJsonElement(text).jsonObject
    private fun ToolExecutionResult.body() = args(contentJson)
    private fun ToolExecutionResult.receipt(tool: String) = AgentMessage(
        role = MessageRole.TOOL, toolName = tool, toolStatus = status, content = contentJson,
    )
    private suspend fun Map<String, AgentTool>.call(tool: String, json: String) = getValue(tool).execute(args(json))
    private fun WorkspacePort.registry(memory: FileSpace? = null) = createTools(memory).associateBy { it.definition.name }

    @Test fun singleRegistrySeparatesScopesAndPublishesOnlyLocalOutputs() = runTest {
        val root = tempFolder.newFolder("workspace")
        val memory = tempFolder.newFolder("memory")
        val space = FileSpace.markdown(memory) { }
        val workspace = LocalDirectoryWorkspace(root)
        val tools = workspace.registry(space)
        assertEquals(setOf("ls", "glob", "grep", "read", "write", "apply_patch", "delete", "move"), tools.keys)
        assertEquals(setOf("ls", "glob", "grep", "read"), tools.filterValues { it.definition.readOnly }.keys)
        val write = tools.call("write", """{"path":"one.md","content":"1\nhello\n3"}""")
        assertEquals(listOf("one.md"), localWorkspaceOutputs(write.receipt("write")))
        val read = tools.call("read", """{"path":"one.md","offset":2,"limit":1}""")
        assertEquals("2\thello", read.body().getValue("content").jsonPrimitive.content)
        val privateWrite = tools.call("write", """{"scope":"memory","path":"one.md","content":"secret"}""")
        assertTrue(localWorkspaceOutputs(privateWrite.receipt("write")).isEmpty())
        assertEquals("secret", memory.resolve("one.md").readText())
        assertEquals("1\nhello\n3", root.resolve("one.md").readText())
        assertEquals(0, tools.call("grep", """{"pattern":"secret"}""").body().getValue("returned").jsonPrimitive.int)
        assertEquals(1, tools.call("grep", """{"pattern":"secret","scope":"memory"}""").body().getValue("returned").jsonPrimitive.int)
        val patch = tools.call("apply_patch", """{"files":[{"path":"one.md","edits":[{"oldString":"hello","newString":"updated"}]},{"path":"notes/two.md","content":"new"}]}""")
        val receipt = patch.receipt("apply_patch")
        assertEquals(listOf("one.md", "notes/two.md"), localWorkspaceOutputs(receipt))
        assertEquals("1\nupdated\n3", root.resolve("one.md").readText())
        assertTrue(localWorkspaceOutputs(receipt.copy(role = MessageRole.ASSISTANT)).isEmpty())
        assertTrue(localWorkspaceOutputs(receipt.copy(toolName = ToolNames.SHELL)).isEmpty())
        assertTrue(localWorkspaceOutputs(receipt.copy(toolStatus = ToolOutcomeStatus.FAILED)).isEmpty())
        assertTrue(localWorkspaceOutputs(receipt.copy(content = """{"ok":true,"path":"one.md"}""")).isEmpty())
        val missingScope = JsonObject(args(receipt.content) - "scope")
        assertTrue(localWorkspaceOutputs(receipt.copy(content = missingScope.toString())).isEmpty())
        for (marker in listOf(JsonPrimitive("ssh"), JsonNull, JsonPrimitive(0))) {
            val mismatched = JsonObject(args(receipt.content) + ("workspace" to marker))
            assertTrue(localWorkspaceOutputs(receipt.copy(content = mismatched.toString())).isEmpty())
        }
    }

    @Test fun sharedScopeIsIndependentAndPreparedWritesDetectConcurrentChanges() = runTest {
        val root = tempFolder.newFolder("shared-test-workspace")
        val shared = FileSpace.markdown(tempFolder.newFolder("shared-test-notes")) { }
        val workspace = LocalDirectoryWorkspace(root)
        val tools = workspace.createTools(shared = shared).associateBy { it.definition.name }
        val write = tools.call("write", """{"scope":"shared","path":"note.md","content":"original"}""")
        assertEquals(ToolOutcomeStatus.SUCCEEDED, write.status)
        assertTrue(localWorkspaceOutputs(write.receipt("write")).isEmpty())
        assertEquals(ToolOutcomeStatus.FAILED, tools.call("read", """{"scope":"memory","path":"note.md"}""").status)
        assertEquals(ToolOutcomeStatus.FAILED, workspace.registry().call("read", """{"scope":"shared","path":"note.md"}""").status)
        assertEquals(ToolOutcomeStatus.SUCCEEDED, tools.call("read", """{"scope":"shared","path":"note.md"}""").status)
        val prepared = tools.getValue("write").prepare(args("""{"scope":"shared","path":"note.md","content":"stale"}"""))
        assertTrue(shared.editDocument("note.md", "latest") { it == "original" })
        assertEquals(ToolOutcomeStatus.FAILED, prepared().status)
        assertEquals("latest", shared.readDocument("note.md"))
        assertFalse(root.resolve("note.md").exists())
    }

    @Test fun sshNeverReceivesMemoryPathsAndDoesNotPublishLocalFiles() = runTest {
        val remoteRoot = tempFolder.newFolder("remote")
        val local = tempFolder.newFolder("memory")
        val remote = LocalDirectoryWorkspace(remoteRoot, EnvironmentStatus("ssh", "SSH", EnvironmentKind.SSH_REMOTE, "/home", true))
        val tools = remote.registry(FileSpace.markdown(local) {})
        val write = tools.call("write", """{"path":"remote.txt","content":"ok"}""")
        assertTrue(localWorkspaceOutputs(write.receipt("write")).isEmpty())
        val memory = tools.call("write", """{"scope":"memory","path":"note.md","content":"private"}""")
        assertEquals(ToolOutcomeStatus.SUCCEEDED, memory.status)
        assertEquals(listOf("remote.txt"), remoteRoot.list()!!.toList())
        assertEquals("private", local.resolve("note.md").readText())
        for (payload in listOf("""{"scope":"memory","path":"note.txt","content":"bad"}""",
            """{"scope":"other","path":"note.md","content":"bad"}""", """{"scope":null,"path":"note.md","content":"bad"}""")) {
            assertEquals(ToolOutcomeStatus.FAILED, tools.call("write", payload).status)
        }
        assertEquals(listOf("note.md"), local.list()!!.toList())
    }

    @Test fun failedOrPartialRereadCannotAuthorizeStaleOverwriteAndUnaffectedPatchCanRebase() = runTest {
        val root = tempFolder.newFolder()
        val file = root.resolve("book.md").apply { writeText("chapter\nnotes\nend") }
        val tools = LocalDirectoryWorkspace(root).registry()
        tools.call("read", """{"path":"book.md"}""")
        file.writeText("new chapter\nnotes\nend")
        assertEquals(ToolOutcomeStatus.FAILED, tools.call("read", """{"path":"book.md","offset":99}""").status)
        val overwrite = """{"path":"book.md","content":"stale"}"""
        assertEquals(JsonPrimitive("workspace_conflict"), tools.call("write", overwrite).body()["error"])
        tools.call("read", """{"path":"book.md","offset":3,"limit":1}""")
        assertEquals(JsonPrimitive("workspace_conflict"), tools.call("write", overwrite).body()["error"])
        val patched = tools.call("apply_patch", """{"files":[{"path":"book.md","edits":[{"oldString":"notes","newString":"new notes"}]}]}""")
        assertEquals(JsonPrimitive("applied"), patched.body()["phase"])
        assertEquals("new chapter\nnew notes\nend", file.readText())
        file.writeText("new chapter\nuser notes\nend")
        val bad = tools.call("apply_patch", """{"files":[{"path":"book.md","edits":[{"startLine":2,"endLine":2,"newString":"stale"}]}]}""")
        assertEquals(JsonPrimitive("workspace_conflict"), bad.body()["error"])
        assertEquals("new chapter\nuser notes\nend", file.readText())
        tools.call("read", """{"path":"book.md","limit":1}""")
        tools.call("read", """{"path":"book.md","offset":2}""")
        assertEquals(ToolOutcomeStatus.SUCCEEDED, tools.call("write", overwrite).status)
    }

    @Test fun rebasingAQuoteDoesNotAuthorizeQueuedLineNumbersOrWholeFileWrites() = runTest {
        val root = tempFolder.newFolder()
        val file = root.resolve("list.md").apply { writeText("Header\nPrice: 10") }
        val tools = LocalDirectoryWorkspace(root).registry()
        tools.call("read", """{"path":"list.md"}""")
        file.writeText("Header\nStock: 8\nPrice: 10")
        val edit = tools.call("apply_patch", """{"files":[
            {"path":"list.md","edits":[{"oldString":"Price: 10","newString":"Price: 20"}]},
            {"path":"other.md","content":"separate"}
        ]}""")
        assertEquals(ToolOutcomeStatus.SUCCEEDED, edit.status)
        assertEquals(listOf(JsonPrimitive("list.md")), edit.body().getValue("rebasedPaths").jsonArray.toList())
        val stale = """{"files":[{"path":"list.md","edits":[{"startLine":2,"endLine":2,"newString":"Price: 20"}]}]}"""
        assertEquals(JsonPrimitive("workspace_conflict"), tools.call("apply_patch", stale).body()["error"])
        val write = """{"path":"list.md","content":"reviewed"}"""
        tools.call("read", """{"path":"list.md","offset":3}""")
        assertEquals(JsonPrimitive("workspace_conflict"), tools.call("write", write).body()["error"])
        assertEquals("Header\nStock: 8\nPrice: 20", file.readText())
        assertEquals(ToolOutcomeStatus.SUCCEEDED, tools.call("delete", """{"path":"other.md"}""").status)
        tools.call("read", """{"path":"list.md","limit":2}""")
        assertEquals(ToolOutcomeStatus.SUCCEEDED, tools.call("write", write).status)
    }

    @Test fun rereadingFragmentsOfTheSameVersionRequiresEveryColumn() = runTest {
        val root = tempFolder.newFolder()
        val file = root.resolve("note.md").apply { writeText("before") }
        val tools = LocalDirectoryWorkspace(root).registry()
        tools.call("read", """{"path":"note.md"}""")
        file.writeText("abcdef")
        val overwrite = """{"path":"note.md","content":"replaced"}"""
        tools.call("read", """{"path":"note.md","endColumn":2}""")
        tools.call("read", """{"path":"note.md","column":4}""")
        assertEquals(JsonPrimitive("workspace_conflict"), tools.call("write", overwrite).body()["error"])
        tools.call("read", """{"path":"note.md","endColumn":3}""")
        assertEquals(ToolOutcomeStatus.SUCCEEDED, tools.call("write", overwrite).status)
        assertEquals("replaced", file.readText())
    }

    @Test fun aNewQuoteCanBeUsedAfterRereadingItsCompleteRow() = runTest {
        val root = tempFolder.newFolder()
        val file = root.resolve("note.md").apply { writeText("alpha\nbeta\ngamma") }
        val tools = LocalDirectoryWorkspace(root).registry()
        tools.call("read", """{"path":"note.md"}""")
        file.writeText("alpha\nrevised\ngamma")
        val patch = """{"files":[{"path":"note.md","edits":[{"oldString":"revised","newString":"updated"}]}]}"""
        assertEquals(JsonPrimitive("workspace_conflict"), tools.call("apply_patch", patch).body()["error"])
        tools.call("read", """{"path":"note.md","offset":2,"limit":1}""")
        assertEquals(ToolOutcomeStatus.SUCCEEDED, tools.call("apply_patch", patch).status)
        assertEquals("alpha\nupdated\ngamma", file.readText())
    }

    @Test fun approvalChecksAllOriginalPathsBeforePublishingAnything() = runTest {
        val root = tempFolder.newFolder()
        val original = root.resolve("note.md").apply { writeText("before") }
        val tools = LocalDirectoryWorkspace(root).registry()
        val pending = tools.getValue("apply_patch").prepare(args("""{"files":[{"path":"new/first.md","content":"a"},{"path":"note.md","delete":true}]}"""))
        assertFalse(root.resolve("new").exists())
        original.writeText("edited")
        assertEquals(JsonPrimitive("workspace_conflict"), pending().body()["error"])
        assertEquals("edited", original.readText())
        assertEquals(listOf("note.md"), root.list()!!.toList())
        val create = tools.getValue("write").prepare(args("""{"path":"just-added.md","content":"new"}"""))
        root.resolve("just-added.md").writeText("user")
        assertEquals(ToolOutcomeStatus.FAILED, create().status)
        assertEquals("user", root.resolve("just-added.md").readText())
    }

    @Test fun aSiblingCanCreateTheParentButCannotClaimTheRequestedPath() = runTest {
        val root = tempFolder.newFolder()
        val tools = LocalDirectoryWorkspace(root).registry()
        tools.call("ls", """{"path":""}""")
        val pending = tools.getValue("write").prepare(args("""{"path":"shared/first.md","content":"first"}"""))
        val shared = root.resolve("shared").apply { mkdir() }
        shared.resolve("second.md").writeText("second")
        assertEquals(ToolOutcomeStatus.SUCCEEDED, pending().status)
        assertEquals("second", shared.resolve("second.md").readText())
        root.resolve("later.md").writeText("external")
        val overwrite = tools.call("write", """{"path":"later.md","content":"stale"}""")
        assertEquals(JsonPrimitive("workspace_conflict"), overwrite.body()["error"])
        assertEquals("external", root.resolve("later.md").readText())
    }

    @Test fun invalidSecondFileDoesNotChangeFirstAndReportsPreciseIssue() = runTest {
        val root = tempFolder.newFolder()
        val tools = LocalDirectoryWorkspace(root).registry()
        root.resolve("old.md").writeText("foo\nfoo")
        val bad = tools.call("apply_patch", """{"files":[{"path":"new.md","content":"a"},{"path":"old.md","edits":[{"oldString":"foo","newString":"bar"}]}]}""")
        assertEquals(ToolOutcomeStatus.FAILED, bad.status)
        val issue = bad.body().getValue("issue").jsonObject
        assertEquals(JsonPrimitive(1), issue["fileIndex"])
        assertEquals(JsonPrimitive(0), issue["editIndex"])
        assertEquals(2, issue.getValue("candidates").jsonArray.size)
        assertFalse(root.resolve("new.md").exists())
        assertEquals("foo\nfoo", root.resolve("old.md").readText())
    }

    @Test fun moveEditAndDirectoryOverwriteHonorNoOpAndRecursiveCounts() = runTest {
        val root = tempFolder.newFolder()
        root.resolve("a.md").writeText("old")
        val tools = LocalDirectoryWorkspace(root).registry()
        val patch = tools.call("apply_patch", """{"files":[{"path":"a.md","moveTo":"src/a.md","edits":[{"startLine":1,"endLine":1,"newString":"edited"}]},{"path":"src/b.md","content":""}]}""")
        assertEquals(JsonPrimitive(1), patch.body()["movedCount"])
        assertFalse(root.resolve("a.md").exists())
        assertEquals("edited", root.resolve("src/a.md").readText())
        root.resolve("dst").mkdir()
        root.resolve("dst/old.md").writeText("discard")
        val occupied = tools.call("move", """{"fromPath":"src","toPath":"dst"}""")
        assertEquals(ToolOutcomeStatus.FAILED, occupied.status)
        assertEquals(JsonPrimitive("destination_exists"), occupied.body()["error"])
        assertEquals(JsonPrimitive("dst"), occupied.body()["path"])
        assertEquals("discard", root.resolve("dst/old.md").readText())
        assertEquals(JsonPrimitive(true), tools.call("move", """{"fromPath":"src","toPath":"src"}""").body()["noOp"])
        val moved = tools.call("move", """{"fromPath":"src","toPath":"dst","overwrite":true}""")
        assertEquals(JsonPrimitive(2), moved.body()["movedCount"])
        assertFalse(root.resolve("dst/old.md").exists())
        assertEquals(JsonPrimitive(2), tools.call("delete", """{"path":"dst"}""").body()["removedCount"])
        assertTrue(root.list()!!.isEmpty())
    }

    @Test fun committedParentsAndMovedContentBecomeTheNewBaseline() = runTest {
        val root = tempFolder.newFolder()
        val tools = LocalDirectoryWorkspace(root).registry()
        tools.call("ls", """{"path":""}""")
        tools.call("write", """{"path":"src/item.md","content":"old"}""")
        assertEquals(ToolOutcomeStatus.SUCCEEDED, tools.call("move", """{"fromPath":"src","toPath":"dst"}""").status)
        val file = root.resolve("dst/item.md")
        val time = Files.getLastModifiedTime(file.toPath())
        file.writeText("new")
        Files.setLastModifiedTime(file.toPath(), time)
        assertEquals(JsonPrimitive("workspace_conflict"), tools.call("delete", """{"path":"dst"}""").body()["error"])
        assertEquals("new", file.readText())
    }

    @Test fun invalidPathsCannotTouchOtherSpacesAndLinksAreNotFollowed() = runTest {
        val root = tempFolder.newFolder()
        val outside = tempFolder.newFolder()
        outside.resolve("secret.md").writeText("safe")
        val tools = LocalDirectoryWorkspace(root).registry()
        for (path in listOf("", ".", "/", "..", "../secret.md", "/etc", "dir/../file", "C:/data", ".dalapp-txn-test")) {
            assertEquals(ToolOutcomeStatus.FAILED, tools.call("delete", """{"path":"$path"}""").status)
        }
        if (java.io.File.separatorChar == '/') {
            Files.createSymbolicLink(root.resolve("link").toPath(), outside.toPath())
            assertEquals(ToolOutcomeStatus.FAILED, tools.call("read", """{"path":"link/secret.md"}""").status)
            assertEquals(ToolOutcomeStatus.FAILED, tools.call("delete", """{"path":"link"}""").status)
            val search = tools.call("grep", """{"pattern":"safe"}""").body()
            assertEquals(JsonPrimitive(false), search["searchComplete"])
            assertEquals(JsonPrimitive(0), search["returned"])
        }
        assertEquals("safe", outside.resolve("secret.md").readText())
    }

    @Test fun twelveSmallReadsOverlapAndAllVersionsProtectLaterMutations() = runBlocking {
        val root = tempFolder.newFolder().toPath()
        val paths = (1..12).map { "file-$it.txt" }
        paths.forEach { Files.writeString(root.resolve(it), "original") }
        val entered = paths.associateWith { CompletableDeferred<Unit>() }
        val leave = CompletableDeferred<Unit>()
        val local = LocalFiles(root, EnvironmentKind.SERVER_WORKSPACE)
        val backend = object : FileBackend by local {
            override suspend fun read(path: String, expectedSize: Long?): ByteArray {
                entered.getValue(path).complete(Unit)
                leave.await()
                return local.read(path, expectedSize)
            }
        }
        val workspace = object : WorkspacePort {
            override val status = EnvironmentStatus(LOCAL_WORKSPACE_ID, "server", EnvironmentKind.SERVER_WORKSPACE,
                root.toString(), true)
            override val files = FileSpace(backend)
        }
        val tools = workspace.registry()
        withTimeout(10_000) {
            val reads = paths.map { path -> async { tools.call(ToolNames.READ, """{"path":"$path"}""") } }
            entered.values.forEach { it.await() }
            leave.complete(Unit)
            assertEquals(List(paths.size) { ToolOutcomeStatus.SUCCEEDED }, reads.awaitAll().map { it.status })
        }
        for (path in paths) {
            val file = root.resolve(path)
            val before = Files.getLastModifiedTime(file)
            Files.writeString(file, "external")
            Files.setLastModifiedTime(file, before)
            val result = tools.call(ToolNames.DELETE, """{"path":"$path"}""")
            assertEquals(JsonPrimitive("workspace_conflict"), result.body()["error"])
            assertEquals("external", Files.readString(file))
        }
    }

    @Test fun aFileGrowingAfterStatDoesNotPublishAnObservation() = runTest {
        val root = tempFolder.newFolder().toPath()
        val path = "changing.txt"
        val file = root.resolve(path)
        Files.writeString(file, "before")
        val local = LocalFiles(root, EnvironmentKind.SERVER_WORKSPACE)
        val growOnRead = java.util.concurrent.atomic.AtomicBoolean()
        val backend = object : FileBackend by local {
            override suspend fun read(path: String, expectedSize: Long?): ByteArray {
                if (growOnRead.getAndSet(false)) Files.writeString(file, "larger contents")
                return local.read(path, expectedSize)
            }
        }
        val workspace = object : WorkspacePort {
            override val status = EnvironmentStatus(LOCAL_WORKSPACE_ID, "server", EnvironmentKind.SERVER_WORKSPACE,
                root.toString(), true)
            override val files = FileSpace(backend)
        }
        val tools = workspace.registry()
        val argument = """{"path":"$path"}"""
        assertEquals(ToolOutcomeStatus.SUCCEEDED, tools.call(ToolNames.READ, argument).status)
        growOnRead.set(true)
        assertEquals(ToolOutcomeStatus.FAILED, tools.call(ToolNames.READ, argument).status)
        assertEquals(JsonPrimitive("workspace_conflict"), tools.call(ToolNames.DELETE, argument).body()["error"])
        val reread = tools.call(ToolNames.READ, argument)
        assertEquals(ToolOutcomeStatus.SUCCEEDED, reread.status)
        assertEquals(JsonPrimitive("1\tlarger contents"), reread.body()["content"])
    }

    @Test fun editorReadsOnlyTextAndCannotOverwriteALaterToolWrite() = runTest {
        val root = tempFolder.newFolder()
        val workspace = LocalDirectoryWorkspace(root)
        val files = workspace.files
        val binary = byteArrayOf(0xff.toByte(), 1)
        root.resolve("binary.dat").writeBytes(binary)
        assertTrue(runCatching { files.readDocument("binary.dat") }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { files.editDocument("picture.png", "text") { true } }.exceptionOrNull() is IllegalArgumentException)
        assertFalse(root.resolve("picture.png").exists())
        assertArrayEquals(binary, root.resolve("binary.dat").readBytes())
        val path = " folder/ draft.txt"
        assertTrue(files.editDocument(path, "before") { it == null })
        val original = files.readDocument(path)
        assertEquals("before", original)
        val result = workspace.registry().call("write", """{"path":"$path","content":"after"}""")
        assertEquals(ToolOutcomeStatus.SUCCEEDED, result.status)
        assertFalse(files.editDocument(path, "stale") { it == original })
        assertEquals("after", files.readDocument(path))
    }

    @Test fun onlySuccessfulWorkspaceImagesBecomeObservationsAndAttachments() = runTest {
        val root = tempFolder.newFolder()
        val image = root.resolve("picture.png").apply { writeBytes(byteArrayOf(1)) }
        val local = LocalDirectoryWorkspace(root)
        val memory = FileSpace.markdown(tempFolder.newFolder()) { }
        val copy = MessageAttachment(name = image.name, mimeType = "image/png", localPath = "/private/copy.png",
            kind = AttachmentKind.IMAGE, sizeBytes = 1)
        val tools = local.createTools(memory, ImageSnapshot { _, _, bytes ->
            require(bytes.single() == 1.toByte())
            copy
        }).associateBy { it.definition.name }
        val args = """{"path":"picture.png"}"""
        val result = tools.call("read_image", args)
        assertEquals(listOf(copy), result.attachments)
        assertFalse(result.contentJson.contains(copy.localPath))
        assertEquals(ToolOutcomeStatus.FAILED, tools.call("read_image", """{"path":"picture.png","scope":"memory"}""").status)
        image.writeBytes(byteArrayOf(2))
        assertEquals(ToolOutcomeStatus.FAILED, tools.call("read_image", args).status)
        assertEquals(JsonPrimitive("workspace_conflict"), tools.call("delete", args).body()["error"])
        assertTrue(image.exists())
    }

    @Test fun movingLargeBinaryFilesDoesNotNeedATextOrImageBuffer() = runTest {
        val root = tempFolder.newFolder()
        val file = root.resolve("large.bin")
        java.io.RandomAccessFile(file, "rw").use { it.setLength(MessageAttachment.MAX_BYTES + 1L) }
        val tools = LocalDirectoryWorkspace(root).registry()
        val move = tools.call("move", """{"fromPath":"large.bin","toPath":"data/large.bin"}""")
        assertEquals(ToolOutcomeStatus.SUCCEEDED, move.status)
        assertEquals(MessageAttachment.MAX_BYTES + 1L, root.resolve("data/large.bin").length())
        assertEquals(ToolOutcomeStatus.SUCCEEDED, tools.call("delete", """{"path":"data"}""").status)
        assertTrue(root.list()!!.isEmpty())
    }

    @Test fun privateFilesPublishAndRestoreOnAFileSystemWithoutHardLinks() = runTest {
        // The host JVM's default filesystem normally allows links. The JDK ZIP provider does not.
        val archive = tempFolder.root.resolve("private.zip").toPath()
        java.nio.file.FileSystems.newFileSystem(archive, mapOf("create" to "true")).use { fs ->
            val root = fs.getPath("/memory")
            val files = LocalFiles(root)
            val stage = "$TXN_PREFIX${java.util.UUID.randomUUID()}"
            val path = "团队规划.md"
            files.mkdir(stage)
            files.put("$stage/new", "first".encodeToByteArray())
            files.rename("$stage/new", path)
            assertNull(files.stat("$stage/new"))
            files.put("$stage/next", "second".encodeToByteArray())
            val conflict = runCatching { files.rename("$stage/next", path) }.exceptionOrNull()
            assertTrue(conflict is java.nio.file.FileAlreadyExistsException)
            assertEquals("first", Files.readString(root.resolve(path)))
            files.rename(path, "$stage/old")
            files.rename("$stage/next", path)
            assertEquals("second", Files.readString(root.resolve(path)))
            files.rename(path, "$stage/next")
            files.rename("$stage/old", path)
            assertEquals("first", Files.readString(root.resolve(path)))
        }
    }

    @Test fun failedPublicationDoesNotExposePrivatePathsOrLeaveStagingBehind() = runTest {
        val root = tempFolder.newFolder()
        val local = LocalFiles(root.toPath())
        val backend = object : FileBackend by local {
            override suspend fun rename(from: String, to: String) {
                throw java.nio.file.AccessDeniedException(root.resolve(from).path, root.resolve(to).path, null)
            }
        }
        val memory = FileSpace(backend) { error("A failed publication must not reach the index") }
        val tools = LocalDirectoryWorkspace(tempFolder.newFolder()).registry(memory)
        for ((tool, args) in listOf(
            "write" to """{"scope":"memory","path":"团队规划.md","content":"first"}""",
            "apply_patch" to """{"scope":"memory","files":[{"path":"team.md","content":"first"}]}""",
        )) {
            val result = tools.call(tool, args)
            assertEquals(ToolOutcomeStatus.FAILED, result.status)
            val body = result.body()
            assertEquals(JsonPrimitive("file_operation_failed"), body["error"])
            assertEquals(JsonPrimitive(java.nio.file.AccessDeniedException::class.java.simpleName), body["message"])
            if (tool == "apply_patch") assertEquals(body["message"], body.getValue("issue").jsonObject["message"])
            assertTrue(root.list()!!.isEmpty())
        }
    }

    @Test fun unverifiableRenameKeepsBackupAndRecoveryMapOutOfLookups() = runTest {
        val root = tempFolder.newFolder()
        root.resolve("old.md").writeText("old")
        val local = LocalFiles(root.toPath())
        var offline = false
        val backend = object : FileBackend by local {
            override suspend fun rename(from: String, to: String) {
                local.rename(from, to)
                offline = true
                throw IOException("lost reply")
            }
            override suspend fun stat(path: String): FileEntry? {
                if (offline) throw IOException("offline")
                return local.stat(path)
            }
        }
        val tools = LocalDirectoryWorkspace(tempFolder.newFolder()).registry(FileSpace(backend) {})
        val result = tools.call("delete", """{"scope":"memory","path":"old.md"}""").body()
        assertEquals(JsonPrimitive("rollback_unconfirmed"), result["error"])
        val dir = root.resolve(result.getValue("recoveryPath").jsonPrimitive.content)
        val step = args(dir.resolve("plan.json").readText()).getValue("steps").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive("old.md"), step["path"])
        assertEquals("old", dir.resolve(step.getValue("backup").jsonPrimitive.content).readText())
        offline = false
        assertEquals(JsonPrimitive(0), tools.call("ls", """{"path":"","scope":"memory"}""").body()["total"])
    }

    @Test fun rollbackPreservesAnInterveningEditAndTheOriginalBackup() = runTest {
        val root = tempFolder.newFolder()
        val document = root.resolve("draft.md").apply { writeText("original") }
        val space = FileSpace.markdown(root) {
            val published = Files.getLastModifiedTime(document.toPath())
            document.writeText("user")
            Files.setLastModifiedTime(document.toPath(), published)
            throw IOException("index unavailable")
        }
        val tools = LocalDirectoryWorkspace(tempFolder.newFolder()).registry(space)
        val failed = tools.call("write", """{"scope":"memory","path":"draft.md","content":"tool"}""").body()
        assertEquals(JsonPrimitive("rollback_unconfirmed"), failed["error"])
        assertEquals("user", document.readText())
        val recovery = root.resolve(failed.getValue("recoveryPath").jsonPrimitive.content)
        val step = args(recovery.resolve("plan.json").readText()).getValue("steps").jsonArray.single().jsonObject
        assertEquals("original", recovery.resolve(step.getValue("backup").jsonPrimitive.content).readText())
    }

    @Test fun failedIndexCommitAndLostRenameReplyBothRestoreOriginals() = runTest {
        for (lostReply in listOf(false, true)) {
            val root = tempFolder.newFolder()
            val original = root.resolve("old.md").apply { writeText("old") }
            val local = LocalFiles(root.toPath())
            var failOnce = lostReply
            val backend = object : FileBackend by local {
                override suspend fun rename(from: String, to: String) {
                    local.rename(from, to)
                    if (failOnce && from == "old.md") {
                        failOnce = false
                        throw IOException("lost reply")
                    }
                }
            }
            val space = FileSpace(backend) { throw IOException("index unavailable") }
            val tools = LocalDirectoryWorkspace(tempFolder.newFolder()).registry(space)
            val result = tools.call("apply_patch", """{"scope":"memory","files":[{"path":"new/section.md","content":"created"},{"path":"old.md","delete":true}]}""")
            assertEquals(ToolOutcomeStatus.FAILED, result.status)
            assertFalse("recoveryPath" in result.body())
            assertEquals(listOf("old.md"), root.list()!!.toList())
            assertEquals("old", original.readText())
        }
    }
}
