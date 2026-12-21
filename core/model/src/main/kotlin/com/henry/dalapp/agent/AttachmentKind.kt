package com.henry.dalapp.agent

import java.util.Locale

private val textAttachmentExtensions = setOf(
    "txt", "md", "markdown", "json", "csv", "tsv", "xml", "yaml", "yml", "toml", "ini", "log",
    "kt", "kts", "java", "py", "js", "ts", "tsx", "jsx", "c", "h", "cpp", "hpp", "cs", "go", "rs",
    "rb", "php", "swift", "sh", "bat", "ps1", "sql", "html", "css", "gradle", "properties",
)

/** Attachment kinds have the same meaning on the phone and on the hosted assistant. */
fun attachmentKind(name: String, mime: String): AttachmentKind = when {
    mime.startsWith("image/", ignoreCase = true) -> AttachmentKind.IMAGE
    mime.startsWith("text/", ignoreCase = true) || mime.equals("application/json", ignoreCase = true) ||
        name.substringAfterLast('.', "").lowercase(Locale.ROOT) in textAttachmentExtensions -> AttachmentKind.TEXT_DOCUMENT
    else -> AttachmentKind.BINARY
}
