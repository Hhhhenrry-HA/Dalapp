package com.henry.dalapp.mobile

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.ui.components.FileDelivery
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable
internal data class WorkspaceProject(val item: JsonObject, val access: String, val epoch: Long) {
    val name get() = item.string("name")
    val id get() = item.string("id")
    val writable get() = access == "write"
}

@Serializable
internal data class WorkspaceEntry(
    val key: JsonObject,
    val directory: Boolean,
    val size: Long,
    val child_count: Int,
) {
    val path get() = key.string("path")
    val name get() = path.substringAfterLast('/')
}

@Serializable
internal data class WorkspaceListing(
    val directory: JsonObject,
    val entries: List<WorkspaceEntry>,
    val total: Int,
    val stamp: String,
)

internal suspend fun AndroidResident.workspaceProjects(owner: String) = read {
    Json.decodeFromJsonElement<List<WorkspaceProject>>(command("project_permissions") { put("target", target(owner)) })
}

internal class WorkspaceBinding(
    private val resident: AndroidResident,
    private val owner: String,
    val project: WorkspaceProject,
) {
    private fun PhoneHome.space() = buildJsonObject {
        put("target", target(owner))
        put("project", project.id)
        put("revision", project.item.number("revision"))
        put("epoch", project.epoch)
    }

    private fun PhoneHome.request(op: String, fields: JsonObjectBuilder.() -> Unit) = command("workspace") {
        put("space", space())
        putJsonObject("operation") { put("op", op); fields() }
    }

    suspend fun list(dir: String, query: String, offset: Int) = resident.read {
        Json.decodeFromJsonElement<WorkspaceListing>(request("list") {
            put("path", dir)
            put("query", query)
            put("offset", offset)
        })
    }

    suspend fun folder(directory: JsonObject, name: String) = resident.change {
        request("folder") { put("directory", directory); put("name", name) }
    }

    suspend fun relocate(entry: WorkspaceEntry, path: String, rename: Boolean) = resident.change {
        request("relocate") { put("entry", entry.key); put("destination", path); put("rename", rename) }
    }

    suspend fun remove(entry: WorkspaceEntry) = resident.change {
        request("remove") { put("entry", entry.key) }
    }

    suspend fun quote(entry: WorkspaceEntry) = resident.read {
        request("quote") { put("entry", entry.key) }.jsonPrimitive.content
    }

    private suspend fun bytes(entry: WorkspaceEntry, textOnly: Boolean) = resident.read {
        readDocument(buildJsonObject {
            put("source", "owner")
            put("space", space())
            put("entry", entry.key)
            put("text_only", textOnly)
        })
    }

    suspend fun text(entry: WorkspaceEntry) = withContext(Dispatchers.Default) {
        bytes(entry, true)?.decodeToString(throwOnInvalidSequence = true)
    }

    suspend fun original(entry: WorkspaceEntry) = checkNotNull(bytes(entry, false))

    suspend fun stage(context: Context, entry: WorkspaceEntry) =
        FileDelivery.stage(context, entry.name) { output -> output.write(original(entry)) }

    suspend fun edit(entry: WorkspaceEntry, text: String) = resident.change {
        val choice = request("edit") { put("entry", entry.key) }
        val saved = writeDocument(choice, text.encodeToByteArray(throwOnInvalidSequence = true))
        entry.copy(
            key = buildJsonObject { put("path", saved.string("path")); put("id", saved.string("id")) },
            size = saved.number("size"),
        )
    }

    private suspend fun prepare(directory: JsonObject, name: String, fromPhone: Boolean) = resident.read {
        request("new") { put("directory", directory); put("name", name); put("import", fromPhone) }
    }

    suspend fun create(directory: JsonObject, name: String, text: String) {
        val choice = prepare(directory, name, false)
        resident.change { writeDocument(choice, text.encodeToByteArray(throwOnInvalidSequence = true)) }
    }

    // The provider is outside the home lock. Rust rechecks the captured
    // destination, directory and project grant when the stream is complete.
    suspend fun import(context: Context, directory: JsonObject, uri: Uri) = withContext(Dispatchers.IO) {
        require(uri.scheme == "content" && uri.authority != "${context.packageName}.fileprovider")
        val resolver = context.contentResolver
        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: requireNotNull(uri.lastPathSegment).substringAfterLast('/')
        val choice = prepare(directory, name, true)
        val output = ByteArrayOutputStream()
        checkNotNull(resolver.openInputStream(uri)).use { stream ->
            val block = ByteArray(64 * 1024)
            while (true) {
                ensureActive()
                val n = stream.read(block)
                if (n < 0) break
                require(n > 0 && output.size() + n <= MessageAttachment.MAX_BYTES)
                output.write(block, 0, n)
            }
        }
        ensureActive()
        resident.change { writeDocument(choice, output.toByteArray()) }.string("path")
    }
}
