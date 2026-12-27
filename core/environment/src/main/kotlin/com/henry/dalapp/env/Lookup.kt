package com.henry.dalapp.env

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * [gitIgnore]: a project folder's searches skip `.git` and what its `.gitignore` files ignore.
 * The search root itself is always searched, even when ignored.
 */
internal suspend fun lookup(name: String, args: JsonObject, fs: FileAccess, gitIgnore: Boolean = false,
                            onText: (FileEntry, ByteArray, String) -> Unit = { _, _, _ -> }): JsonObject =
    Lookup(fs, args, gitIgnore, onText).execute(name)

private class LookupFailure(val code: String, message: String) : IllegalArgumentException(message)

internal fun JsonObject.lookupInt(key: String, default: Int, max: Int = Int.MAX_VALUE, min: Int = 1): Int =
    (this[key] as? JsonPrimitive)?.intOrNull?.coerceIn(min, max) ?: default

internal fun lookupError(code: String, path: String, message: String, details: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {}): JsonObject =
    buildJsonObject {
        put("ok", false)
        put("error", code)
        put("path", path)
        put("message", message)
        details()
    }

private data class LookupSkip(val path: String, val reason: String, val cause: String? = null) {
    fun json() = buildJsonObject {
        put("path", path)
        put("reason", reason)
        cause?.let { put("cause", it.take(240)) }
    }
}

