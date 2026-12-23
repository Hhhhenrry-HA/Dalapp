package com.henry.dalapp.env.office

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.w3c.dom.Element
import java.util.Locale

/** A shape is scoped by its slide and non-visual id. Never address text by search or by z-order. */
internal class SlideShape(
    private val shape: Element,
    properties: Element,
    placeholder: Element?,
    private val inherited: Placeholder?,
) {
    val id = properties.attr("id").let { value ->
        value.toLongOrNull()?.takeIf { it in 0..4294967295L }?.toString() ?: failOffice("invalid_shape")
    }
    val name: String = properties.getAttribute("name")
    private val role = placeholder?.getAttribute("type")?.ifEmpty { inherited?.role ?: "obj" }
    private val body = if (shape.localName == "sp") shape.one(P, "txBody") else null
    private val paragraphs = body?.all(A, "p")?.map { it to it.linesOfText() }.orEmpty()
    private val lines = paragraphs.flatMap { it.second }
    val text = lines.joinToString("\n") { it.value }
    private val textStyle = body?.bodyBoxStyle()?.merge(inherited?.textStyle) ?: inherited?.textStyle
    private val align = resolveAlignment()
    val box = shape.bounds() ?: inherited?.box
    val rotated = shape.transform()?.getAttribute("rot")?.toLongOrNull()?.let { it != 0L } == true
    private val data = if (shape.localName == "graphicFrame") shape.one(A, "graphic")?.one(A, "graphicData") else null
    val chartId = data?.one(C, "chart")?.getAttributeNS(R, "id")
    val kind = when (shape.localName) {
        "sp" -> if (lines.isEmpty()) "shape" else "text"
        "pic" -> "image"
        "grpSp" -> "group"
        "cxnSp" -> "shape"
        "graphicFrame" -> when {
            chartId != null -> "chart"
            data?.one(A, "tbl") != null -> "table"
            else -> "other"
        }
        else -> "other"
    }
    private val editable = kind == "text" && text.length <= 32768 && lines.all { it.plain } &&
        role !in listOf("sldNum", "dt", "ftr", "hdr")

    fun info(chart: ChartPreview?): JsonObject = buildJsonObject {
        put("id", id)
        if (chart != null) {
            put("chartSha256", chart.digest)
            if (chart.series != null) put("chartSeries", chart.series)
        }
        put("kind", kind)
        put("name", name)
        put("text", text)
        put("editable", editable)
        if (role != null) put("placeholder", role)
        box?.let {
            put("x", it.x / EMU_PER_POINT)
            put("y", it.y / EMU_PER_POINT)
            put("width", it.width / EMU_PER_POINT)
            put("height", it.height / EMU_PER_POINT)
        }
        val first = lines.asSequence().flatMap { it.runs.asSequence() }.firstOrNull()
        first?.one(A, "rPr")?.let { style ->
            style.fontSize()?.let { put("fontSize", it / 100.0) }
            style.color()?.let { put("color", "#$it") }
        }
        if (text.isNotEmpty()) {
            align?.let { put("align", it) }
            textStyle?.verticalAlign?.let { put("verticalAlign", it) }
            if (textStyle?.wrap == "none") put("wrap", "none")
            textStyle?.insets?.takeIf { it.any }?.let { insets ->
                putJsonObject("insets") {
                    insets.left?.let { put("left", it / EMU_PER_POINT) }
                    insets.top?.let { put("top", it / EMU_PER_POINT) }
                    insets.right?.let { put("right", it / EMU_PER_POINT) }
                    insets.bottom?.let { put("bottom", it / EMU_PER_POINT) }
                }
            }
        }
    }

    private fun resolveAlignment(): String? {
        if (paragraphs.isEmpty()) return null
        val lstStyle = body?.one(A, "lstStyle")
        val target = paragraphs.filter { (_, items) -> items.any { it.value.isNotEmpty() } }.ifEmpty { paragraphs }
        val resolved = target.map { (paragraph, _) ->
            val props = paragraph.one(A, "pPr")
            val level = props?.getAttribute("lvl")?.toIntOrNull()?.takeIf { it in 0..8 } ?: 0
            props?.getAttribute("algn")?.alignment()
                ?: lstStyle?.one(A, "lvl${level + 1}pPr")?.getAttribute("algn")?.alignment()
                ?: inherited?.textStyle?.align
        }
        val single = resolved.distinct().singleOrNull()
        return single
    }

    fun applyEdit(edit: ShapeEdit) {
        if (!editable) failOffice("read_only_shape")
        if (text != edit.expected) failOffice("expected_mismatch")
        val replacement = edit.text?.split('\n')
        for ((i, line) in lines.withIndex()) {
            val runs = if (replacement != null) line.replace(replacement[i]) else line.runs
            if (edit.size != null || edit.color != null) for (run in runs) {
                val style = run.one(A, "rPr") ?: run.addDrawing("rPr", run.firstChild)
                if (edit.size != null) style.setAttribute("sz", edit.size.toString())
                if (edit.color != null) style.setTextFill(edit.color)
            }
        }
        if (edit.moves) setBounds(edit)
    }

    private fun setBounds(edit: ShapeEdit) {
        val props = shape.need(P, "spPr")
        val transform = props.one(A, "xfrm") ?: props.addDrawing("xfrm", props.firstChild)
        val off = transform.one(A, "off") ?: transform.addDrawing("off", transform.firstChild)
        val ext = transform.one(A, "ext") ?: transform.addDrawing("ext", off.nextSibling)
        fun set(element: Element, key: String, value: Long?, fallback: Long?) {
            if (value == null && element.hasAttribute(key)) return
            element.setAttribute(key, (value ?: fallback ?: failOffice("missing_geometry")).toString())
        }
        set(off, "x", edit.x, box?.x)
        set(off, "y", edit.y, box?.y)
        set(ext, "cx", edit.width, box?.width)
        set(ext, "cy", edit.height, box?.height)
    }

    fun verify(edit: ShapeEdit) {
        if (text != (edit.text ?: edit.expected) || !editable) failOffice("verification_failed")
        if (edit.size != null || edit.color != null) {
            val runs = lines.flatMap { it.runs }
            if (runs.isEmpty()) failOffice("empty_text_style")
            for (run in runs) {
                val style = run.one(A, "rPr") ?: failOffice("verification_failed")
                if (edit.size != null && edit.size != style.fontSize()) failOffice("verification_failed")
                if (edit.color != null && edit.color != style.color()) failOffice("verification_failed")
            }
        }
        if ((edit.x != null && edit.x != box?.x) || (edit.y != null && edit.y != box?.y) ||
            (edit.width != null && edit.width != box?.width) || (edit.height != null && edit.height != box?.height)) {
            failOffice("verification_failed")
        }
    }
}

