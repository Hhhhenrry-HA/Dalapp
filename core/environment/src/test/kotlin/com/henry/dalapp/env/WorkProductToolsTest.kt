package com.henry.dalapp.env

import com.henry.dalapp.agent.*
import com.henry.dalapp.env.office.samplePresentation
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorkProductToolsTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun args(json: String) = Json.parseToJsonElement(json).jsonObject
    private fun ToolExecutionResult.receipt(name: String) = AgentMessage(
        role = MessageRole.TOOL, toolName = name, toolStatus = status, content = contentJson,
    )
    private fun tools(home: WorkspacePort, attachments: TurnAttachmentTool? = null) = assembleAssistantTools(
        ModelPreset(name = "agent"), TurnWorkspaces(home, "remote", listOf(
            RemoteTarget("remote", "server") { error("Never open SSH for home files") },
        )), turnAttachmentTool = attachments, entry = AssistantEntry.Private,
    )
    private suspend fun ToolRegistry.call(name: String, json: String) = checkNotNull(find(name)).execute(args(json))

    @Test fun editAndPublishThenReviseInAnotherTurnWithoutReattaching() = runTest {
        val root = temporary.newFolder()
        val home = LocalDirectoryWorkspace(root)
        val original = samplePresentation()
        val file = MessageAttachment("source", "报告.pptx", "application/octet-stream", "private", sizeBytes = original.size.toLong())
        val first = tools(home, TurnAttachmentTool(listOf(file)) { _, offset, length ->
            original.copyOfRange(offset.toInt(), offset.toInt() + length)
        })
        val imported = first.call(IMPORT_ATTACHMENT_TOOL_NAME, """{"id":"source","path":"copies/report.pptx"}""")
        assertEquals(ToolOutcomeStatus.SUCCEEDED, imported.status)
        assertTrue(localWorkspaceOutputs(imported.receipt(IMPORT_ATTACHMENT_TOOL_NAME)).isEmpty())
        val edit = first.call(ToolNames.EDIT_OFFICE, """{"path":"copies/report.pptx","output":"v1.pptx","changes":[
            {"page":1,"id":"2","expected":"季度销售报告","text":"销售简报"}]}""")
        assertEquals(ToolOutcomeStatus.SUCCEEDED, edit.status)
        assertTrue(localWorkspaceOutputs(edit.receipt(ToolNames.EDIT_OFFICE)).isEmpty())
        val published = first.call(ToolNames.PRESENT, """{"path":"v1.pptx"}""").receipt(ToolNames.PRESENT)
        val output = workspaceDeliveries(published, EnvironmentKind.LOCAL_WORKSPACE).single()
        assertEquals("v1.pptx", output.path)
        assertEquals(root.resolve(output.path).readBytes().fingerprint(), output.digest)
        assertTrue(serverWorkspaceOutputs(published).isEmpty())
        assertTrue(localWorkspaceOutputs(published.copy(toolStatus = ToolOutcomeStatus.UNCONFIRMED)).isEmpty())
        val next = tools(home)
        assertNull(next.find(IMPORT_ATTACHMENT_TOOL_NAME))
        val revision = next.call(ToolNames.EDIT_OFFICE, """{"path":"v1.pptx","output":"v2.pptx","changes":[
            {"page":1,"id":"2","expected":"销售简报","color":"#0055CC"}]}""")
        assertEquals(ToolOutcomeStatus.SUCCEEDED, revision.status)
        val reopened = args(next.call(ToolNames.READ_OFFICE, """{"path":"v2.pptx"}""").contentJson)
        val shapes = reopened.getValue("shapes").jsonArray.map { it.jsonObject }
        assertTrue(shapes.any { it["kind"] == JsonPrimitive("chart") })
        val title = shapes.single { it["id"] == JsonPrimitive("2") }
        assertEquals(JsonPrimitive("销售简报"), title["text"])
        assertEquals(JsonPrimitive("#0055CC"), title["color"])
        val second = next.call(ToolNames.PRESENT, """{"path":"v2.pptx"}""").receipt(ToolNames.PRESENT)
        assertEquals(listOf("v2.pptx"), localWorkspaceOutputs(second))
        val overwrite = next.call(ToolNames.EDIT_OFFICE, """{"path":"v2.pptx","output":"v1.pptx","changes":[
            {"page":1,"id":"2","expected":"销售简报","text":"覆盖"}]}""")
        assertEquals(ToolOutcomeStatus.FAILED, overwrite.status)
        assertEquals(JsonPrimitive("destination_exists"), args(overwrite.contentJson)["error"])
        assertEquals(output.digest, root.resolve("v1.pptx").readBytes().fingerprint())
        assertArrayEquals(original, root.resolve("copies/report.pptx").readBytes())
    }

    @Test fun changesDuringApprovalAndInterruptedReadsPublishNothing() = runTest {
        val root = temporary.newFolder()
        val file = MessageAttachment("source", "file", "application/octet-stream", "private", sizeBytes = 700000)
        var reads = 0
        val registry = tools(LocalDirectoryWorkspace(root), TurnAttachmentTool(listOf(file)) { _, offset, size ->
            reads++
            if (offset == 0L) ByteArray(size) else null
        })
        val tool = checkNotNull(registry.find(IMPORT_ATTACHMENT_TOOL_NAME))
        assertTrue(tool.requiresApproval(ApprovalMode.ASK))
        assertNotNull(tool.prepare(args("""{"id":"other","path":"input"}""")).failure)
        val prepared = tool.prepare(args("""{"id":"source","path":"input"}"""))
        assertNull(prepared.failure)
        assertEquals(0, reads)
        assertEquals(ToolOutcomeStatus.FAILED, prepared().status)
        assertTrue(reads > 1)
        assertFalse(root.resolve("input").exists())
        val source = root.resolve("working.pptx").apply { writeBytes(samplePresentation()) }
        val edit = checkNotNull(registry.find(ToolNames.EDIT_OFFICE)).prepare(args("""{"path":"working.pptx","output":"out.pptx","changes":[
            {"page":1,"id":"2","expected":"季度销售报告","text":"销售简报"}]}"""))
        assertNull(edit.failure)
        source.writeBytes(ByteArray(source.length().toInt()))
        assertEquals(ToolOutcomeStatus.FAILED, edit().status)
        assertFalse(root.resolve("out.pptx").exists())
        source.writeBytes(samplePresentation())
        val read = registry.call(ToolNames.READ_OFFICE, """{"path":"working.pptx"}""")
        assertEquals(ToolOutcomeStatus.SUCCEEDED, read.status)
        source.writeBytes(ByteArray(source.length().toInt()))
        val changed = registry.call(ToolNames.PRESENT, """{"path":"working.pptx"}""")
        assertEquals(ToolOutcomeStatus.FAILED, changed.status)
        assertTrue(localWorkspaceOutputs(changed.receipt(ToolNames.PRESENT)).isEmpty())
    }

    @Test fun onlyExplicitPresentationSnapshotsTheEditedOfficeFileForTheGroup() = runTest {
        val root = temporary.newFolder()
        root.resolve("draft.pptx").writeBytes(samplePresentation())
        val saved = temporary.newFolder()
        val member = GroupMember("a", "A", "phone")
        val profile = GroupEvent(profile = GroupProfile("room", listOf(member)))
        val question = GroupEvent(text = "Edit", mentions = listOf(member.id))
        val group = GroupTurn(GroupInput(GroupThread("group", listOf(profile, question)), member.id, question.id))
        val registry = assembleAssistantTools(ModelPreset(name = "agent"),
            TurnWorkspaces(LocalDirectoryWorkspace(root), null, emptyList()),
            entry = AssistantEntry.Group(group), groupFile = GroupFileSnapshot { name, mime, bytes ->
                val file = saved.resolve(name).apply { writeBytes(bytes) }
                MessageAttachment(name = name, mimeType = mime, localPath = file.path, sizeBytes = file.length())
            })
        val edit = registry.call(ToolNames.EDIT_OFFICE, """{"path":"draft.pptx","output":"out/finished.pptx","changes":[
            {"page":1,"id":"2","expected":"季度销售报告","text":"销售简报"}]}""")
        assertEquals(ToolOutcomeStatus.SUCCEEDED, edit.status)
        assertTrue(edit.attachments.isEmpty())
        java.io.RandomAccessFile(root.resolve("huge.bin"), "rw").use { it.setLength(MessageAttachment.MAX_BYTES + 1) }
        assertEquals(ToolOutcomeStatus.FAILED, registry.call(ToolNames.PRESENT, """{"path":"huge.bin"}""").status)
        assertTrue(saved.listFiles()!!.isEmpty())
        val present = checkNotNull(registry.find(ToolNames.PRESENT))
        assertTrue(present.requiresApproval(ApprovalMode.ASK))
        assertFalse(present.requiresApproval(ApprovalMode.AUTO))
        val unobserved = root.resolve("report.bin").apply { writeBytes(byteArrayOf(1, 2)) }
        val pending = present.prepare(args("""{"path":"report.bin"}"""))
        assertNull(pending.failure)
        unobserved.writeBytes(byteArrayOf(2, 1))
        assertEquals(ToolOutcomeStatus.FAILED, pending().status)
        assertTrue(saved.listFiles()!!.isEmpty())
        val original = root.resolve("out/finished.pptx").readBytes()
        val result = registry.call(ToolNames.PRESENT, """{"path":"out/finished.pptx"}""")
        val receipt = result.receipt(ToolNames.PRESENT).copy(attachments = result.attachments)
        val published = checkNotNull(recoveredGroupOutput(listOf(receipt))).attachments.single()
        assertEquals("finished.pptx", published.name)
        assertEquals(JsonPrimitive(original.fingerprint()), args(receipt.content)["digest"])
        assertTrue(localWorkspaceOutputs(receipt).isEmpty())
        root.resolve("out/finished.pptx").writeBytes(samplePresentation())
        assertArrayEquals(original, File(published.localPath).readBytes())
    }

    @Test fun hostedProductRequiresTheHostsSingleLinkCheck() = runTest {
        val root = temporary.newFolder()
        root.resolve("report.txt").writeText("week 1")
        val status = EnvironmentStatus(LOCAL_WORKSPACE_ID, "server", EnvironmentKind.SERVER_WORKSPACE, root.path, true)
        suspend fun publish(single: Boolean): AgentMessage {
            val home = LocalDirectoryWorkspace(root, status, WorkspaceFileLinks { single })
            val registry = assembleAssistantTools(ModelPreset(name = "server"), TurnWorkspaces(home, LOCAL_WORKSPACE_ID, emptyList()),
                entry = AssistantEntry.Private)
            return registry.call(ToolNames.PRESENT, """{"path":"report.txt"}""").receipt(ToolNames.PRESENT)
        }
        assertEquals(listOf("report.txt"), serverWorkspaceOutputs(publish(true)))
        val rejected = publish(false)
        assertEquals(ToolOutcomeStatus.FAILED, rejected.toolStatus)
        assertTrue(serverWorkspaceOutputs(rejected).isEmpty())
    }

    @Test fun scriptsMayPublishExistingServerFilesButNotOtherScopesOrLinks() = runTest {
        val root = temporary.newFolder()
        val home = LocalDirectoryWorkspace(root, EnvironmentStatus(LOCAL_WORKSPACE_ID, "server",
            EnvironmentKind.SERVER_WORKSPACE, root.path, true))
        val registry = assembleAssistantTools(ModelPreset(name = "server"), TurnWorkspaces(home, LOCAL_WORKSPACE_ID, emptyList()), entry = AssistantEntry.Private)
        root.resolve("data.bin").writeBytes(byteArrayOf(0, 1, 2))
        val receipt = registry.call(ToolNames.PRESENT, """{"path":"data.bin"}""").receipt(ToolNames.PRESENT)
        if ("unix" !in root.toPath().fileSystem.supportedFileAttributeViews()) {
            assertEquals(ToolOutcomeStatus.FAILED, receipt.toolStatus)
            assertTrue(serverWorkspaceOutputs(receipt).isEmpty())
            return@runTest
        }
        assertEquals(listOf("data.bin"), serverWorkspaceOutputs(receipt))
        assertTrue(serverWorkspaceOutputs(receipt.copy(privateToTurn = true)).isEmpty())
        assertTrue(serverWorkspaceOutputs(receipt.copy(isStreaming = true)).isEmpty())
        assertTrue(localWorkspaceOutputs(receipt).isEmpty())
        val missingDigest = receipt.copy(content = JsonObject(args(receipt.content) - "digest").toString())
        assertTrue(serverWorkspaceOutputs(missingDigest).isEmpty())
        val changed = receipt.copy(content = JsonObject(args(receipt.content) + ("path" to JsonPrimitive("other"))).toString())
        assertTrue(serverWorkspaceOutputs(changed).isEmpty())
        root.resolve("empty").createNewFile()
        for (path in listOf("../outside", "empty", ".dalapp-txn-private/item", "absent", "/etc", "data.bin/")) {
            assertEquals(ToolOutcomeStatus.FAILED, registry.call(ToolNames.PRESENT, """{"path":"$path"}""").status)
        }
        assertEquals(ToolOutcomeStatus.FAILED, registry.call(ToolNames.PRESENT, """{"path":"data.bin","scope":"memory"}""").status)
        if (File.separatorChar == '/') {
            Files.createSymbolicLink(root.resolve("link").toPath(), root.resolve("data.bin").toPath())
            assertEquals(ToolOutcomeStatus.FAILED, registry.call(ToolNames.PRESENT, """{"path":"link"}""").status)
        }
    }

    @Test fun presentationReopensScriptOutputsAndRejectsBrokenOfficeFilesBeforeIssuingLinks() = runTest {
        val root = temporary.newFolder()
        val registry = tools(LocalDirectoryWorkspace(root))
        val parts = com.henry.dalapp.env.office.presentationParts()
        val valid = com.henry.dalapp.env.office.pack(parts)
        parts.remove("ppt/charts/chart1.xml")
        val outputs = mapOf("cut.pptx" to valid.copyOf(valid.size - 1), "wrong.docx" to valid,
            "missing.pptx" to com.henry.dalapp.env.office.pack(parts), "text.xlsx" to "not a workbook".toByteArray())
        for ((path, bytes) in outputs) {
            root.resolve(path).writeBytes(bytes)
            val result = registry.call(ToolNames.PRESENT, """{"path":"$path"}""")
            assertEquals(path, ToolOutcomeStatus.FAILED, result.status)
            assertTrue(localWorkspaceOutputs(result.receipt(ToolNames.PRESENT)).isEmpty())
        }
        root.resolve("export.PPTX").writeBytes(valid)
        val result = registry.call(ToolNames.PRESENT, """{"path":"export.PPTX"}""")
        assertEquals(listOf("export.PPTX"), localWorkspaceOutputs(result.receipt(ToolNames.PRESENT)))
    }

    @Test fun fileInspectionAndPresentationShareContentVersionsButNotDirectoryAbsence() = runTest {
        val root = temporary.newFolder()
        val registry = tools(LocalDirectoryWorkspace(root))
        val read = """{"path":"result.csv","workspace":"local"}"""
        val present = """{"path":"result.csv"}"""
        val file = root.resolve("result.csv").apply { writeText("a,1") }
        assertEquals(ToolOutcomeStatus.SUCCEEDED, registry.call(ToolNames.READ, read).status)
        file.writeText("a,2")
        assertEquals(ToolOutcomeStatus.FAILED, registry.call(ToolNames.PRESENT, present).status)
        assertEquals(ToolOutcomeStatus.SUCCEEDED, registry.call(ToolNames.READ, read).status)
        assertEquals(ToolOutcomeStatus.SUCCEEDED, registry.call(ToolNames.PRESENT, present).status)
        assertEquals(ToolOutcomeStatus.SUCCEEDED, registry.call(ToolNames.LS, """{"workspace":"local","path":""}""").status)
        root.resolve("new.bin").writeBytes(byteArrayOf(1, 2))
        assertEquals(ToolOutcomeStatus.SUCCEEDED, registry.call(ToolNames.PRESENT, """{"path":"new.bin"}""").status)
    }

    @Test fun textTransformIsBoundedChecksConcurrentChangesAndRejectsReplacement() = runTest {
        val root = temporary.newFolder()
        val transform = WorkspaceTransform(RunFiles(LocalDirectoryWorkspace(root).files))
        val input = root.resolve("input.csv").apply { writeText("a,1") }
        val result = transform.transform(input.name, "report.csv") { checkNotNull(it).uppercase() }
        assertEquals(ToolOutcomeStatus.SUCCEEDED, result.status)
        assertEquals("A,1", root.resolve("report.csv").readText())
        assertTrue(runCatching { transform.transform(null, "report.csv") { "b" } }.isFailure)
        assertEquals("A,1", root.resolve("report.csv").readText())
        assertTrue(runCatching { transform.transform(null, null) { "x".repeat(WorkspaceTransform.MAX_INLINE_BYTES + 1) } }.isFailure)
        assertTrue(runCatching { transform.transform(input.name, "changed.csv") { input.writeText("a,2"); "result" } }.isFailure)
        assertFalse(root.resolve("changed.csv").exists())
    }

    @Test fun slidePreviewAttachesSketchAndMergesOverflowWarningsWithoutDuplicates() = runTest {
        val root = temporary.newFolder()
        val home = LocalDirectoryWorkspace(root)
        root.resolve("deck.pptx").writeBytes(samplePresentation())
        val image = MessageAttachment("img1", "slide-1-layout.png", "image/png", "local", sizeBytes = 4)
        val registry = assembleAssistantTools(
            ModelPreset(name = "vision", supportsVision = true),
            TurnWorkspaces(home, LOCAL_WORKSPACE_ID, emptyList()), entry = AssistantEntry.Private,
            preview = SlidePreview { SlideSketch(image, listOf("possible_overflow:2", "possible_overflow:2")) },
        )
        val result = registry.call(ToolNames.READ_OFFICE, """{"path":"deck.pptx","page":1,"preview":true}""")
        assertEquals(ToolOutcomeStatus.SUCCEEDED, result.status)
        assertEquals(listOf(image), result.attachments)
        val warnings = args(result.contentJson).getValue("warnings").jsonArray.map { it.jsonPrimitive.content }
        assertEquals(1, warnings.count { it == "possible_overflow:2" })
    }
}
