package com.henry.dalapp.host

import kotlinx.serialization.Serializable

const val HOST_WORKSPACE_READ = "workspaceRead"
const val HOST_WORKSPACE_WRITE = "workspaceWrite"

@Serializable
enum class WorkspaceAction(val writes: Boolean) {
    LIST(false), SEARCH(false), TEXT(false), DOWNLOAD(false), IMPORT_STATUS(false),
    SAVE(true), MKDIR(true), MOVE(true), DELETE(true), IMPORT(true),
}

/** Paths are literal and relative to the selected assistant's storage root. */
@Serializable
data class HostWorkspaceRequest(
    val op: WorkspaceAction,
    val path: String = "",
    val target: String = "",
    val query: String = "",
    val text: String = "",
    val original: String? = null,
    val revision: String = "",
    val offset: Long = 0,
) {
    override fun toString() = "HostWorkspaceRequest(op=$op)"
}

@Serializable
data class HostWorkspaceEntry(
    val path: String,
    val directory: Boolean,
    val size: Long,
    val revision: String,
    val deletable: Boolean,
)

@Serializable
enum class WorkspaceImportState { NOT_RECORDED, UNCONFIRMED, COMPLETE, FAILED }

@Serializable
data class HostWorkspaceReply(
    val entries: List<HostWorkspaceEntry> = emptyList(),
    val text: String? = null,
    val imported: String? = null,
    val importState: WorkspaceImportState? = null,
    val truncated: Boolean = false,
) {
    override fun toString() = "HostWorkspaceReply(entries=${entries.size}, truncated=$truncated)"
}