private fun Element.addDrawing(tag: String, before: org.w3c.dom.Node? = null): Element {
    val child = ownerDocument.createElementNS(A, "a:$tag")
    insertBefore(child, before)
    return child
}

internal fun Element.textBoxStyle(): TextBoxStyle {
    val base = bodyBoxStyle()
    val align = one(A, "lstStyle")?.one(A, "lvl1pPr")?.getAttribute("algn")?.alignment()
        ?: all(A, "p").singleOrNull()?.one(A, "pPr")?.getAttribute("algn")?.alignment()
    return base.copy(align = align)
}

private fun Element.bodyBoxStyle(): TextBoxStyle {
    val props = one(A, "bodyPr") ?: return TextBoxStyle()
    val verticalAlign = when (props.getAttribute("anchor")) {
        "t" -> "top"
        "ctr" -> "middle"
        "b" -> "bottom"
        else -> null
    }
    val wrap = when (props.getAttribute("wrap")) {
        "none" -> "none"
        "square" -> "square"
        else -> null
    }
    return TextBoxStyle(
        verticalAlign = verticalAlign,
        wrap = wrap,
        insets = TextInsets(props.inset("lIns"), props.inset("tIns"), props.inset("rIns"), props.inset("bIns")),
    )
}

private fun Element.inset(key: String): Long? =
    getAttribute(key).takeIf { it.isNotEmpty() }?.toLongOrNull()?.takeIf { it in 0L..27273042329600L }

