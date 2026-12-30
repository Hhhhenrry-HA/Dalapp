package com.henry.dalapp.network

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfDocument
import android.webkit.WebView
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.math.ceil
import kotlin.math.floor
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.*

private const val VISUAL_TIMEOUT_MS = 5000L
private data class CaptureRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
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

private fun WebView.bounds(geometry: JsonObject?): CaptureRect {
    if (geometry == null) return CaptureRect(scrollX, scrollY, scrollX + width, scrollY + height)
    fun value(k: String) = geometry.getValue(k).jsonPrimitive.double.also { require(it.isFinite()) }
    val ratio = width / value("viewport")
    require(ratio.isFinite() && ratio > 0)
    return CaptureRect(floor(value("left") * ratio).toInt(), floor(value("top") * ratio).toInt(),
        ceil(value("right") * ratio).toInt(), ceil(value("bottom") * ratio).toInt())
}

// Android owns live bitmaps and encoded buffers. Both allocations are
// released on cancellation, including while a different page is rendering.
private class CaptureBudget {
    private val used = kotlinx.coroutines.flow.MutableStateFlow(0L)
    suspend fun <T> using(cost: Long, capacity: Long, block: suspend () -> T): T {
        require(cost in 1..capacity)
        used.first { current -> current + cost <= capacity && used.compareAndSet(current, current + cost) }
        return try { block() } finally { used.update { it - cost } }
    }
}

private val pixels = CaptureBudget()
private val files = CaptureBudget()

private class Encoded(private val limit: Int) : ByteArrayOutputStream() {
    override fun write(b: Int) {
        if (size() >= limit) throw IOException("capture")
        super.write(b)
    }
    override fun write(b: ByteArray, off: Int, len: Int) {
        if (len > limit - size()) throw IOException("capture")
        super.write(b, off, len)
    }
}

internal suspend fun WebView.capture(
    pdf: Boolean, geometry: JsonObject?, budget: JsonObject,
    current: suspend () -> Unit, deliver: suspend (ByteArray) -> Unit,
) {
    val max = budget.getValue("file").jsonPrimitive.int
    files.using(max.toLong(), budget.getValue("total").jsonPrimitive.long) {
        current()
        val bytes = render(pdf, geometry, max, budget.getValue("pixels").jsonPrimitive.long, current)
        current()
        deliver(bytes)
    }
}

private suspend fun WebView.render(pdf: Boolean, geometry: JsonObject?, limit: Int, maxPixels: Long, current: suspend () -> Unit): ByteArray {
    val oldX = scrollX
    val oldY = scrollY
    val horizontal = isHorizontalScrollBarEnabled
    val vertical = isVerticalScrollBarEnabled
    val output = Encoded(limit)
    try {
        isHorizontalScrollBarEnabled = false
        isVerticalScrollBarEnabled = false
        awaitCaptureFrame()
        val rect = bounds(geometry)
        require(width > 0 && height > 0 && rect.left >= 0 && rect.top >= 0 &&
            rect.width in 1..32768 && rect.height in 1..32768 &&
            rect.width.toLong() * rect.height <= maxPixels)
        pixels.using(rect.width.toLong() * rect.height, maxPixels) {
            val tiles = rect.tiles(width, height)
            if (pdf) {
                val doc = PdfDocument()
                try {
                    for ((index, tile) in tiles.withIndex()) {
                        require(index < 64)
                        current()
                        val page = doc.startPage(PdfDocument.PageInfo.Builder(tile.width, tile.height, index+1).create())
                        try {
                            page.canvas.drawColor(Color.WHITE)
                            drawTile(page.canvas, tile, tile.left, tile.top)
                        } finally { doc.finishPage(page) }
                    }
                    withContext(Dispatchers.IO) { doc.writeTo(output) }
                } finally { doc.close() }
            } else {
                val bitmap = Bitmap.createBitmap(rect.width, rect.height, Bitmap.Config.ARGB_8888)
                try {
                    bitmap.eraseColor(Color.WHITE)
                    val canvas = Canvas(bitmap)
                    for (tile in tiles) {
                        current()
                        drawTile(canvas, tile, rect.left, rect.top)
                    }
                    withContext(Dispatchers.IO) { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) }
                } finally { bitmap.recycle() }
            }
        }
        return output.toByteArray()
    } finally {
        if (isAttachedToWindow) {
            scrollTo(oldX, oldY)
            isHorizontalScrollBarEnabled = horizontal
            isVerticalScrollBarEnabled = vertical
        }
    }
}

private suspend fun WebView.awaitCaptureFrame() {
    withTimeoutOrNull(VISUAL_TIMEOUT_MS) {
        suspendCancellableCoroutine<Unit> { continuation ->
            postVisualStateCallback(0, object : WebView.VisualStateCallback() {
                override fun onComplete(requestId: Long) {
                    if (continuation.isActive) continuation.resume(Unit)
                }
            })
        }
    } ?: throw IOException("WebView did not provide a rendered frame")
}

private suspend fun WebView.drawTile(canvas: Canvas, tile: CaptureRect, originX: Int, originY: Int) {
    currentCoroutineContext().ensureActive()
    val x = scrollX
    val y = scrollY
    if (tile.left < x || tile.top < y || tile.right > x + width || tile.bottom > y + height) {
        scrollTo(tile.left, tile.top)
        awaitCaptureFrame()
    }
    // CSS pixel bounds and native scroll bounds can disagree by a pixel at the far edge.
    if (tile.left < scrollX || tile.top < scrollY ||
        tile.right.toLong() > scrollX.toLong() + width + 2 || tile.bottom.toLong() > scrollY.toLong() + height + 2) {
        throw IOException("WebView could not expose the requested capture region")
    }
    val save = canvas.save()
    try {
        canvas.translate(-originX.toFloat(), -originY.toFloat())
        canvas.clipRect(tile.left, tile.top, tile.right, tile.bottom)
        draw(canvas)
    } finally {
        canvas.restoreToCount(save)
    }
}
