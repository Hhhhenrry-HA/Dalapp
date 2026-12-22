package com.henry.dalapp.feature.chat.browser

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfDocument
import android.os.Looper
import android.webkit.WebView
import com.henry.dalapp.env.ReadByteBudget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.coroutines.resume
import kotlin.math.ceil
import kotlin.math.floor

private const val MAX_EXPORT_PIXELS = 12_000_000L
// Concurrent screenshots and PDF tiles share the previous single-export ARGB allocation ceiling.
private val bitmapBudget = ReadByteBudget(MAX_EXPORT_PIXELS * 4)
private const val MAX_EXPORT_EDGE = 32_768
private const val MAX_PDF_PAGES = 64
private const val VISUAL_TIMEOUT_MS = 5_000L

/** Exports the viewport, scrollable page, or the matching element's bounding box. */
internal suspend fun capturePage(view: WebView, args: JsonObject, destination: File) {
    check(Looper.myLooper() == Looper.getMainLooper()) { "Web capture must run on the main thread" }
    check(view.width > 0 && view.height > 0) { "WebView has not been laid out" }
    val options = captureOptions(args)
    val scrollX = view.scrollX
    val scrollY = view.scrollY
    val horizontalBar = view.isHorizontalScrollBarEnabled
    val verticalBar = view.isVerticalScrollBarEnabled
    try {
        awaitChart(view)
        view.isHorizontalScrollBarEnabled = false
        view.isVerticalScrollBarEnabled = false
        view.awaitCaptureFrame()
        val rect = view.captureBounds(options)
        require(rect.width in 1..MAX_EXPORT_EDGE && rect.height in 1..MAX_EXPORT_EDGE &&
            rect.width.toLong() * rect.height <= MAX_EXPORT_PIXELS) { "Web capture exceeds the export size limit" }
        bitmapBudget.withBytes(rect.width.toLong() * rect.height * 4) {
            writeCapture(destination) { target ->
                when (options.format) {
                    CaptureFormat.PNG -> view.capturePng(rect, target)
                    CaptureFormat.PDF -> view.capturePdf(rect, target)
                }
            }
        }
    } finally {
        if (BrowserHost.alive(view)) {
            if (view.scrollX != scrollX || view.scrollY != scrollY) view.scrollTo(scrollX, scrollY)
            view.isHorizontalScrollBarEnabled = horizontalBar
            view.isVerticalScrollBarEnabled = verticalBar
        }
    }
}

private suspend fun awaitChart(view: WebView) {
    val terminalState = withTimeoutOrNull(VISUAL_TIMEOUT_MS) {
        suspend fun state() = (pageScript(view, "document.body?.dataset.dalappChart ?? null") as? JsonPrimitive)
            ?.contentOrNull.orEmpty()
        var current = state()
        while (current == "pending") {
            delay(30)
            current = state()
        }
        current
    } ?: throw IOException("Chart rendering timed out")
    if (terminalState == "error") throw IOException("Could not render chart")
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

private suspend fun WebView.captureBounds(options: CaptureOptions): CaptureRect {
    if (options.selector == null && !options.fullPage) {
        return CaptureRect(scrollX, scrollY, scrollX + width, scrollY + height)
    }
    val selector = options.selector?.let { JsonPrimitive(it).toString() } ?: "null"
    val geometry = pageScript(this, """
        (() => {
            const root = document.scrollingElement;
            if (!root) return null;
            const width = Math.max(root.scrollWidth, innerWidth);
            const height = Math.max(root.scrollHeight, innerHeight);
            const viewport = visualViewport?.width || innerWidth;
            const selector = $selector;
            if (selector === null) return {left:0, top:0, right:width, bottom:height, viewport};
            let element;
            try { element = document.querySelector(selector); }
            catch (_) { return {error:'invalid_selector'}; }
            if (!element) return {error:'missing_element'};
            const box = element.getBoundingClientRect();
            if (!box.width || !box.height) return {error:'empty_element'};
            return {
                left:Math.max(0, box.left + scrollX), top:Math.max(0, box.top + scrollY),
                right:Math.min(width, box.right + scrollX), bottom:Math.min(height, box.bottom + scrollY), viewport
            };
        })()
    """.trimIndent()) as? JsonObject ?: throw IOException("Could not measure the web page")
    when ((geometry["error"] as? JsonPrimitive)?.content) {
        "invalid_selector" -> throw IllegalArgumentException("Invalid CSS selector")
        "missing_element" -> throw IOException("No element matches the CSS selector")
        "empty_element" -> throw IOException("The selected element has no rendered area")
    }
    fun number(key: String): Double = (geometry[key] as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() }
        ?: throw IOException("Invalid web page geometry")
    val scale = width / number("viewport")
    if (!scale.isFinite() || scale <= 0) throw IOException("Invalid web page scale")
    fun edge(key: String, round: (Double) -> Double): Int {
        val pixels = round(number(key) * scale)
        if (pixels !in 0.0..Int.MAX_VALUE.toDouble()) throw IOException("Web page dimensions are out of range")
        return pixels.toInt()
    }
    return CaptureRect(edge("left", ::floor), edge("top", ::floor), edge("right", ::ceil), edge("bottom", ::ceil))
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

private suspend fun WebView.capturePng(rect: CaptureRect, target: File) {
    val bitmap = Bitmap.createBitmap(rect.width, rect.height, Bitmap.Config.ARGB_8888)
    try {
        bitmap.eraseColor(Color.WHITE)
        val canvas = Canvas(bitmap)
        for (tile in rect.tiles(width, height)) drawTile(canvas, tile, rect.left, rect.top)
        withContext(Dispatchers.IO) {
            target.outputStream().buffered().use {
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) throw IOException("Could not encode the web screenshot")
            }
        }
    } finally {
        bitmap.recycle()
    }
}

private suspend fun WebView.capturePdf(rect: CaptureRect, target: File) {
    val tiles = rect.tiles(width, height).take(MAX_PDF_PAGES + 1).toList()
    require(tiles.size <= MAX_PDF_PAGES) { "Web PDF exceeds the page limit" }
    val pdf = PdfDocument()
    val images = mutableListOf<Bitmap>()
    try {
        for ((index, tile) in tiles.withIndex()) {
            val bitmap = Bitmap.createBitmap(tile.width, tile.height, Bitmap.Config.ARGB_8888)
            images.add(bitmap)
            bitmap.eraseColor(Color.WHITE)
            drawTile(Canvas(bitmap), tile, tile.left, tile.top)
            val pdfPage = pdf.startPage(PdfDocument.PageInfo.Builder(tile.width, tile.height, index + 1).create())
            try {
                pdfPage.canvas.drawBitmap(bitmap, 0f, 0f, null)
            } finally {
                pdf.finishPage(pdfPage)
            }
        }
        withContext(Dispatchers.IO) { target.outputStream().buffered().use { pdf.writeTo(it) } }
    } finally {
        try {
            pdf.close()
        } finally {
            images.forEach(Bitmap::recycle)
        }
    }
}

private suspend fun writeCapture(destination: File, render: suspend (File) -> Unit) {
    val outputPath = destination.absoluteFile.toPath()
    var temp: Path? = null
    try {
        withContext(Dispatchers.IO) { temp = Files.createTempFile(outputPath.parent, ".web-capture-", ".tmp") }
        val path = checkNotNull(temp)
        render(path.toFile())
        withContext(Dispatchers.IO) {
            Files.move(path, outputPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }
    } finally {
        temp?.let { path -> withContext(NonCancellable + Dispatchers.IO) { Files.deleteIfExists(path) } }
    }
}
