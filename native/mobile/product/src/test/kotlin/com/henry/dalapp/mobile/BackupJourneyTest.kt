package com.henry.dalapp.mobile

import android.net.Uri
import androidx.compose.ui.semantics.*
import com.henry.dalapp.R
import com.henry.dalapp.session.UiMessages
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipFile

internal class BackupJourneyTest : OriginalScreenJourney() {
    // A provider can accept every write and still persist a truncated or
    // different document. Only the bytes reopened through Android count.
    private fun checkDestination(source: File) {
        val resolver = RuntimeEnvironment.getApplication().contentResolver
        val uri = Uri.parse("content://sample.provider/" + UUID.randomUUID())
        val output = ByteArrayOutputStream()
        shadowOf(resolver).registerOutputStreamSupplier(uri) { output.apply { reset() } }
        val expected = source.readBytes()
        val changed = expected.copyOf().apply { this[lastIndex] = (last().toInt() xor 1).toByte() }
        for (corrupt in listOf(expected.copyOf(expected.size - 1), changed)) {
            shadowOf(resolver).registerInputStreamSupplier(uri) { corrupt.inputStream() }
            val failure = runCatching { resolver.saveVerifiedArchive(uri, source) }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertArrayEquals(expected, output.toByteArray())
        }
        shadowOf(resolver).registerInputStreamSupplier(uri) { output.toByteArray().inputStream() }
        resolver.saveVerifiedArchive(uri, source)
        assertArrayEquals(expected, source.readBytes())
    }

