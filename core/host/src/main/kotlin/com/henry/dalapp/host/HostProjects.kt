package com.henry.dalapp.host

import kotlinx.serialization.Serializable

/**
 * A real folder registered on one Dalapp host, such as a Git repository. The host owns the list;
 * the folder stays where it is. Only the listed assistants may use it as a workspace: resident
 * assistants on this host, and assistants on the paired management phone.
 */
@Serializable
data class HostProject(
    val id: String = "",
    val name: String,
    /** Absolute path on the host, as resolved by the host. Fixed for the record's lifetime. */
    val path: String,
    val assistants: List<String> = emptyList(),
    /** Assistants on the paired management phone. The pairing token is their only authentication. */
    val phoneAssistants: List<String> = emptyList(),
    /** Optimistic concurrency between the management phone and the host's own window. */
    val revision: Long = 0,
    /**
     * Host folders holding tools such as git or a JDK, put first on the command search path for
     * commands in this project only. Absolute, existing and resolved by the host when saved.
     */
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val toolDirs: List<String> = emptyList(),
) {
    companion object {
        const val MAX_NAME = 40
        const val MAX_PATH = 1024
        const val MAX_PROJECTS = 32
        const val MAX_PHONE_ASSISTANTS = 64
        const val MAX_TOOL_DIRS = 8
    }
}

/** Management only: the paired phone or the host's own Windows user. Never a usage client. */
object HostProjectActions {
    const val LIST = "projects"
    /** An empty id adds a project; otherwise renames it or replaces its assistant lists and tool folders. */
    const val SAVE = "projectSave"
    /** Removes the record only. The folder and its files are untouched. */
    const val REMOVE = "projectRemove"
    val all = setOf(LIST, SAVE, REMOVE)

    /** Use, not management: one file or command primitive for a granted phone assistant. */
    const val CALL = "projectCall"

    const val MISSING = "PROJECT_MISSING"
    const val RESERVED = "PROJECT_RESERVED"
    const val DUPLICATE = "PROJECT_DUPLICATE"
    const val FULL = "PROJECT_FULL"
}