private class Lookup(private val fs: FileAccess, private val args: JsonObject, private val gitIgnore: Boolean,
                     private val onText: (FileEntry, ByteArray, String) -> Unit) {
    private fun str(key: String) = (args[key] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
    private val errors = ArrayList<LookupSkip>()
    private var skipped = 0
    private var path = ""

    suspend fun execute(name: String): JsonObject {
        val raw = str("path")
        return try {
            currentCoroutineContext().ensureActive()
            if ((name == ToolNames.LS || name == ToolNames.READ) && !(args["path"] as? JsonPrimitive).let { it?.isString == true }) {
                throw LookupFailure("path_required", "Supply a path; an empty path names the root.")
            }
            if ("path" in args && args["path"].patchString() == null) {
                throw LookupFailure("invalid_path", "Expected a root-relative path.")
            }
            path = try {
                fs.path(raw, allowRoot = true)
            } catch (e: CancellationException) {
                throw e
            } catch (_: IllegalArgumentException) {
                throw LookupFailure("invalid_path", "Supply a root-relative path inside the selected scope.")
            } catch (_: SecurityException) {
                throw LookupFailure("invalid_path", "Supply a root-relative path inside the selected scope.")
            }
            when (name) {
                ToolNames.LS, ToolNames.READ -> open(name == ToolNames.READ)
                ToolNames.GLOB, ToolNames.GREP -> search(name == ToolNames.GREP)
                else -> throw LookupFailure("unknown_tool", "Unknown lookup tool.")
            }.also { currentCoroutineContext().ensureActive() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: LookupFailure) {
            lookupError(e.code, path.ifEmpty { raw }, e.message.orEmpty())
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            lookupError("lookup_failed", path.ifEmpty { raw }, e.message.orEmpty().take(240))
        }
    }

    private suspend fun entry(at: String): FileEntry? = if (at.isEmpty()) FileEntry("", true, 0) else fs.stat(at)

    private suspend fun missing(code: String): JsonObject {
        val suggestions = suggestions(path)
        return lookupError(code, path, "Path not found in this scope.") {
            put("suggestions", buildJsonArray { suggestions.forEach { add(it) } })
        }
    }

    // Look in the nearest existing parent. This does not turn a typo into a recursive scan.
    private suspend fun suggestions(target: String): List<String> {
        var part = target
        while (part.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val parent = part.substringBeforeLast('/', "")
            try {
                val dir = entry(parent)
                if (dir?.directory == true && !dir.blocked) {
                    val name = part.substringAfterLast('/').lowercase()
                    return fs.list(parent).asSequence().filterNot { it.blocked }.map {
                        val child = it.path.substringAfterLast('/').lowercase()
                        val common = name.commonPrefixWith(child).length
                        val rank = when {
                            name == child -> 1000
                            child.contains(name) || name.contains(child) -> 100 + common
                            else -> common
                        }
                        it.path to rank
                    }.sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first })
                        .take(3).map { it.first }.toList()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
            }
            part = parent
        }
        return emptyList()
    }

    private suspend fun open(read: Boolean): JsonObject {
        val target = entry(path) ?: return missing(if (read) "file_not_found" else "directory_not_found")
        if (target.blocked) return lookupError("unsupported_path", path, "This entry cannot be opened.")
        if (!read && !target.directory) return lookupError("not_a_directory", path, "This path is a file. Use Read for its contents.")
        val tail = "tail" in args
        val columns = "column" in args || "endColumn" in args
        if (read && tail && (columns || "offset" in args || "limit" in args)) {
            return lookupError("read_tail_range_conflict", path, "Use tail by itself, without offset, limit or columns.")
        }
        if (target.directory) {
            if (read && (tail || columns)) return lookupError(
                "read_directory_range_invalid", path, "Directory pages use offset and limit.",
            )
            val entries = fs.list(path).sortedWith(compareBy<FileEntry> { !it.directory }.thenBy(lookupPathOrder) { it.path })
            val offset = args.lookupInt("offset", 1)
            val maximum = if (read) LOOKUP_READ_LIMIT else LOOKUP_LS_MAX
            val limit = args.lookupInt("limit", if (read) maximum else LOOKUP_LS_DEFAULT, maximum)
            if (offset > entries.size.coerceAtLeast(1)) return lookupError(
                if (read) "read_offset_out_of_range" else "list_offset_out_of_range", path, "Offset is past the last entry.",
            ) { put("entryCount", entries.size); put("offset", offset) }
            val page = LookupPage(offset, limit)
            for (index in (offset - 1) until entries.size) {
                currentCoroutineContext().ensureActive()
                if (!page.append(entryItem(entries[index]))) break
            }
            val end = offset - 1 + page.items.size
            return buildJsonObject {
                put("ok", true)
                put("path", path)
                put("directoryPath", path)
                put("type", "directory")
                put("total", entries.size)
                put("offset", offset)
                put("limit", limit)
                put("startEntry", if (page.items.isEmpty()) 0 else offset)
                put("endEntry", end)
                put("returned", page.items.size)
                put("items", JsonArray(page.items))
                put("hasMoreAfter", end < entries.size)
                put("truncated", end < entries.size)
                put("nextOffset", if (end < entries.size) JsonPrimitive(end + 1) else JsonNull)
            }
        }
        return LookupReadMemory.read(target, fs) { loaded ->
            val bytes = loaded.getOrThrow()
            val text = try {
                bytes.fileText()
            } catch (_: IllegalArgumentException) {
                return@read lookupError("unsupported_text_file", path, "Read accepts UTF-8 text files.")
            }
            lookupReadText(path, text, bytes.size, args).also {
                if (it["ok"] == JsonPrimitive(true)) onText(target, bytes, text)
            }
        }
    }

    private fun skip(path: String, reason: String, cause: String? = null) {
        skipped++
        if (errors.size < LOOKUP_RESULT_LIMIT) errors.add(LookupSkip(path, reason, cause))
    }

    private suspend fun files(target: FileEntry): List<FileEntry> {
        // Each pending entry carries the ignore files of its ancestors, shallowest first.
        val pending = ArrayDeque<Pair<FileEntry, List<GitIgnoreFile>>>()
        val result = ArrayList<FileEntry>()
        pending.addLast(target to if (gitIgnore && target.directory) ancestorIgnores(target.path) else emptyList())
        while (pending.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val (file, ignores) = pending.removeLast()
            when {
                file.blocked -> skip(file.path, "unsupported_path")
                !file.directory -> result.add(file)
                else -> try {
                    val children = fs.list(file.path)
                    if (!gitIgnore) children.forEach { pending.addLast(it to ignores) } else {
                        val inner = ignores + listOfNotNull(children.firstOrNull { it.path == child(file.path, GITIGNORE) }
                            ?.let { ignoreFile(file.path, it) })
                        for (entry in children) {
                            if (entry.directory && entry.path.substringAfterLast('/') == ".git") continue
                            if (!inner.ignores(entry.path, entry.directory)) pending.addLast(entry to inner)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    skip(file.path, "list_failed", e.message)
                }
            }
        }
        return result.sortedWith(compareBy(lookupPathOrder) { it.path })
    }

    /** Rules above the search root still apply below it, as in git. */
    private suspend fun ancestorIgnores(root: String): List<GitIgnoreFile> {
        if (root.isEmpty()) return emptyList()
        val parents = root.split('/').dropLast(1).runningReduce { parent, part -> "$parent/$part" }
        return (listOf("") + parents).mapNotNull { directory ->
            val path = child(directory, GITIGNORE)
            val entry = try {
                fs.stat(path)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                skip(path, "read_failed", e.message)
                null
            }
            entry?.let { ignoreFile(directory, it) }
        }
    }

    /** Git does not follow a linked `.gitignore`. An unreadable one is reported, and its rules are not applied. */
    private suspend fun ignoreFile(directory: String, entry: FileEntry): GitIgnoreFile? {
        if (entry.directory || entry.blocked) return null
        return try {
            GitIgnoreFile(directory, fs.read(entry.path, entry.size).decodeToString())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            skip(entry.path, "read_failed", e.message)
            null
        }
    }

    private fun child(directory: String, name: String) = if (directory.isEmpty()) name else "$directory/$name"

    private suspend fun search(grep: Boolean): JsonObject {
        val pattern = str("pattern")
        if (pattern.isBlank()) throw LookupFailure(if (grep) "empty_query" else "glob_pattern_required", "Supply a search pattern.")
        if (grep && "include" in args && args["include"].patchString() == null)
            throw LookupFailure("invalid_glob", "Expected one glob pattern for include.")
        if (grep && "useRegex" in args && args["useRegex"] != JsonPrimitive(true) && args["useRegex"] != JsonPrimitive(false))
            throw LookupFailure("invalid_regex", "useRegex must be a boolean.")
        val include = str("include")
        val glob = (if (grep) include.takeIf { it.isNotBlank() } else pattern)?.let {
            try {
                LookupGlob(it)
            } catch (e: IllegalArgumentException) {
                throw LookupFailure("invalid_glob", "The glob pattern is invalid: ${e.message.orEmpty().take(240)}")
            }
        }
        val useRegex = (args["useRegex"] as? JsonPrimitive)?.booleanOrNull ?: true
        val regex = if (grep && useRegex) try {
            Regex(pattern, RegexOption.IGNORE_CASE)
        } catch (e: IllegalArgumentException) {
            throw LookupFailure("invalid_regex", "The regular expression is invalid: ${e.message.orEmpty().take(240)}")
        } else null
        val target = entry(path) ?: return missing("path_not_found")
        val candidates = files(target).filter { glob == null || glob.matches(it.path, path, target.directory) }
        val offset = args.lookupInt("offset", 0, min = 0)
        val limit = args.lookupInt("limit", LOOKUP_RESULT_LIMIT, LOOKUP_RESULT_LIMIT)
        val page = LookupPage(offset, limit)
        if (!grep) {
            for ((index, file) in candidates.withIndex()) {
                currentCoroutineContext().ensureActive()
                if (index >= offset && !page.append(entryItem(file))) break
            }
            return buildJsonObject {
                put("ok", true)
                put("pattern", pattern)
                put("searchPath", path)
                put("total", candidates.size)
                putPage(page, offset + page.items.size < candidates.size)
                putSkipped()
                put("searchComplete", skipped == 0)
            }
        }
        val context = args.lookupInt("contextLines", 0, LOOKUP_CONTEXT_LIMIT, min = 0)
        val outputMode = str("outputMode").ifEmpty { "content" }
        val content = outputMode == "content"
        if (!content && outputMode != "count" && outputMode != "files_with_matches") {
            throw LookupFailure("invalid_output_mode", "Choose content, count, or files_with_matches for outputMode.")
        }
        var scannedFiles = 0
        var matchedFiles = 0L
        var totalMatches = 0L
        var truncated = false
        for (file in candidates) {
            currentCoroutineContext().ensureActive()
            val count = LookupReadMemory.read(file, fs) { loaded ->
                val bytes = loaded.getOrElse { error ->
                    skip(file.path, "read_failed", error.message)
                    return@read null
                }
                val text = try {
                    bytes.fileText()
                } catch (_: IllegalArgumentException) {
                    skip(file.path, "unsupported_text_file")
                    return@read null
                }
                scannedFiles++
                val source = LookupText(text)
                var matches = 0
                for (row in source.rows()) {
                    currentCoroutineContext().ensureActive()
                    val line = source.text.substring(row.start, row.end)
                    if (regex?.containsMatchIn(line) ?: line.contains(pattern, ignoreCase = true)) {
                        matches++
                        if (content && totalMatches + matches > offset && !truncated && !page.append(
                                buildJsonObject {
                                    put("path", file.path)
                                    put("line", row.number)
                                    put("text", source.excerpt(row))
                                    put("context", if (context > 0) JsonPrimitive(source.context(row, context)) else JsonNull)
                                },
                            )) truncated = true
                    }
                }
                if (matches > 0) onText(file, bytes, text)
                matches
            } ?: continue
            if (count == 0) continue
            totalMatches += count
            matchedFiles++
            if (!content && matchedFiles > offset && !page.append(buildJsonObject {
                    put("path", file.path)
                    put("matchCount", count)
                })) truncated = true
            if (truncated) break
        }
        val complete = !truncated && skipped == 0
        return buildJsonObject {
            put("ok", true)
            put("pattern", pattern)
            put("searchPath", path)
            put("include", include)
            put("useRegex", useRegex)
            put("outputMode", outputMode)
            put("contextLines", context)
            put("matchesFound", totalMatches)
            put("matchedFilesSeen", matchedFiles)
            put("scannedFiles", scannedFiles)
            put("candidateFiles", candidates.size)
            putPage(page, truncated)
            putSkipped()
            put("searchComplete", complete)
            if (complete) {
                put("totalMatches", totalMatches)
                put("matchedFiles", matchedFiles)
            }
        }
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.putSkipped() {
        put("skippedFiles", skipped)
        put("skippedPaths", buildJsonArray { errors.forEach { add(it.path) } })
        put("readErrors", buildJsonArray { errors.forEach { add(it.json()) } })
        put("skippedPathsTruncated", skipped > errors.size)
    }
}

private val lookupPathOrder = String.CASE_INSENSITIVE_ORDER.thenComparing(Comparator.naturalOrder<String>())
private const val GITIGNORE = ".gitignore"

private fun entryItem(entry: FileEntry) = buildJsonObject {
    put("name", entry.path.substringAfterLast('/'))
    put("path", entry.path)
    put("type", if (entry.directory) "directory" else "file")
    if (!entry.directory && !entry.blocked) put("sizeBytes", entry.size)
    if (entry.blocked) put("blocked", true)
}

private class LookupPage(val offset: Int, val limit: Int) {
    val items = ArrayList<JsonObject>()
    private var chars = 0

    fun append(item: JsonObject): Boolean {
        val addition = item.toString().length + 1
        if (items.size >= limit || (items.isNotEmpty() && chars + addition > LOOKUP_CHAR_BUDGET)) return false
        items.add(item)
        chars += addition
        return true
    }
}

private fun kotlinx.serialization.json.JsonObjectBuilder.putPage(page: LookupPage, truncated: Boolean) {
    put("offset", page.offset)
    put("limit", page.limit)
    put("items", JsonArray(page.items))
    put("returned", page.items.size)
    put("truncated", truncated)
    put("nextOffset", if (truncated) JsonPrimitive(page.offset.toLong() + page.items.size) else JsonNull)
}

private class LookupGlob(pattern: String) {
    private val normalized = pattern.replace('\\', '/').trim()
    private val basenameOnly = '/' !in normalized
    private val regex = Regex(fragment(normalized), RegexOption.IGNORE_CASE)

    fun matches(path: String, root: String, directory: Boolean): Boolean =
        (basenameOnly && regex.matches(path.substringAfterLast('/'))) || regex.matches(path) ||
            (directory && root.isNotEmpty() && regex.matches(path.removePrefix("$root/")))

    private fun fragment(pattern: String, depth: Int = 0): String = buildString {
        require(depth < 32) { "Too many nested alternatives." }
        var i = 0
        while (i < pattern.length) {
            when (val ch = pattern[i]) {
                '*' -> {
                    val start = i
                    while (pattern.getOrNull(i + 1) == '*') i++
                    append(when {
                        i == start -> "[^/]*"
                        pattern.getOrNull(i + 1) == '/' -> { i++; "(?:[^/]+/)*" }
                        else -> "(?s:.*)"
                    })
                }
                '?' -> append("[^/]")
                '[' -> {
                    val end = pattern.indexOf(']', i + 1)
                    val raw = if (end >= 0) pattern.substring(i + 1, end) else ""
                    val negated = raw.startsWith('!')
                    val chars = if (negated) raw.drop(1) else raw
                    if (chars.isEmpty()) append("\\[") else {
                        append("(?=[^/])[")
                        if (negated) append('^')
                        chars.forEach { if (it in "[^&\\") append('\\'); append(it) }
                        append(']')
                        i = end
                    }
                }
                '{' -> {
                    var level = 1
                    var end = i + 1
                    var start = end
                    var inClass = false
                    val alternatives = ArrayList<String>()
                    while (end < pattern.length) {
                        val token = pattern[end]
                        if (token == ']') inClass = false
                        if (!inClass) when (token) {
                            '[' -> inClass = true
                            '{' -> level++
                            '}' -> if (--level == 0) break
                            ',' -> if (level == 1) { alternatives.add(pattern.substring(start, end)); start = end + 1 }
                        }
                        end++
                    }
                    if (level == 0 && alternatives.isNotEmpty()) {
                        alternatives.add(pattern.substring(start, end))
                        append(alternatives.joinToString("|", "(?:", ")") { fragment(it, depth + 1) })
                        i = end
                    } else append("\\{")
                }
                else -> {
                    if (ch in ".^$+()|}") append('\\')
                    append(ch)
                }
            }
            i++
        }
    }
}