    // A failed owner-key write cannot publish a half-restored copy. Reopening
    // and deleting one copy must preserve the original and its sibling (data loss).
    @Test fun copiesDoNotReplaceTheLiveInbox() {
        fun id() = UUID.randomUUID().toString().replace("-", "")
        val first = id()
        val second = id()
        val readable = id()
        val password = "archive-journey"
        val live = home(true).use { h ->
            val resident = AndroidResident { h }
            val models = AssistantModels(resident, UiMessages())
            val who = runBlocking { models.create("归档好友") }
            screen(resident) {
                button(getString(R.string.home_me))
                button(getString(R.string.assistant_drawer_settings))
                await {
                    has(getString(R.string.archive_title)) || (has(getString(R.string.settings_models)) &&
                        nodes().firstNotNullOfOrNull {
                            it.config.getOrNull(SemanticsActions.ScrollBy)?.action
                        }?.invoke(0f, 2000f) == true)
                }
                button(getString(R.string.archive_title))
                await { has(getString(R.string.archive_export)) }
            }
            val receipt = h.archive("export", first) {
                put("password", password)
                putJsonObject("selection") {
                    putJsonArray("assistants") { add(who) }
                    put("include_channels", true)
                    put("include_resources", true)
                }
            }.jsonObject
            val skipped = runBlocking { models.create("仅原机") }
            h.archive("readable", readable) {
                putJsonObject("selection") {
                    putJsonArray("assistants") { add(who) }
                    put("include_channels", false)
                    put("include_resources", true)
                }
            }
            val zip = h.transfer(readable)
            ZipFile(zip).use { files ->
                fun read(name: String) = files.getInputStream(checkNotNull(files.getEntry(name)))
                    .bufferedReader().use { it.readText() }
                val manifest = Json.parseToJsonElement(read("manifest.json")).jsonObject
                val tables = manifest.getValue("records").jsonObject.getValue("tables").jsonObject
                assertEquals(who, tables.getValue("assistants").jsonArray.single().jsonObject.string("id"))
                assertFalse(manifest.toString().contains(skipped))
                val text = read("history.txt")
                assertTrue(text.contains("归档好友"))
                assertFalse(text.contains("仅原机"))
            }
            // Renaming an exported archive cannot make it a chat attachment.
            val input = UUID.randomUUID().toString()
            for (privateFile in listOf(zip, h.transfer(first))) {
                checkDestination(privateFile)
                privateFile.copyTo(h.incoming(input))
                for (shared in listOf(false, true)) {
                    val failure = runCatching {
                        h.command("inspect_attachment") {
                            put("id", input)
                            put("name", "renamed.bin")
                            put("mime", "application/octet-stream")
                            put("shared", shared)
                        }
                    }.exceptionOrNull()
                    assertEquals("denied", (failure as? Exception)?.bindingCode())
                }
                assertTrue(h.incoming(input).delete())
            }
            receipt.string("source_home") to h.transfer(first)
        }
        val encrypted = live.second.readBytes()
        val session = ResidentSession()
        // Simulate the platform vault only; the importer, key slot, verification,
        // directory publish, archive reader and restart are the product JNI path.
        val vault = object : ServiceConnections.Editable {
            override fun load(slot: ByteArray) = data[slot.decodeToString()]?.copyOf()
            override fun save(slot: ByteArray, value: ByteArray) {
                if (failWrite) throw IOException()
                data[slot.decodeToString()] = value.copyOf()
            }
            override fun forgetBoth(service: String) = error("Unexpected service edit")
        }
        fun request(op: String, copy: String, passphrase: String = password) = session.toolSettings(buildJsonObject {
            put("home", live.first)
            put("action", "backup")
            put("op", op)
            put("id", copy)
            if (op == "restore") put("password", passphrase)
        }.toString().encodeToByteArray(), vault).json()
        fun reopen(block: () -> Unit) {
            session.startWith(live.second.parentFile, owner.copyOf(), false, vault, vault, http)
            try { block() } finally { session.close() }
        }
        reopen {
            assertFalse(live.second.exists())
            assertFalse(live.second.resolveSibling("transfer-$readable").exists())
            live.second.writeBytes(encrypted)
            failWrite = true
            assertTrue(runCatching { request("restore", first) }.exceptionOrNull() is NativeBinding.Failure)
            assertTrue(request("list", first).jsonObject.getValue("copies").jsonArray.isEmpty())
            failWrite = false
            request("restore", first)
            live.second.resolveSibling("transfer-$second").writeBytes(encrypted)
            request("restore", second)
        }
        reopen {
            request("delete", first)
            assertTrue(runCatching { request("inbox", first) }.exceptionOrNull() is NativeBinding.Failure)
            val inbox = request("inbox", second).jsonObject.getValue("rows").jsonArray
            assertEquals("归档好友", inbox.single().jsonObject.string("name"))
        }
        // Only the joint run provides a public synthetic backup from the actual Linux service.
        // No Linux data directory, key slot or service process is available on this runner.
        if (System.getenv("DALAPP_VERIFY_TARGET") == "joint-candidate") {
            val exchange = File(checkNotNull(System.getenv("DALAPP_INTEROP")))
            val sample = Json.parseToJsonElement(exchange.resolve("sample.json").readText()).jsonObject
            val expected = sample.getValue("receipt").jsonObject
            assertEquals(checkNotNull(System.getenv("DALAPP_FIXTURE_SHA")), sample.string("commit"))
            assertEquals(System.getenv("DALAPP_LINUX_MANIFEST"), sample.string("manifest"))
            val packet = exchange.resolve("sample.dalappbk").readBytes()
            val sha = MessageDigest.getInstance("SHA-256").digest(packet).joinToString("") { "%02x".format(it) }
            assertEquals(expected.string("archive_sha256"), sha)
            val imported = id()
            lateinit var summary: JsonObject
            reopen {
                live.second.resolveSibling("transfer-$imported").writeBytes(packet)
                summary = request("restore", imported, sample.string("fixture_key")).jsonObject
                assertEquals(expected.string("source_home"), summary.string("source_home"))
                assertNotEquals(live.first, summary.string("imported_home"))
                assertNotEquals(expected.string("source_home"), summary.string("imported_home"))
                assertEquals(expected.getValue("file_count"), summary.getValue("imported_files"))
                assertEquals(sample.getValue("assistant"), summary.getValue("imported_assistants").jsonArray.single())
            }
            reopen {
                val inbox = request("inbox", imported).jsonObject.getValue("rows").jsonArray
                assertEquals(sample.string("name"), inbox.single().jsonObject.string("name"))
                request("delete", imported)
            }
            exchange.resolve("mobile.json").writeText(buildJsonObject {
                put("archive_sha256", sha)
                put("home", summary.string("imported_home"))
            }.toString())
        }
        home(false).use { h ->
            assertEquals(2, h.command("inbox").jsonArray.size)
            assertEquals(second, h.archive("list").jsonObject.getValue("copies").jsonArray.single().jsonObject.string("id"))
        }
    }
}
