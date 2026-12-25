package com.henry.dalapp.server

import com.henry.dalapp.agent.ImageFileFormat
import com.henry.dalapp.env.ImageSnapshot
import com.henry.dalapp.env.SlidePreview
import com.henry.dalapp.env.SlideSketch
import com.henry.dalapp.env.saveSlide
import com.henry.dalapp.env.office.SlideLayout
import com.henry.dalapp.env.office.TextBoxGeometry
import com.henry.dalapp.env.office.alignOffsetX
import com.henry.dalapp.env.office.alignOffsetY
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.font.LineBreakMeasurer
import java.awt.font.TextAttribute
import java.awt.font.TextLayout
import java.awt.geom.Rectangle2D
import java.awt.image.BufferedImage
import java.text.AttributedString
import java.util.logging.Logger
import kotlinx.serialization.json.JsonObject

/** A headless diagram of the inspected page. Embedded resources and document font names are never opened. */
internal class ServerSlidePreview(private val images: ImageSnapshot) : SlidePreview {
    override fun sketch(page: JsonObject): SlideSketch {
        val slide = SlideLayout(page)
        val bitmap = BufferedImage(slide.width, slide.height, BufferedImage.TYPE_INT_RGB)
        val canvas = bitmap.createGraphics()
        val marks = try {
            canvas.color = Color.WHITE
            canvas.fillRect(0, 0, slide.width, slide.height)
            canvas.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            canvas.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON)
            slide.draw({ shape ->
                val previous = canvas.clip
                canvas.clip(shape.box())
                val frame = shape.frame
                val overflow = if (frame == null) {
                    canvas.color = Color(SlideLayout.OBJECT_FILL)
                    canvas.fill(shape.box())
                    labelFont?.let {
                        canvas.font = it
                        canvas.color = Color(SlideLayout.OBJECT_LABEL)
                        canvas.drawString("${shape.kind} · ${shape.id}", shape.left + 6f, shape.top + 22f)
                    }
                    false
                } else canvas.drawText(shape, frame)
                canvas.clip = previous
                overflow
            }) { shape, marked ->
                canvas.color = Color(if (marked) SlideLayout.WARNING else SlideLayout.OUTLINE)
                canvas.stroke = BasicStroke(if (marked) 3f else 1f)
                canvas.draw(shape.box())
                if (marked) labelFont?.let {
                    canvas.font = it
                    val tag = "#${shape.id}"
                    val width = canvas.fontMetrics.stringWidth(tag) + 10f
                    val x = (shape.right - width).coerceIn(0f, maxOf(0f, slide.width - width))
                    val y = shape.top.coerceIn(0f, maxOf(0f, slide.height - 22f))
                    canvas.fill(Rectangle2D.Float(x, y, width, 22f))
                    canvas.color = Color.WHITE
                    canvas.drawString(tag, x + 5f, y + 17f)
                }
            }
        } finally {
            canvas.dispose()
        }
        val bytes = bitmap.encodeImage(ImageFileFormat.PNG)
        return images.saveSlide(page, bytes, marks.warnings)
    }

    private fun SlideLayout.Shape.box() = Rectangle2D.Float(left, top, right - left, bottom - top)

    private class Line(val width: Float, val layout: TextLayout? = null)

    private fun Graphics2D.drawText(shape: SlideLayout.Shape, frame: TextBoxGeometry): Boolean {
        val size = shape.fontSize
        val font = labelFont?.deriveFont(size)
        val metrics = font?.getLineMetrics("Ag", fontRenderContext)
        val lineHeight = metrics?.height ?: size * 1.2f
        val lines = mutableListOf<Line>()
        var incomplete = false
        fun add(line: Line): Boolean {
            if (lines.size >= SlideLayout.MAX_LINES) {
                incomplete = true
                return false
            }
            lines += line
            return true
        }
        for (paragraph in shape.text.lineSequence()) {
            if (incomplete) break
            if (paragraph.isEmpty()) {
                add(Line(0f))
            } else if (font == null || font.canDisplayUpTo(paragraph) != -1) {
                // A minimal JRE may have no fonts or lack this script. Show the occupied rows rather
                // than invented text or a row of missing-glyph boxes; the receipt retains the text.
                var width = 0f
                for (code in paragraph.codePoints().toArray()) {
                    val advance = if (code < 128) size * 0.55f else size
                    if (frame.wrap && width > 0f && width + advance > frame.width) {
                        if (!add(Line(width))) break
                        width = 0f
                    }
                    width += advance
                }
                if (!incomplete) add(Line(width))
            } else if (!frame.wrap) {
                val layout = TextLayout(paragraph, font, fontRenderContext)
                add(Line(layout.advance, layout))
            } else {
                val text = AttributedString(paragraph).apply { addAttribute(TextAttribute.FONT, font) }
                val measure = LineBreakMeasurer(text.iterator, fontRenderContext)
                while (measure.position < paragraph.length) {
                    val layout = measure.nextLayout(frame.width)
                    if (!add(Line(layout.advance, layout))) break
                }
            }
        }
        val height = lines.size * lineHeight
        var y = frame.top + alignOffsetY(frame.verticalAlign, frame.height, height)
        color = Color(shape.color)
        for (line in lines) {
            val x = frame.left + alignOffsetX(frame.align, frame.width, line.width)
            if (line.layout != null) line.layout.draw(this, x, y + line.layout.ascent)
            else if (line.width > 0f) fill(Rectangle2D.Float(x, y + size * 0.2f, line.width, size * 0.7f))
            y += lineHeight
        }
        return shape.overflows(lines.maxOfOrNull { it.width } ?: 0f, height, incomplete)
    }
}

// Java 17's font manager can fail during initialization on fontless Linux installations.
private val labelFont: Font? by lazy {
    try {
        Font(Font.SANS_SERIF, Font.PLAIN, 16).also { it.canDisplay('0') }
    } catch (failure: Throwable) {
        if (failure !is InternalError && failure !is LinkageError && failure !is RuntimeException) throw failure
        Logger.getLogger(ServerSlidePreview::class.java.name).warning("Slide font unavailable: ${failure.javaClass.simpleName}")
        null
    }
}
