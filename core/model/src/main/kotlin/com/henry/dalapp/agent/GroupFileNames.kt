package com.henry.dalapp.agent

/** Public order is the source of the 1-based selector, including duplicate filenames. */
fun GroupEvent.publicFileNames(): List<String> = if (attachments.isEmpty()) attachmentNames.map(::publicName)
    else attachments.map { publicName(it.name) }

fun MessageAttachment.withPublicName(): MessageAttachment {
    val public = publicName(name)
    return if (public == name) this else copy(name = public)
}

private fun publicName(value: String): String = value.substringAfterLast('/').substringAfterLast('\\')
    .filterNot(Char::isISOControl).trim().take(160).trimEnd { it.isHighSurrogate() || it.isWhitespace() }
    .takeUnless { it.isEmpty() || it == "." || it == ".." } ?: "attachment"