private fun String.alignment(): String? = when (this) {
    "l" -> "left"
    "ctr" -> "center"
    "r" -> "right"
    "just", "justLow", "dist", "thaiDist" -> "justify"
    else -> null
}

private fun Element.fontSize() = getAttribute("sz").toIntOrNull()?.takeIf { it in 100..400000 }
private val rgb = Regex("[a-fA-F0-9]{6}")
private fun Element.color() = one(A, "solidFill")?.one(A, "srgbClr")?.getAttribute("val")
    ?.takeIf { rgb.matches(it) }?.uppercase(Locale.ROOT)

private val fills = setOf("noFill", "solidFill", "gradFill", "blipFill", "pattFill", "grpFill")
private fun Element.setTextFill(color: String) {
    for (child in elements()) if (child.namespaceURI == A && child.localName in fills) removeChild(child)
    // CT_TextCharacterProperties: line, then fill, then effects, underline, fonts and links.
    val before = elements().firstOrNull { !it.matches(A, "ln") }
    addDrawing("solidFill", before).addDrawing("srgbClr").setAttribute("val", color)
}

private fun Element.linesOfText(): List<TextLine> {
    val lines = mutableListOf<TextLine>()
    var plain = true
    var runs = mutableListOf<Element>()
    fun addLine(end: Element?) {
        lines.add(TextLine(this, end, runs, plain))
        runs = mutableListOf()
    }
    for (child in elements()) when {
        child.matches(A, "r") -> {
            val node = child.need(A, "t")
            if (node.elements().isNotEmpty() || node.textContent.any { it == '\r' || it == '\n' }) plain = false
            runs.add(child)
        }
        child.matches(A, "fld") -> { plain = false; runs.add(child) }
        child.matches(A, "br") -> addLine(child)
        child.matches(A, "pPr") || child.matches(A, "endParaRPr") -> Unit
        else -> plain = false
    }
    addLine(one(A, "endParaRPr"))
    return lines
}

private class TextLine(val paragraph: Element, val before: Element?, val runs: List<Element>, val plain: Boolean) {
    val value = runs.joinToString("") { it.one(A, "t")?.textContent.orEmpty() }

    /** Preserve all runs. The unchanged prefix and suffix retain their own styles, including
     * hyperlinks. Distribute the replacement across affected runs without splitting UTF-16 pairs. */
    fun replace(next: String): List<Element> {
        if (value == next) return runs
        if (runs.isEmpty()) {
            val added = paragraph.addDrawing("r", before)
            added.addDrawing("t").writeText(next)
            return listOf(added)
        }
        replaceRuns(runs.map { it.need(A, "t") }, value, next)
        return runs
    }
}

internal fun replaceRuns(nodes: List<Element>, value: String, next: String) {
    if (value == next) return
    val start = value.commonPrefixWith(next).length
    val suffix = value.substring(start).commonSuffixWith(next.substring(start)).length
    val end = value.length - suffix
    val replacementEnd = next.length - suffix
    var oldAt = 0
    var newAt = 0
    for ((index, node) in nodes.withIndex()) {
        oldAt += node.textContent.length
        var cut = when {
            index == nodes.lastIndex -> next.length
            oldAt <= start -> oldAt
            oldAt >= end -> next.length - (value.length - oldAt)
            else -> minOf(oldAt, replacementEnd)
        }
        if (cut in 1 until next.length && next[cut].isLowSurrogate()) cut++
        cut = maxOf(cut, newAt)
        val part = next.substring(newAt, cut)
        if (part != node.textContent) node.writeText(part)
        newAt = cut
    }
}

internal fun Element.writeText(text: String) {
    textContent = text
    if (text.firstOrNull()?.isWhitespace() == true || text.lastOrNull()?.isWhitespace() == true) {
        setAttributeNS("http://www.w3.org/XML/1998/namespace", "xml:space", "preserve")
    }
}
