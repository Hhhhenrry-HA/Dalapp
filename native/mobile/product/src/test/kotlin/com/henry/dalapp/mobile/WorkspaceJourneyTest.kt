package com.henry.dalapp.mobile

import android.net.Uri
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import com.henry.dalapp.R
import com.henry.dalapp.agent.*
import com.henry.dalapp.contract.resident.Command
import com.henry.dalapp.contract.resident.WireAccess
import com.henry.dalapp.contract.resident.WireEntryKey
import com.henry.dalapp.contract.resident.WireWorkspaceNaming
import com.henry.dalapp.contract.resident.WireDocumentAction
import com.henry.dalapp.contract.resident.WireDocumentChoice
import com.henry.dalapp.contract.resident.WireDocumentShare
import com.henry.dalapp.contract.resident.WireSharedChildren
import com.henry.dalapp.integration.documentChunk
import com.henry.dalapp.integration.systemDocuments as documents
import com.henry.dalapp.session.UiMessages
import java.io.ByteArrayInputStream
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

internal class WorkspaceJourneyTest : OriginalScreenJourney() {
    // A persisted Android URI must not follow a replacement, a different
    // project or a new grant. A leaked id must not expose hidden credentials.
    @Test fun documentUrisBelongToOneGrantAndOneVersion() = runBlocking {
        val content = "资料".repeat(12_000)
        val (grant, document) = home(true).use { h ->
            val resident = AndroidResident { h }
            val assistants = AssistantModels(resident, UiMessages())
            val owner = assistants.create("原稿")
            val other = assistants.create("副本")
            suspend fun files(who: String) = WorkspaceBinding(resident, who, resident.workspaceProjects(who).single())
            val a = files(owner)
            val b = files(other)
            val base = a.list("", "", 0).directory
            a.create(base, "稿件.txt", content)
            a.create(base, "Credentials.json", "private")
            a.folder(base, ".hidden")
            a.folder(base, "隐藏\u200F目录")
            b.create(b.list("", "", 0).directory, "稿件.txt", "other")
            val space = h.documents(WireDocumentAction.Choices).jsonArray.map(WireDocumentChoice::read)
                .single { it.space.project == a.project.space.project }.space
            assertEquals(a.project.space, space)
            val current = WireDocumentShare.read(h.documents(WireDocumentAction.Grant(space)))
            val root = current.root.id
            val id = WireSharedChildren.read(h.documents(WireDocumentAction.Children(root))).entries.single().id
            assertTrue(h.documents(WireDocumentAction.Child(root, id)).jsonPrimitive.boolean)
            val hidden = a.list("", "", 0).entries.single { it.name == "Credentials.json" }
            for (file in listOf(hidden, b.list("", "", 0).entries.single())) {
                val forged = id.substringBeforeLast(':') + ":" + file.key.id
                assertTrue(runCatching { h.documentChunk(forged, 0, 1) }.exceptionOrNull() is NativeBinding.Failure)
            }
            val history = resident.chat.page(other).stamp.history
            val removed = h.command(Command.DeleteContact(h.recipient(other), "副本", history)).jsonObject
            assertFalse(removed.getValue("documents_revoked").jsonPrimitive.boolean)
            current to id
        }
        home(false).use { h ->
            val resident = AndroidResident { h }
            val space = grant.space
            val owner = space.target.assistant
            assertEquals(grant, WireDocumentShare.read(h.documents(WireDocumentAction.Current)))
            fun block(offset: Int) = h.documentChunk(document, offset.toLong(), 65536)
            val first = block(0)
            assertArrayEquals(content.encodeToByteArray(), first + block(first.size))
            val binding = WorkspaceBinding(resident, owner, resident.workspaceProjects(owner).single())
            binding.edit(binding.list("", "", 0).entries.single { it.name == "稿件.txt" }, "修订")
            assertTrue(runCatching { block(0) }.exceptionOrNull() is NativeBinding.Failure)
            fun revoke() = h.documents(WireDocumentAction.Revoke(grant.token))
            revoke()
            assertEquals(JsonNull, h.documents(WireDocumentAction.Current))
            val again = WireDocumentShare.read(h.documents(WireDocumentAction.Grant(space)))
            assertTrue(runCatching { revoke() }.exceptionOrNull() is HomeFailure)
            assertTrue(runCatching {
                h.documents(WireDocumentAction.Stat(grant.root.id))
            }.exceptionOrNull() is HomeFailure)
            assertEquals(again, WireDocumentShare.read(h.documents(WireDocumentAction.Current)))
            for (access in listOf(WireAccess.Read, WireAccess.Write)) {
                h.command(Command.SetProjectAccess(h.recipient(owner), binding.project.space.project, access))
            }
            assertEquals(JsonNull, h.documents(WireDocumentAction.Current))
            assertTrue(runCatching { h.documents(WireDocumentAction.Grant(space)) }.exceptionOrNull() is HomeFailure)
            val latest = WireDocumentChoice.read(h.documents(WireDocumentAction.Choices).jsonArray.single()).space
            h.documents(WireDocumentAction.Grant(latest))
            val history = resident.chat.page(owner).stamp.history
            val removed = h.command(Command.DeleteContact(h.recipient(owner), "原稿", history)).jsonObject
            assertTrue(removed.getValue("documents_revoked").jsonPrimitive.boolean)
            assertEquals(JsonNull, h.documents(WireDocumentAction.Current))
        }
    }

