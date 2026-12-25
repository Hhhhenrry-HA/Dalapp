package com.henry.dalapp.env.office

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.roundToInt

private const val DEFAULT_HORIZONTAL_INSET_PT = 7.2f
private const val DEFAULT_VERTICAL_INSET_PT = 3.6f

/** One bounded projection of OfficeDocuments.inspect. Only type measurement and drawing depend on the host. */
class SlideLayout(page: JsonObject) {
    val number = page.getValue("page").jsonPrimitive.int
    val width: Int
    val height: Int
    private val scale: Float
    private val shapes = page.getValue("shapes") as JsonArray
    private val warnings = (page.getValue("warnings") as JsonArray).map { it.jsonPrimitive.content }.toSet()

    init {
        val w = requireNotNull(page.points("width"))
        val h = requireNotNull(page.points("height"))
        require(w > 0 && h > 0 && w / h in 0.1f..10f)
        scale = 1440f / maxOf(w, h)
        width = (w * scale).roundToInt()
        height = (h * scale).roundToInt()
    }

    class Shape internal constructor(shape: JsonObject, scale: Float, val left: Float, val top: Float, val right: Float, val bottom: Float) {
        val id = shape.getValue("id").jsonPrimitive.content
        val kind = shape.getValue("kind").jsonPrimitive.content
        private val label = shape.getValue("text").jsonPrimitive.content
        val text = label.take(4096)
        val frame = if (label.isBlank()) null else shape.textBoxGeometry(left, top, right, bottom, scale)
        val fontSize: Float
        val color = shape.text("color")?.removePrefix("#")?.toInt(16) ?: 0x1f3047

        init {
            val title = shape.text("placeholder") in listOf("title", "ctrTitle")
            val points = shape.points("fontSize") ?: if (title) 32f else 18f
            fontSize = (points * scale).coerceIn(4f, 240f)
        }

        fun overflows(widest: Float, height: Float, incomplete: Boolean): Boolean = frame != null &&
            (label.length != text.length || height > frame.height + 1f || widest > frame.width + 1f || incomplete)
    }

    class Marks internal constructor(val clipped: Int, val omitted: Int, overflow: List<String>) {
        val warnings = overflow.map { "possible_overflow:$it" }
    }

    /** Paint in document order. A missing or fully off-slide box has no invented placement. */
    fun draw(content: (Shape) -> Boolean, outline: (Shape, Boolean) -> Unit): Marks {
        val overflowIds = mutableListOf<String>()
        var omitted = 0
        var clipped = 0
        for (value in shapes) {
            val shape = value.jsonObject.visibleShape()
            if (shape == null) {
                omitted++
                continue
            }
            val frame = shape.frame
            val overflow = if (frame != null && (frame.width < 1f || frame.height < 1f)) true else content(shape)
            if (overflow) overflowIds += shape.id
            val marked = overflow || "out_of_bounds:${shape.id}" in warnings
            if (marked) clipped++
            outline(shape, marked)
        }
        return Marks(clipped, omitted, overflowIds)
    }

    private fun JsonObject.visibleShape(): Shape? {
        val x = points("x") ?: return null
        val y = points("y") ?: return null
        val w = points("width") ?: return null
        val h = points("height") ?: return null
        val left = x * scale
        val top = y * scale
        val right = (x + w) * scale
        val bottom = (y + h) * scale
        if (right - left < 1f || bottom - top < 1f ||
            !slideIntersects(left, top, right, bottom, width.toFloat(), height.toFloat())) return null
        return Shape(this, scale, left, top, right, bottom)
    }

    companion object {
        const val MAX_LINES = 128
        const val OUTLINE = 0x95acc1
        const val WARNING = 0xc13626
        const val OBJECT_FILL = 0xecf1f6
        const val OBJECT_LABEL = 0x3d576a
    }
}

private fun JsonObject.points(key: String) = (this[key] as? JsonPrimitive)?.floatOrNull?.takeIf { it.isFinite() }
private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.content

class TextBoxGeometry internal constructor(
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

fun slideIntersects(left: Float, top: Float, right: Float, bottom: Float, slideWidth: Float, slideHeight: Float): Boolean =
    left < slideWidth && right > 0f && top < slideHeight && bottom > 0f

fun JsonObject.textBoxGeometry(left: Float, top: Float, right: Float, bottom: Float, scale: Float): TextBoxGeometry {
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

fun alignOffsetX(align: String, innerWidth: Float, layoutWidth: Float): Float = when (align) {
    "center" -> (innerWidth - layoutWidth) / 2f
    "right" -> innerWidth - layoutWidth
    else -> 0f
}

fun alignOffsetY(verticalAlign: String, innerHeight: Float, layoutHeight: Float): Float = when (verticalAlign) {
    "middle" -> maxOf(0f, (innerHeight - layoutHeight) / 2f)
    "bottom" -> maxOf(0f, innerHeight - layoutHeight)
    else -> 0f
}
