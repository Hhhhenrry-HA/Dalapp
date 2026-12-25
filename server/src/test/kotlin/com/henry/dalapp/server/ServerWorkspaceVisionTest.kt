package com.henry.dalapp.server

import com.henry.dalapp.agent.*
import com.henry.dalapp.host.*
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ServerWorkspaceVisionTest {
    @get:Rule val folder = TemporaryFolder()
    private fun id() = UUID.randomUUID().toString()
    private val owner = id()
    private val source = BufferedImage(32, 16, BufferedImage.TYPE_INT_ARGB).apply {
        setRGB(10, 5, Color.RED.rgb)
    }.encodeImage(ImageFileFormat.PNG)

    @Test fun actualModelRequestsOfferOnlySupportedInputsAndReplayCommittedSnapshots() = runBlocking {
        val root = folder.newFolder().toPath()
        val model = ProviderModel(id = "vision", modelId = "vision")
        val models = listOf(model, model.copy(id = "tools", modelId = "tools", supportsVision = false),
            model.copy(id = "text", modelId = "text", supportsVision = false, supportsTools = false),
            model.copy(id = "visionOnly", modelId = "visionOnly", supportsTools = false))
        val provider = ProviderProfile(name = "Fixture", apiKey = "mock", models = models)
        val requests = mutableListOf<LlmChatRequest>()
        val calls = listOf(ToolCall("image", READ_IMAGE_TOOL_NAME, """{"path":"sample.png"}"""),
            ToolCall("data", READ_OFFICE_TOOL_NAME, """{"path":"deck.pptx"}"""),
            ToolCall("layout", READ_OFFICE_TOOL_NAME, """{"path":"deck.pptx","preview":true}"""))
        val captured = mutableListOf<ByteArray>()
        val adapter = object : LlmAdapter {
            override suspend fun fetchModels(preset: ModelPreset) = emptyList<String>()
            override suspend fun streamChat(request: LlmChatRequest, onDraft: (StreamDraft) -> Unit): LlmChatResult {
                requests += request
                val first = requests.size == 1
                if (requests.size == 2) {
                    for (row in request.messages) for (image in row.attachments) captured += checkNotNull(image.contentSource).invoke()
                }
                return LlmChatResult(if (first) "" else "Done", toolCalls = if (first) calls else emptyList(),
                    requestLog = RequestLogEntry(provider = request.preset.provider, model = request.preset.model, url = "mock"))
            }
        }
        val snapshots = ServerStore(root).use { store ->
            val engine = ServerEngine(store, this, adapter)
            val pair = HostRequest("pair", engine.request(HostRequest("ping")).serverId, id())
            assertTrue(engine.request(pair).ok)
            assertTrue(engine.request(pair.copy(action = "sync", itemId = provider.id, revision = 1, provider = provider)).ok)
            assertTrue(engine.request(pair.copy(action = HOST_COMPACTION_POLICY, revision = 1, compaction = HostCompaction())).ok)
            for (preset in models) {
                val assistant = if (preset == model) owner else id()
                val lane = pair.copy(assistantId = assistant, modelId = preset.id, modelGrant = HostModelGrant(provider.id, 1))
                assertTrue(engine.request(lane.copy(action = "create", name = preset.id)).ok)
                if (preset == model) {
                    val home = store.files.directory(owner, "workspace")
                    Files.write(home.resolve("sample.png"), source)
                    Files.write(home.resolve("deck.pptx"), slide())
                }
                val send = lane.copy(action = "send", runId = id(), text = "Inspect")
                assertTrue(engine.request(send).ok)
                withTimeout(15_000) {
                    while (store.runState(assistant, send.runId)?.status == ServerEngine.RUNNING) delay(10)
                }
                assertEquals(ServerEngine.SUCCEEDED, store.runState(assistant, send.runId)?.status)
                val offered = requests.first { it.preset.id == preset.id }.tools.associateBy { it.name }
                assertEquals(preset.supportsTools && preset.supportsVision, READ_IMAGE_TOOL_NAME in offered)
                if (!preset.supportsTools) assertTrue(offered.isEmpty()) else {
                    val fields = offered.getValue(READ_OFFICE_TOOL_NAME).parametersSchema.getValue("properties").jsonObject
                    assertEquals(preset.supportsVision, "preview" in fields)
                }
            }
            val rows = store.history(owner)
            val receipts = rows.filter { it.role == MessageRole.TOOL }
            assertEquals(calls.map { it.name }, receipts.map { it.toolName })
            assertTrue(receipts.all { it.toolStatus == ToolOutcomeStatus.SUCCEEDED })
            assertEquals(listOf(1, 0, 1), receipts.map { it.attachments.size })
            assertTrue(receipts.all { it.groupMedia().isEmpty() })
            assertTrue(generatedHandoffImages(rows).isEmpty())
            val warnings = HostWire.json.parseToJsonElement(receipts.last().content).jsonObject.getValue("warnings").jsonArray
            assertTrue(warnings.any { it.jsonPrimitive.content == "possible_overflow:3" })
            assertEquals(2, captured.size)
            assertArrayEquals(source, captured.first())
            val picture = ImageIO.read(captured.last().inputStream())
            // The picture occupies the lower-right quarter, not a fixed placeholder or a blank page.
            assertEquals(Color.WHITE.rgb, picture.getRGB(picture.width / 4, picture.height / 2))
            assertNotEquals(Color.WHITE.rgb, picture.getRGB(picture.width * 3 / 4, picture.height * 3 / 4))
            assertTrue((140..250).any { y -> (40..450).any { x ->
                val pixel = Color(picture.getRGB(x, y))
                pixel.green > 100 && pixel.red < 60 && pixel.blue < 60
            } })
            val saved = receipts.flatMap { it.attachments }
            assertTrue(saved.all { it.localPath.isEmpty() && it.contentSource == null })
            assertTrue(ImageReplayPlan.select(rows, true, maxBase64Bytes = 0).flatten().all { it.optional && !it.included })
            Files.write(store.files.directory(owner, "workspace").resolve("sample.png"), byteArrayOf(1))
            saved
        }
        ServerStore(root).use { store ->
            for ((index, file) in snapshots.withIndex()) {
                assertArrayEquals(captured[index], store.readGeneratedMedia(owner, file))
                assertThrows(IOException::class.java) { store.readGeneratedMedia(id(), file) }
                assertThrows(IOException::class.java) { store.readGeneratedMedia(owner, file.copy(name = "other.png")) }
                assertNotNull(store.generatedMediaChunk(owner, HostFileRequest(attachmentId = file.id)))
            }
            val batch = store.history(owner).single { it.toolCalls.isNotEmpty() }
            assertTrue(store.writeHistory { deletePrivateMessage(owner, batch.id) })
            for (file in snapshots) {
                assertThrows(IOException::class.java) { store.readGeneratedMedia(owner, file) }
                assertNull(store.generatedMediaChunk(owner, HostFileRequest(attachmentId = file.id)))
            }
        }
    }

    @Test fun privateReadsNeverBecomeGroupRecoveryOrDelegatedDownloads() {
        ServerStore(folder.newFolder().toPath()).use { store ->
            store.create(HostAssistant(owner, "Member", "model"))
            val caller = id()
            val group = HostRun(id(), ServerEngine.RUNNING, groupId = id())
            val handoff = HostRun(id(), ServerEngine.RUNNING, issuer = "Caller")
            for (run in listOf(group, handoff)) {
                val question = AgentMessage(role = MessageRole.USER, content = "Inspect")
                if (run.isGroup) store.beginGroup(owner, question, run, id(), "snapshot")
                else store.begin(owner, question.copy(delegationSource = DelegationSource(run.id, caller, run.issuer,
                    DelegationDevice.PHONE)), run)
                val images = ServerImageSnapshot(store, owner, run.id)
                val image = images.save("sample.png", "image/png", source)
                assertThrows(IOException::class.java) { store.readGeneratedMedia(owner, image) }
                val preview = AgentMessage(role = MessageRole.TOOL, toolName = READ_IMAGE_TOOL_NAME,
                    toolStatus = ToolOutcomeStatus.SUCCEEDED, attachments = listOf(image))
                store.publish(owner, run, listOf(preview))
                assertArrayEquals(source, store.readGeneratedMedia(owner, image, run.id))
                val abandoned = images.save("uncommitted.png", "image/png", source)
                store.finishRun(owner, run, if (run.isGroup) ServerEngine.INTERRUPTED else ServerEngine.SUCCEEDED, "")
                assertThrows(IOException::class.java) { store.readGeneratedMedia(owner, abandoned) }
                assertThrows(IllegalStateException::class.java) { images.save("stale.png", "image/png", source) }
                val request = HostFileRequest(attachmentId = image.id)
                assertNull(store.generatedMediaChunk(owner, request))
                assertNull(store.generatedMediaChunk(caller, request))
                if (run.isGroup) {
                    assertNull(store.generatedMediaChunk(owner, request.copy(groupRunId = group.id)))
                    assertNull(store.withRecoverableMedia(owner, checkNotNull(store.runState(owner, run.id))).groupOutput)
                    store.deleteGroup(owner, group.groupId)
                    assertThrows(IOException::class.java) { store.readGeneratedMedia(owner, image) }
                }
            }
        }
    }

    @Test fun realDecoderChecksFormatDimensionsAlphaAndSnapshotBudget() {
        ServerStore(folder.newFolder().toPath()).use { store ->
            val run = HostRun(id(), ServerEngine.RUNNING)
            store.create(HostAssistant(owner, "Member", "model"))
            store.begin(owner, AgentMessage(role = MessageRole.USER, content = "Inspect"), run)
            val images = ServerImageSnapshot(store, owner, run.id)
            val bomb = source.copyOf().also { bytes ->
                val header = ByteBuffer.wrap(bytes)
                header.putInt(16, 10_000).putInt(20, 10_000)
                header.putInt(29, CRC32().apply { update(bytes, 12, 17) }.value.toInt())
            }
            val fake = source.copyOf().also { it[33] = (it[33].toInt() xor 1).toByte() }
            for (input in listOf(bomb, fake, source.copyOf(12))) {
                assertThrows(IllegalArgumentException::class.java) { images.save("a.png", "image/png", input) }
            }
            assertThrows(IllegalArgumentException::class.java) { images.save("a.jpg", "image/jpeg", source) }
            val large = BufferedImage(4000, 2000, BufferedImage.TYPE_INT_ARGB).apply {
                setRGB(100, 100, Color.BLUE.rgb)
            }
            fun saved(bytes: ByteArray, name: String, mime: String): BufferedImage {
                val file = images.save(name, mime, bytes)
                assertTrue(file.sizeBytes in 1..3_670_016L)
                store.publish(owner, run, listOf(AgentMessage(role = MessageRole.TOOL, toolName = READ_IMAGE_TOOL_NAME,
                    toolStatus = ToolOutcomeStatus.SUCCEEDED, attachments = listOf(file))))
                val result = store.readGeneratedMedia(owner, file)
                assertEquals(file.mimeType, ImageFileFormat.detect(result)?.mime)
                return ImageIO.read(result.inputStream())
            }
            val resized = saved(large.encodeImage(ImageFileFormat.PNG), "wide.png", "image/png")
            assertEquals(1568, resized.width)
            assertEquals(784, resized.height)
            assertEquals(0, resized.getRGB(0, 0) ushr 24)
            val dense = BufferedImage(1000, 1000, BufferedImage.TYPE_INT_ARGB)
            val random = java.util.Random(12)
            for (y in 0 until dense.height) for (x in 0 until dense.width) dense.setRGB(x, y, random.nextInt())
            val bytes = dense.encodeImage(ImageFileFormat.PNG)
            assertTrue(bytes.size > 3_670_016)
            val fit = saved(bytes, "dense.png", "image/png")
            assertTrue(fit.width < dense.width && fit.colorModel.hasAlpha())
            val gif = java.util.HexFormat.of().parseHex("47494638396102000100800000ff00000000ff" +
                "2c0000000002000100000202040a002c00000000020001000002024c0a003b")
            val first = saved(gif, "two.gif", "image/gif")
            assertTrue(Color(first.getRGB(0, 0)).red > 220)
            val jpeg = BufferedImage(64, 32, BufferedImage.TYPE_INT_RGB).apply {
                for (y in 0 until height) for (x in 0 until width) setRGB(x, y, if (x < 32) Color.RED.rgb else Color.BLUE.rgb)
            }.encodeImage(ImageFileFormat.JPEG)
            val exif = java.util.HexFormat.of().parseHex("ffe1002245786966000049492a0008000000010012010300010000000600000000000000")
            val upright = saved(jpeg.copyOf(2) + exif + jpeg.copyOfRange(2, jpeg.size), "camera.jpg", "image/jpeg")
            assertEquals(32, upright.width)
            assertEquals(64, upright.height)
            assertTrue(Color(upright.getRGB(16, 8)).red > 220)
            assertTrue(Color(upright.getRGB(16, 55)).blue > 220)
        }
    }

    /** A 720x540 pt page, one picture and a real text box too small for its insets. */
    private fun slide(): ByteArray {
        val out = ByteArrayOutputStream()
        val rel = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
        ZipOutputStream(out).use { zip ->
            fun part(path: String, xml: String) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(xml.encodeToByteArray())
                zip.closeEntry()
            }
            fun reference(type: String, target: String) = """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                <Relationship Id="r1" Type="$rel/$type" Target="$target"/></Relationships>"""
            part("[Content_Types].xml", """<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
                <Override PartName="/ppt/presentation.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.presentation.main+xml"/></Types>""")
            part("_rels/.rels", reference("officeDocument", "ppt/presentation.xml"))
            part("ppt/_rels/presentation.xml.rels", reference("slide", "slides/slide1.xml"))
            val ns = """xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" xmlns:r="$rel" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" """
            part("ppt/presentation.xml", """<p:presentation $ns><p:sldIdLst><p:sldId id="256" r:id="r1"/></p:sldIdLst>
                <p:sldSz cx="9144000" cy="6858000"/></p:presentation>""")
            part("ppt/slides/slide1.xml", """<p:sld $ns><p:cSld><p:spTree>
                <p:pic><p:nvPicPr><p:cNvPr id="2" name="Cover"/></p:nvPicPr><p:spPr><a:xfrm>
                <a:off x="4572000" y="3429000"/><a:ext cx="4572000" cy="3429000"/></a:xfrm></p:spPr></p:pic>
                <p:sp><p:nvSpPr><p:cNvPr id="3" name="Note"/></p:nvSpPr><p:spPr><a:xfrm>
                <a:off x="127000" y="127000"/><a:ext cx="1270000" cy="25400"/></a:xfrm></p:spPr>
                <p:txBody><a:bodyPr/><a:p><a:r><a:t>Title</a:t></a:r></a:p></p:txBody></p:sp>
                <p:sp><p:nvSpPr><p:cNvPr id="4" name="Heading"/></p:nvSpPr><p:spPr><a:xfrm>
                <a:off x="254000" y="889000"/><a:ext cx="3810000" cy="762000"/></a:xfrm></p:spPr>
                <p:txBody><a:bodyPr/><a:p><a:r><a:rPr sz="2400"><a:solidFill><a:srgbClr val="008800"/></a:solidFill></a:rPr>
                <a:t>Scope</a:t></a:r></a:p></p:txBody></p:sp>
                </p:spTree></p:cSld></p:sld>""")
        }
        return out.toByteArray()
    }
}
