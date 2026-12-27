package com.henry.dalapp.env

/**
 * The rules of one `.gitignore` file in [directory] (root-relative, "" for the root). A subset of
 * git's syntax: comments, blank lines, `!` negation, trailing `/` for directories only, `/` anchoring,
 * `*`, `?`, `**` and backslash escapes. A pattern using anything else, such as a bracket expression,
 * never matches: a search then shows more, never less. Matching is case-sensitive, like git's default.
 */
internal class GitIgnoreFile(val directory: String, text: String) {
    val rules: List<GitIgnoreRule> = text.lineSequence().mapNotNull(GitIgnoreRule::parse).toList()

    /** Null when no rule in this file speaks about [path]; otherwise whether the last matching rule ignores it. */
    fun decide(path: String, isDirectory: Boolean): Boolean? {
        val relative = when {
            directory.isEmpty() -> path
            path.startsWith("$directory/") -> path.substring(directory.length + 1)
            else -> return null
        }
        return rules.lastOrNull { it.matches(relative, isDirectory) }?.let { !it.negated }
    }
}

/** Shallow files first. A deeper file overrides a shallower one, and within a file the last match wins. */
internal fun List<GitIgnoreFile>.ignores(path: String, isDirectory: Boolean): Boolean =
    asReversed().firstNotNullOfOrNull { it.decide(path, isDirectory) } ?: false

internal class GitIgnoreRule private constructor(
    val negated: Boolean,
    private val directoryOnly: Boolean,
    private val anchored: Boolean,
    private val regex: Regex,
) {
    /** [relative] is relative to the rule's own directory and uses `/`. */
    fun matches(relative: String, isDirectory: Boolean): Boolean {
        if (directoryOnly && !isDirectory) return false
        return regex.matches(if (anchored) relative else relative.substringAfterLast('/'))
    }

    companion object {
        fun parse(line: String): GitIgnoreRule? {
            var text = line.removeSuffix("\r")
            if (text.isEmpty() || text.startsWith('#')) return null
            // Trailing spaces are dropped unless escaped with a backslash.
            while (text.endsWith(' ') && !text.endsWith("\\ ")) text = text.dropLast(1)
            val negated = text.startsWith('!')
            if (negated) text = text.drop(1)
            val directoryOnly = text.endsWith('/')
            if (directoryOnly) text = text.dropLast(1)
            // A slash at the start or in the middle anchors the pattern to the file's directory.
            val anchored = '/' in text
            text = text.removePrefix("/")
            if (text.isEmpty()) return null
            val regex = translate(text) ?: return UNSUPPORTED
            return GitIgnoreRule(negated, directoryOnly, anchored, Regex(regex))
        }

        /** A rule that never matches, for syntax this subset does not implement. */
        private val UNSUPPORTED = GitIgnoreRule(false, false, true, Regex("(?!)"))

        private fun translate(pattern: String): String? = buildString {
            var i = 0
            while (i < pattern.length) {
                val ch = pattern[i]
                when {
                    ch == '*' && pattern.startsWith("**", i) && (i == 0 || pattern[i - 1] == '/') &&
                        (i + 2 == pattern.length || pattern[i + 2] == '/') -> {
                        when {
                            // "**" alone, or a trailing "/**": everything (inside).
                            i + 2 == pattern.length -> append(".*")
                            // A leading "**/" or a middle "/**/": zero or more directories.
                            else -> { append("(?:.*/)?"); i++ }
                        }
                        i += 2
                        continue
                    }
                    // Other consecutive asterisks are ordinary asterisks.
                    ch == '*' -> { while (pattern.getOrNull(i + 1) == '*') i++; append("[^/]*") }
                    ch == '?' -> append("[^/]")
                    ch == '\\' -> {
                        val next = pattern.getOrNull(i + 1) ?: return null
                        append(Regex.escape(next.toString()))
                        i++
                    }
                    ch == '[' -> return null
                    else -> append(Regex.escape(ch.toString()))
                }
                i++
            }
        }
    }
}
