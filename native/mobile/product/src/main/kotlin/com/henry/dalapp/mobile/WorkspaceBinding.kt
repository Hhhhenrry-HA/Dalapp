package com.henry.dalapp.mobile

import com.henry.dalapp.contract.resident.*

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.henry.dalapp.ui.components.FileDelivery
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

internal val WireFolderEntry.path get() = key.path
internal val WireFolderEntry.name get() = key.path.substringAfterLast('/')

internal fun projectPermissions(target: WireTarget, reply: JsonElement) =
    reply.jsonArray.map { WireWorkspaceChoice.read(it).also { choice -> check(choice.space.target == target) } }

internal suspend fun AndroidResident.workspaceProjects(owner: String) = read {
    val target = recipient(owner)
    projectPermissions(target, command(Command.ProjectPermissions(target)))
}

// Pure preview stays on the phone, even when editing a remote workspace.
internal class WorkspaceNames(private val resident: AndroidResident) {
    suspend fun preview(naming: WireWorkspaceNaming, raw: String) = resident.read {
        WireWorkspaceNamePreview.read(command(Command.WorkspaceName(naming, raw)))
    }
}

internal class WorkspaceBinding(
    private val resident: AndroidResident,
    private val owner: String,
    val project: WireWorkspaceChoice,
) {
    val names = WorkspaceNames(resident)

    private fun PhoneHome.space() = project.space.also { check(it.target == recipient(owner)) }

    private fun PhoneHome.request(op: WireWorkspaceAction) = command(Command.Workspace(space(), op))

    suspend fun list(dir: String, query: String, offset: Int) = resident.read {
        WireFolderListing.read(request(WireWorkspaceAction.List(dir, query, offset)))
    }

    suspend fun folder(directory: WireEntryKey, name: String) = resident.change {
        request(WireWorkspaceAction.Folder(directory, name))
    }

    suspend fun relocate(entry: WireFolderEntry, path: String, rename: Boolean) = resident.change {
        request(WireWorkspaceAction.Relocate(entry.key, path, rename))
    }

    suspend fun remove(entry: WireFolderEntry) = resident.change {
        request(WireWorkspaceAction.Remove(entry.key))
    }

    suspend fun quote(entry: WireFolderEntry) = resident.read {
        request(WireWorkspaceAction.Quote(entry.key)).jsonPrimitive.content
    }

    private suspend fun bytes(entry: WireFolderEntry, textOnly: Boolean) = resident.read {
        readDocument(WireWorkspaceRead.Owner(space(), entry.key, textOnly))
    }

    suspend fun text(entry: WireFolderEntry) = withContext(Dispatchers.Default) {
        bytes(entry, true)?.decodeToString(throwOnInvalidSequence = true)
    }

    suspend fun original(entry: WireFolderEntry) = checkNotNull(bytes(entry, false))

    suspend fun stage(context: Context, entry: WireFolderEntry) =
        FileDelivery.stage(context, entry.name) { output -> output.write(original(entry)) }

    suspend fun edit(entry: WireFolderEntry, text: String) = resident.change {
        val choice = WireImportTarget.read(request(WireWorkspaceAction.Edit(entry.key)))
        val saved = writeDocument(choice, text.encodeToByteArray(throwOnInvalidSequence = true))
        entry.copy(
            key = WireEntryKey(saved.path, saved.id),
            size = saved.size.toLong(),
        )
    }

    private suspend fun prepare(directory: WireEntryKey, name: String, fromPhone: Boolean) = resident.read {
        WireImportTarget.read(request(WireWorkspaceAction.New(directory, name, fromPhone)))
    }

    suspend fun create(directory: WireEntryKey, name: String, text: String) {
        val choice = prepare(directory, name, false)
        resident.change { writeDocument(choice, text.encodeToByteArray(throwOnInvalidSequence = true)) }
    }

    // The provider is outside the home lock. Rust rechecks the captured
    // destination, directory and project grant when the stream is complete.
    suspend fun import(context: Context, directory: WireEntryKey, uri: Uri) = withContext(Dispatchers.IO) {
        require(uri.scheme == "content" && uri.authority != "${context.packageName}.fileprovider")
        val resolver = context.contentResolver
        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: requireNotNull(uri.lastPathSegment).substringAfterLast('/')
        val choice = prepare(directory, name, true)
        val output = ByteArrayOutputStream()
        checkNotNull(resolver.openInputStream(uri)).use { stream ->
            stream.copyOwnerInput(output)
        }
        ensureActive()
        resident.change { writeDocument(choice, output.toByteArray()) }.path
    }
}
