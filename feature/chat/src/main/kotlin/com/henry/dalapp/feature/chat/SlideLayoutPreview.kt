package com.henry.dalapp.feature.chat

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import com.henry.dalapp.env.ImageSnapshot
import com.henry.dalapp.env.SlidePreview
import com.henry.dalapp.env.SlideSketch
import java.io.ByteArrayOutputStream
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlinx.serialization.json.*

private const val DEFAULT_HORIZONTAL_INSET_PT = 7.2f
private const val DEFAULT_VERTICAL_INSET_PT = 3.6f

internal data class RenderedSlide(val bitmap: Bitmap, val overflowIds: List<String>) {
    val warnings: List<String> get() = overflowIds.map { "possible_overflow:$it" }
}

internal data class TextBoxGeometry(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val align: String,
    val verticalAlign: String,
    val wrap: Boolean,
) {
    val width get() = right - left
    val height get() = bottom - top
}

internal fun slideIntersects(left: Float, top: Float, right: Float, bottom: Float, slideWidth: Float, slideHeight: Float): Boolean =
    left < slideWidth && right > 0f && top < slideHeight && bottom > 0f

internal fun JsonObject.textBoxGeometry(left: Float, top: Float, right: Float, bottom: Float, scale: Float): TextBoxGeometry {
    val insets = this["insets"] as? JsonObject
    val insetLeft = (insets?.points("left") ?: DEFAULT_HORIZONTAL_INSET_PT).coerceAtLeast(0f) * scale
    val insetTop = (insets?.points("top") ?: DEFAULT_VERTICAL_INSET_PT).coerceAtLeast(0f) * scale
    val insetRight = (insets?.points("right") ?: DEFAULT_HORIZONTAL_INSET_PT).coerceAtLeast(0f) * scale
    val insetBottom = (insets?.points("bottom") ?: DEFAULT_VERTICAL_INSET_PT).coerceAtLeast(0f) * scale
    val align = when (text("align")) {
        "center" -> "center"
        "right" -> "right"
        else -> "left"
    }
    val verticalAlign = when (text("verticalAlign")) {
        "middle" -> "middle"
        "bottom" -> "bottom"
        else -> "top"
    }
    return TextBoxGeometry(
        left = left + insetLeft,
        top = top + insetTop,
        right = right - insetRight,
        bottom = bottom - insetBottom,
        align = align,
        verticalAlign = verticalAlign,
        wrap = text("wrap") != "none",
    )
}

internal fun alignOffsetX(align: String, innerWidth: Float, layoutWidth: Float): Float = when (align) {
    "center" -> (innerWidth - layoutWidth) / 2f
    "right" -> innerWidth - layoutWidth
    else -> 0f
}

internal fun alignOffsetY(verticalAlign: String, innerHeight: Float, layoutHeight: Float): Float = when (verticalAlign) {
    "middle" -> maxOf(0f, (innerHeight - layoutHeight) / 2f)
    "bottom" -> maxOf(0f, innerHeight - layoutHeight)
    else -> 0f
}