    // Import cannot replace an existing file or follow an old folder name
    // or grant into a different destination while Android is supplying bytes.
    @Test fun importCannotOverwriteOrChangeItsDestination() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val uri = Uri.parse("content://sample.provider/notes.txt")
        val file = "notes.txt"
        val folder = "drafts"
        home(true).use { h ->
            val resident = AndroidResident { h }
            val id = AssistantModels(resident, UiMessages()).create("助手")
            val project = resident.workspaceProjects(id).single()
            val binding = WorkspaceBinding(resident, id, project)
            suspend fun root() = binding.list("", "", 0)
            val base = root().directory
            suspend fun receive(directory: WireEntryKey, onRead: suspend () -> Unit = {}) {
                val stream = object : ByteArrayInputStream("新稿".encodeToByteArray()) {
                    override fun close() {
                        super.close()
                        runBlocking { onRead() }
                    }
                }
                shadowOf(context.contentResolver).registerInputStream(uri, stream)
                binding.import(context, directory, uri)
            }
            binding.create(base, file, "原稿")
            receive(base)
            val files = root().entries
            assertEquals("原稿", binding.text(files.single { it.name == file }))
            assertEquals("新稿", binding.text(files.single { it.name != file }))
            binding.folder(base, folder)
            val dir = root().entries.single { it.directory }
            val failed = runCatching {
                receive(dir.key) {
                    binding.remove(dir)
                    binding.folder(base, folder)
                }
            }
            assertEquals("stale", (failed.exceptionOrNull() as NativeBinding.Failure).code)
            val replacement = binding.list(folder, "", 0)
            assertTrue(replacement.entries.isEmpty())
            val revoked = runCatching {
                receive(replacement.directory) {
                    for (access in listOf(WireAccess.Read, WireAccess.Write)) {
                        h.command(Command.SetProjectAccess(h.recipient(id), project.space.project, access))
                    }
                }
            }
            assertEquals("stale", (revoked.exceptionOrNull() as NativeBinding.Failure).code)
            val current = WorkspaceBinding(resident, id, resident.workspaceProjects(id).single())
            assertTrue(current.list(folder, "", 0).entries.isEmpty())
            current.create(replacement.directory, "Résumé.md", "移动前的正文")
            val before = current.list("", "", 0)
            val branch = before.entries.single { it.directory }
            assertTrue(branch.empty_first)
            assertNull(before.next)
            val move = WireWorkspaceNaming.Move(branch.path)
            for (invalid in listOf("bad:name", "../out", "${branch.path}/nested", "界".repeat(81))) {
                assertTrue(current.names.preview(move, invalid).invalid)
                assertTrue(runCatching { current.relocate(branch, invalid, false) }.exceptionOrNull() is HomeFailure)
            }
            assertNull(current.names.preview(move, " ${branch.path} ").value)
            assertEquals("资料", current.names.preview(move, " 资料 ").value)
            assertTrue(runCatching { current.relocate(branch, file, false) }.exceptionOrNull() is HomeFailure)
            assertEquals(before, current.list("", "", 0))
            current.relocate(branch, "资料", true)
            val moved = current.list("", "RÉSUMÉ", 0).entries.single()
            assertEquals("资料/Résumé.md", moved.path)
            assertEquals("移动前的正文", current.text(moved))
            assertTrue(runCatching { current.remove(branch) }.exceptionOrNull() is HomeFailure)
            assertEquals("原稿", current.text(files.single { it.name == file }))

            // A valid destination can still make a nested empty directory too long.
            // The failed move must roll back the entire branch, including the new parent.
            val segment = "a".repeat(240)
            current.folder(before.directory, segment)
            val parent = current.list(segment, "", 0).directory
            current.folder(parent, segment)
            current.folder(before.directory, "tree")
            current.folder(current.list("tree", "", 0).directory, "b".repeat(32))
            val snapshot = current.list("", "", 0)
            val tree = snapshot.entries.single { it.path == "tree" }
            val destination = "$segment/$segment/tree"
            assertEquals(destination, current.names.preview(WireWorkspaceNaming.Move(tree.path), destination).value)
            assertTrue(runCatching { current.relocate(tree, destination, false) }.exceptionOrNull() is HomeFailure)
            assertEquals(snapshot, current.list("", "", 0))
            assertTrue(current.list("$segment/$segment", "", 0).entries.isEmpty())
            assertEquals("b".repeat(32), current.list("tree", "", 0).entries.single().name)
        }
    }

    private fun editing(value: String) = nodes().any {
        it.config.getOrNull(SemanticsProperties.EditableText)?.text == value
    }

    // The owner and file_read must reference one version. Quoting cannot
    // send it; stale edits must leave both the new file and the draft intact.
    @Test fun aFriendAndTheOwnersEditorShareOneWorkspaceAcrossReopen() {
        val name = "小敏"
        val folder = "稿件"
        val file = "年报.md"
        val body = "本年总计七百一十三份报告"
        val newer = "修订后七百一十五份"
        val draft = "待复核的修改"
        val id = home(true).use { h ->
            val resident = AndroidResident { h }
            val models = AssistantModels(resident, UiMessages())
            val id = runBlocking {
                val id = models.create(name)
                models.saveProfile(ProviderProfile(name = "核对", baseUrl = "https://verify.invalid", apiKey = "sample",
                    models = listOf(ProviderModel(modelId = "reader", supportsReasoning = false))))
                models.choose(resident.chat.page(id).stamp, models.directory(id).first.single().toPresets().single())
                id
            }
            val project = runBlocking { resident.workspaceProjects(id).single() }
            val binding = WorkspaceBinding(resident, id, project)
            screen(resident) {
                button(getString(R.string.home_contacts))
                button(name)
                button(getString(R.string.home_files))
                icon(getString(R.string.ws_new_folder))
                await {
                    nodes().mapNotNull { it.config.getOrNull(SemanticsActions.SetText)?.action }
                        .elementAtOrNull(1)?.invoke(AnnotatedString(folder)) == true
                }
                button(getString(R.string.ws_create))
                button(folder)
                icon(getString(R.string.ws_new_file))
                await {
                    nodes().firstOrNull { it.config.getOrNull(SemanticsProperties.EditableText)?.text == "note.md" }
                        ?.config?.getOrNull(SemanticsActions.SetText)?.action?.invoke(AnnotatedString(file)) == true
                }
                button(getString(R.string.ws_create))
                button(file)
                icon(getString(R.string.ws_edit))
                type(body)
                icon(getString(R.string.ws_save))
                await { has(body) }
                val entry = runBlocking { binding.list(folder, "", 0).entries.single() }
                icon(getString(R.string.ws_back_list))
                icon(getString(R.string.ws_actions, file))
                button(getString(R.string.ws_delete))
                button(getString(R.string.ws_delete))
                button(getString(R.string.ws_undo))
                button(file)
                await { has(body) }
                icon(getString(R.string.ws_quote))
                await { nodes().any { it.config.getOrNull(SemanticsProperties.EditableText)?.text?.contains(entry.path) == true } }
                assertTrue(calls.isEmpty())
                respond = { request ->
                    if (request.body.contains("call-file_read")) frame(buildJsonObject { put("content", "已核对年报") }, "stop")
                    else tool("file_read", buildJsonObject {
                        put("project", project.space.project)
                        put("version", entry.key.id)
                    })
                }
                icon(getString(R.string.composer_send))
                await { has("已核对年报") }
                assertFalse(body in calls.first().body)
                assertTrue(body in calls.last().body)
            }
            id
        }
        home(false).use { h ->
            val resident = AndroidResident { h }
            val binding = WorkspaceBinding(resident, id, runBlocking { resident.workspaceProjects(id).single() })
            screen(resident) {
                button(name)
                await { has("已核对年报") }
                icon(getString(R.string.assistant_menu_title))
                button(getString(R.string.assistant_menu_files))
                button(folder)
                button(file)
                await { has(body) }
                icon(getString(R.string.ws_edit))
                type(draft)
                runBlocking { binding.edit(binding.list(folder, "", 0).entries.single(), newer) }
                icon(getString(R.string.ws_save))
                await { has(getString(R.string.ws_save_failed)) && editing(draft) }
            }
        }
        home(false).use { h ->
            val resident = AndroidResident { h }
            runBlocking {
                val binding = WorkspaceBinding(resident, id, resident.workspaceProjects(id).single())
                assertEquals(newer, binding.text(binding.list(folder, "", 0).entries.single()))
            }
        }
    }
}
