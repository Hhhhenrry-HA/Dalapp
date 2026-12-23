package com.henry.dalapp.model

/** The same literal relative path crosses the tool, history receipt and file delivery boundaries. */
object WorkspacePath {
    const val MAX_DELIVERY_BYTES = 32L * 1024 * 1024
    const val STAGING_PREFIX = ".dalapp-txn-"
    private val drive = Regex("^[A-Za-z]:")

    fun hasDrivePrefix(path: String) = drive.containsMatchIn(path)
    fun isUtf8(path: String) = Charsets.UTF_8.newEncoder().canEncode(path)

    fun deliverySegments(path: String): List<String>? {
        if (path.length !in 1..4096 || path.any(Char::isISOControl)) return null
        return segments(path)?.takeIf { parts -> parts.size <= 64 && parts.all { it.encodeToByteArray().size <= 255 } }
    }

    /** A public path never names the root or a transaction's private files. */
    fun segments(path: String): List<String>? {
        if ('\\' in path || '\u0000' in path || hasDrivePrefix(path) || !isUtf8(path)) return null
        return path.split('/').takeUnless { parts ->
            parts.any { it.isBlank() || it == "." || it == ".." || it.startsWith(STAGING_PREFIX) }
        }
    }
}
