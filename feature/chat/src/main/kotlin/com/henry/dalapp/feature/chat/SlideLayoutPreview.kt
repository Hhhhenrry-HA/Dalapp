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
import com.henry.dalapp.env.saveSlide
import com.henry.dalapp.env.office.SlideLayout
import com.henry.dalapp.env.office.alignOffsetX
import com.henry.dalapp.env.office.alignOffsetY
import java.io.ByteArrayOutputStream
import kotlin.math.ceil
import kotlinx.serialization.json.JsonObject

internal data class RenderedSlide(val bitmap: Bitmap, val warnings: List<String>)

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
        return store.saveSlide(page, bytes, rendered.warnings)
    }
}

internal class SlideDiagram(private val resources: android.content.res.Resources) {
    fun render(page: JsonObject): RenderedSlide {
        val slide = SlideLayout(page)
        val w = slide.width
        val h = slide.height
        val bitmap = Bitmap.createBitmap(w, h + 44, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.WHITE)
            val pen = Paint(Paint.ANTI_ALIAS_FLAG)
            canvas.save()
            canvas.clipRect(0, 0, w, h)
            val marks = slide.draw({ shape ->
                canvas.save()
                canvas.clipRect(shape.box())
                val frame = shape.frame
                val overflow = if (frame != null) {
                    val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                        textSize = shape.fontSize
                        color = shape.color or Color.BLACK
                    }
                    val text = shape.text
                    val alignment = when (frame.align) {
                        "center" -> Layout.Alignment.ALIGN_CENTER
                        "right" -> Layout.Alignment.ALIGN_OPPOSITE
                        else -> Layout.Alignment.ALIGN_NORMAL
                    }
                    val layoutWidth = if (frame.wrap) frame.width.toInt().coerceIn(1, 32768) else {
                        val natural = text.split('\n').maxOfOrNull { paint.measureText(it) } ?: 0f
                        ceil(maxOf(frame.width, natural)).toInt().coerceIn(1, 32768)
                    }
                    val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, layoutWidth)
                        .setAlignment(alignment).setIncludePad(false).setMaxLines(SlideLayout.MAX_LINES).build()
                    val offsetX = alignOffsetX(frame.align, frame.width, layoutWidth.toFloat())
                    val offsetY = alignOffsetY(frame.verticalAlign, frame.height, layout.height.toFloat())
                    canvas.translate(frame.left + offsetX, frame.top + offsetY)
                    layout.draw(canvas)
                    val widest = (0 until layout.lineCount).maxOfOrNull { layout.getLineWidth(it) } ?: 0f
                    shape.overflows(widest, layout.height.toFloat(),
                        layout.lineCount > 0 && layout.getLineEnd(layout.lineCount - 1) < text.length)
                } else {
                    pen.style = Paint.Style.FILL
                    pen.color = SlideLayout.OBJECT_FILL or Color.BLACK
                    canvas.drawRect(shape.box(), pen)
                    pen.color = SlideLayout.OBJECT_LABEL or Color.BLACK
                    pen.textSize = 18f
                    val kind = when (shape.kind) {
                        "chart" -> R.string.product_slide_chart
                        "table" -> R.string.product_slide_table
                        "image" -> R.string.product_slide_image
                        "group" -> R.string.product_slide_group
                        else -> R.string.product_slide_object
                    }
                    canvas.drawText("${resources.getString(kind)} · ${shape.id}", shape.left + 6f, shape.top + 22f, pen)
                    false
                }
                canvas.restore()
                overflow
            }) { shape, marked ->
                pen.style = Paint.Style.STROKE
                pen.color = (if (marked) SlideLayout.WARNING else SlideLayout.OUTLINE) or Color.BLACK
                pen.strokeWidth = if (marked) 3f else 1f
                canvas.drawRect(shape.box(), pen)
                if (marked) {
                    pen.textSize = 16f
                    val tag = "#${shape.id}"
                    val tagWidth = pen.measureText(tag) + 10f
                    val tagHeight = 22f
                    val tagLeft = (shape.right - tagWidth).coerceIn(0f, maxOf(0f, w - tagWidth))
                    val tagTop = shape.top.coerceIn(0f, maxOf(0f, h - tagHeight))
                    pen.style = Paint.Style.FILL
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
            val caption = resources.getString(R.string.product_slide_caption, slide.number, marks.clipped, marks.omitted)
            pen.textSize = 19f
            val captionWidth = pen.measureText(caption)
            if (captionWidth > 0f) pen.textSize *= minOf(1f, (w - 24f) / captionWidth)
            canvas.drawText(caption, 12f, h + 28f, pen)
            return RenderedSlide(bitmap, marks.warnings)
        } catch (failure: Throwable) {
            bitmap.recycle()
            throw failure
        }
    }

    private fun SlideLayout.Shape.box() = RectF(left, top, right, bottom)
}
