package com.henry.dalapp.agent

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** A snapshot of the editable settings visible to one run, not another copy of them on disk. */
data class ResidentProfile(
    val name: String = DEFAULT_NAME,
    val identity: String = "",
    val soul: String = "",
    val user: String = "",
    val expression: FriendExpression = FriendExpression(),
) {
    fun normalized() = if (name.isBlank()) copy(name = DEFAULT_NAME) else this

    companion object {
        const val DEFAULT_NAME = "Dalapp"
        // Wire and stored names may predate the compact editor. Never truncate an existing identity.
        const val MAX_NAME_LENGTH = 64
        const val MAX_FIELD_LENGTH = 64 * 1024
        const val DISPLAY_NAME_UNITS = 16
        fun validEditedName(name: String, saved: String? = null): Boolean {
            if (!validName(name)) return false
            val trimmed = name.trim()
            if (trimmed == saved?.trim()) return true
            return trimmed.codePoints().map { if (it < 128) 1 else 2 }.sum() <= DISPLAY_NAME_UNITS
        }

        fun validName(name: String): Boolean = name.trim().length in 1..MAX_NAME_LENGTH && name.none(Char::isISOControl)
    }
}

/** The optional directory description is explicit Markdown metadata. A heading is ordinary body text. */
object MemoryDescription {
    const val PREFIX = "<!-- dalapp:description "
    const val SUFFIX = " -->"
    const val MAX_LENGTH = 160
    // Leave room for CRLF and distinguish an exact-length marker from a truncated line.
    val headerLimit = PREFIX.length + MAX_LENGTH + SUFFIX.length + 2

    fun valid(text: String) = text.length <= MAX_LENGTH && "-->" !in text && text.none { it.isISOControl() }

    /** Only a whole first line in the reserved format is metadata. Never scan the rest of a large document. */
    fun parse(markdown: String): String? {
        if (!markdown.startsWith(PREFIX)) return null
        val start = markdown.take(headerLimit)
        val end = start.indexOf('\n').let { if (it < 0) start.length else it }
        val line = start.substring(0, end).removeSuffix("\r")
        if (!line.endsWith(SUFFIX) || line.length < PREFIX.length + SUFFIX.length) return null
        return line.substring(PREFIX.length, line.length - SUFFIX.length).takeIf { it.isNotBlank() && valid(it) }
    }

    fun body(markdown: String): String = if (parse(markdown) == null) markdown else markdown.substringAfter('\n', "")

    fun compose(description: String, body: String, original: String): String {
        require(valid(description))
        val previous = parse(original)
        if (previous != null && description == previous) {
            val end = original.indexOf('\n')
            if (end >= 0) return original.substring(0, end + 1) + body
            return if (body.isEmpty()) original else original.removeSuffix("\r") + "\n" + body
        }
        if (description.isBlank()) return body
        return "$PREFIX${description.trim()}$SUFFIX\n$body"
    }
}

/** Only directory entries can enter the prompt. No timestamps, relevance scores or document excerpts. */
class MemoryDirectory private constructor(val listing: String, val omitted: Int) {
    val isEmpty get() = listing.isEmpty() && omitted == 0

    companion object {
        val EMPTY = MemoryDirectory("", 0)
        private const val MAX_CHARS = 2_400

        fun from(paths: Collection<String>, description: (String) -> String? = { null }): MemoryDirectory {
            if (paths.isEmpty()) return EMPTY
            val listing = StringBuilder()
            var shown = 0
            for (path in paths.sorted()) {
                val entry = buildJsonObject {
                    put("path", path)
                    description(path)?.let { put("description", it) }
                }.toString()
                if (listing.length + (if (shown == 0) 0 else 1) + entry.length > MAX_CHARS) break
                if (shown != 0) listing.append('\n')
                listing.append(entry)
                shown++
            }
            return MemoryDirectory(listing.toString(), paths.size - shown)
        }
    }
}
