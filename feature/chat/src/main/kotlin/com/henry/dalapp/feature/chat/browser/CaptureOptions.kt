package com.henry.dalapp.feature.chat.browser

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

internal enum class CaptureFormat { PNG, PDF }

internal data class CaptureOptions(val format: CaptureFormat, val fullPage: Boolean, val selector: String?)

internal fun captureOptions(args: JsonObject): CaptureOptions {
    val format = when (val value = args["format"] ?: JsonPrimitive("png")) {
        JsonPrimitive("png") -> CaptureFormat.PNG
        JsonPrimitive("pdf") -> CaptureFormat.PDF
        else -> throw IllegalArgumentException("Unsupported capture format: $value")
    }
    val fullPage = args["fullPage"]?.let {
        require(it is JsonPrimitive && !it.isString) { "fullPage must be a boolean" }
        requireNotNull(it.booleanOrNull) { "fullPage must be a boolean" }
    } ?: false
    val selector = args["selector"]?.let {
        require(it is JsonPrimitive && it.isString && it.content.isNotBlank() && it.content.length <= 2_048) {
            "selector must be a nonempty CSS selector of at most 2048 characters"
        }
        it.content
    }
    return CaptureOptions(format, fullPage, selector)
}

internal data class CaptureRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top

    fun tiles(maxWidth: Int, maxHeight: Int): Sequence<CaptureRect> = sequence {
        require(maxWidth > 0 && maxHeight > 0) { "Capture viewport dimensions must be positive" }
        var y = top
        while (y < bottom) {
            var x = left
            val nextY = y + minOf(maxHeight, bottom - y)
            while (x < right) {
                val nextX = x + minOf(maxWidth, right - x)
                yield(CaptureRect(x, y, nextX, nextY))
                x = nextX
            }
            y = nextY
        }
    }
}
