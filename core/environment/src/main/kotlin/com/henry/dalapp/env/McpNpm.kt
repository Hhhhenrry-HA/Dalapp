package com.henry.dalapp.env

/** A registry coordinate, never a command, URL, local path, version range or npm alias. */
object McpNpm {
    private val namePart = "[a-z0-9][a-z0-9._-]*"
    private val name = Regex("(?:@$namePart/)?$namePart")
    private val version = Regex("[0-9]+\\.[0-9]+\\.[0-9]+(?:-[0-9A-Za-z.-]+)?")
    val entry = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
    fun validVersion(value: String) = value.length <= 80 && version.matches(value)
    fun validName(value: String) = value.length <= 214 && name.matches(value) && value !in setOf("node_modules", "favicon.ico")

    fun coordinate(source: String): Pair<String, String>? {
        val index = source.lastIndexOf('@')
        val pkg = if (index > 0) source.substring(0, index) else source
        val revision = if (index > 0) source.substring(index + 1) else "latest"
        if (!validName(pkg) || (revision != "latest" && !validVersion(revision))) return null
        return pkg to revision
    }

    fun validArgs(values: List<String>) = values.size <= 64 && values.sumOf { it.length } <= 8192 && values.all { value ->
        !value.contains("${'$'}{") && !value.contains("{{") && value.none { it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' }
    }
}