/** A bounded diagram of known slide geometry, not an Office renderer. Never follow embedded URLs. */
internal class SlideLayoutPreview(resources: android.content.res.Resources, private val store: ImageSnapshot) : SlidePreview {
    private val diagram = SlideDiagram(resources)
    override fun sketch(page: JsonObject): SlideSketch {
        val rendered = diagram.render(page)
        val bytes = try {
            ByteArrayOutputStream().use { out ->
                check(rendered.bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
                out.toByteArray()
            }
        } finally { rendered.bitmap.recycle() }
        val image = store.save("slide-${page.number("page")}-layout.png", "image/png", bytes)
        return SlideSketch(image, rendered.warnings)
    }
}

internal class SlideDiagram(private val resources: android.content.res.Resources) {
    fun render(page: JsonObject): RenderedSlide {
        val width = requireNotNull(page.points("width"))
        val height = requireNotNull(page.points("height"))
        require(width > 0 && height > 0 && width / height in 0.1f..10f)
        val scale = 1440f / maxOf(width, height)
        val w = (width * scale).roundToInt()
        val h = (height * scale).roundToInt()
        val bitmap = Bitmap.createBitmap(w, h + 44, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.WHITE)
            val pen = Paint(Paint.ANTI_ALIAS_FLAG)
            val warnings = page.strings("warnings").filter { it.startsWith("out_of_bounds:") }.toSet()
            val overflowIds = mutableListOf<String>()
            var omitted = 0
            var clipped = 0
            canvas.save()
            canvas.clipRect(0, 0, w, h)
            for (shape in page.objects("shapes")) {
                val box = shape.bounds(scale)
                if (box == null || box.width() < 1f || box.height() < 1f ||
                    !slideIntersects(box.left, box.top, box.right, box.bottom, w.toFloat(), h.toFloat())) {
                    omitted++
                    continue
                }
                val label = shape.text("text").orEmpty()
                val id = shape.text("id").orEmpty()
                val outside = "out_of_bounds:$id" in warnings
                val overflow = if (label.isNotBlank()) {
                    val frame = shape.textBoxGeometry(box.left, box.top, box.right, box.bottom, scale)
                    if (frame.width < 1f || frame.height < 1f) true else {
                        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                            val title = shape.text("placeholder") in listOf("title", "ctrTitle")
                            val points = shape.points("fontSize") ?: if (title) 32f else 18f
                            textSize = (points * scale).coerceIn(4f, 240f)
                            color = shape.text("color")?.let(Color::parseColor) ?: Color.rgb(31, 48, 71)
                        }
                        val text = label.take(4096)
                        val alignment = when (frame.align) {
                            "center" -> Layout.Alignment.ALIGN_CENTER
                            "right" -> Layout.Alignment.ALIGN_OPPOSITE
                            else -> Layout.Alignment.ALIGN_NORMAL
                        }
                        val layoutWidth = if (frame.wrap) frame.width.toInt().coerceAtLeast(1) else {
                            val natural = text.split('\n').maxOfOrNull { paint.measureText(it) } ?: 0f
                            ceil(maxOf(frame.width, natural)).toInt().coerceIn(1, 32768)
                        }
                        val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, layoutWidth)
                            .setAlignment(alignment).setIncludePad(false).setMaxLines(128).build()
                        val offsetX = alignOffsetX(frame.align, frame.width, layoutWidth.toFloat())
                        val offsetY = alignOffsetY(frame.verticalAlign, frame.height, layout.height.toFloat())
                        canvas.save()
                        canvas.clipRect(box)
                        canvas.translate(frame.left + offsetX, frame.top + offsetY)
                        layout.draw(canvas)
                        canvas.restore()
                        val widest = (0 until layout.lineCount).maxOfOrNull { layout.getLineWidth(it) } ?: 0f
                        label.length != text.length || layout.height > frame.height + 1f || widest > frame.width + 1f ||
                            (layout.lineCount > 0 && layout.getLineEnd(layout.lineCount - 1) < text.length)
                    }
                } else {
                    canvas.save()
                    canvas.clipRect(box)
                    pen.style = Paint.Style.FILL
                    pen.color = Color.rgb(236, 241, 246)
                    canvas.drawRect(box, pen)
                    pen.color = Color.rgb(61, 87, 106)
                    pen.textSize = 18f
                    val kind = when (shape.text("kind")) {
                        "chart" -> R.string.product_slide_chart
                        "table" -> R.string.product_slide_table
                        "image" -> R.string.product_slide_image
                        "group" -> R.string.product_slide_group
                        else -> R.string.product_slide_object
                    }
                    canvas.drawText("${resources.getString(kind)} · $id", box.left + 6f, box.top + 22f, pen)
                    canvas.restore()
                    false
                }
                if (overflow && id.isNotEmpty()) overflowIds += id
                if (overflow || outside) clipped++
                pen.style = Paint.Style.STROKE
                pen.color = if (overflow || outside) Color.rgb(193, 54, 38) else Color.rgb(149, 172, 193)
                pen.strokeWidth = if (overflow || outside) 3f else 1f
                canvas.drawRect(box, pen)
                if ((overflow || outside) && id.isNotEmpty()) {
                    pen.textSize = 16f
                    val tag = "#$id"
                    val tagWidth = pen.measureText(tag) + 10f
                    val tagHeight = 22f
                    val tagLeft = (box.right - tagWidth).coerceIn(0f, maxOf(0f, w - tagWidth))
                    val tagTop = box.top.coerceIn(0f, maxOf(0f, h - tagHeight))
                    pen.style = Paint.Style.FILL
                    pen.color = Color.rgb(193, 54, 38)
                    canvas.drawRect(tagLeft, tagTop, tagLeft + tagWidth, tagTop + tagHeight, pen)
                    pen.color = Color.WHITE
                    canvas.drawText(tag, tagLeft + 5f, tagTop + 16f, pen)
                }
            }
            canvas.restore()
            pen.style = Paint.Style.FILL
            pen.color = Color.rgb(31, 48, 71)
            canvas.drawRect(0f, h.toFloat(), w.toFloat(), h + 44f, pen)
            pen.color = Color.WHITE
            val caption = resources.getString(R.string.product_slide_caption, page.number("page") ?: 1, clipped, omitted)
            pen.textSize = 19f
            val captionWidth = pen.measureText(caption)
            if (captionWidth > 0f) pen.textSize *= minOf(1f, (w - 24f) / captionWidth)
            canvas.drawText(caption, 12f, h + 28f, pen)
            return RenderedSlide(bitmap, overflowIds)
        } catch (failure: Throwable) {
            bitmap.recycle()
            throw failure
        }
    }

    private fun JsonObject.bounds(scale: Float): RectF? {
        val x = points("x") ?: return null
        val y = points("y") ?: return null
        val w = points("width") ?: return null
        val h = points("height") ?: return null
        return RectF(x * scale, y * scale, (x + w) * scale, (y + h) * scale)
    }
}

private fun JsonObject.points(key: String) = (this[key] as? JsonPrimitive)?.floatOrNull?.takeIf { it.isFinite() }
