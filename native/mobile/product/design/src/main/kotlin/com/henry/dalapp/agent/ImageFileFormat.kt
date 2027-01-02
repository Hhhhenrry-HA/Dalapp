package com.henry.dalapp.agent

import kotlinx.serialization.Serializable

/** Only deviations are stored. The attachment's MIME type and bytes describe the actual image.
 * A partial batch reports its unavailable count once, on the first delivered image. */
@Serializable
data class ImageDeliveryIssue(
    val requestedFormat: ImageFileFormat? = null,
    val missingTransparency: Boolean = false,
    val missingAnimation: Boolean = false,
    val unavailable: Int = 0,
)

/** A file signature identifies the container only. Decoding and animation checks belong to the caller. */
@Serializable
enum class ImageFileFormat(val mime: String, val ext: String) {
    PNG("image/png", "png"), JPEG("image/jpeg", "jpg"), WEBP("image/webp", "webp"), GIF("image/gif", "gif");

    companion object {
        fun detect(bytes: ByteArray): ImageFileFormat? = when {
            bytes.matchesSignature(0, "\u0089PNG\r\n\u001a\n") -> PNG
            bytes.matchesSignature(0, "\u00ff\u00d8\u00ff") -> JPEG
            bytes.matchesSignature(0, "RIFF") && bytes.matchesSignature(8, "WEBP") -> WEBP
            bytes.matchesSignature(0, "GIF87a") || bytes.matchesSignature(0, "GIF89a") -> GIF
            else -> null
        }
    }
}

fun ByteArray.matchesSignature(start: Int, literal: String): Boolean =
    start in 0..(size - literal.length) && literal.indices.all { this[start + it] == literal[it].code.toByte() }
