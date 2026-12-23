package com.henry.dalapp.env.office

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.add
import org.w3c.dom.Document
import org.w3c.dom.Element

internal class Presentation(private val archive: OfficeArchive, main: String) {
    val paths: List<String>
    val width: Long
    val height: Long
    private val templates = mutableMapOf<String, Template>()

    init {
        val root = archive.xml(main).root(P, "presentation")
        val size = root.need(P, "sldSz")
        width = size.dimension("cx")
        height = size.dimension("cy")
        if (width == 0L || height == 0L) failOffice("invalid_geometry")
        val targets = archive.relations(main, "slide")
        paths = root.need(P, "sldIdLst").all(P, "sldId").map { item ->
            targets[item.getAttributeNS(R, "id")] ?: failOffice("missing_slide")
        }
        if (paths.isEmpty() || paths.distinct().size != paths.size) failOffice("ambiguous_slide")
    }

    fun path(page: Int): String = paths.getOrNull(page - 1) ?: failOffice("invalid_page")

    fun slide(page: Int): Slide {
        val path = path(page)
        val doc = archive.xml(path)
        val tree = doc.root(P, "sld").need(P, "cSld").need(P, "spTree")
        val layout = archive.related(path, "slideLayout")?.let { template(it, true) }
        val shapes = tree.elements().mapNotNull { element ->
            val properties = element.nonVisual() ?: return@mapNotNull null
            val placeholder = properties.one(P, "nvPr")?.one(P, "ph")
            val inherited = if (placeholder == null || layout == null) null else layout.byIndex[placeholder.index()]
            SlideShape(element, properties.need(P, "cNvPr"), placeholder, inherited)
        }
        if (shapes.size > 512 || shapes.sumOf { it.text.length + it.name.length } > 128 * 1024) failOffice("size_limit")
        if (shapes.distinctBy { it.id }.size != shapes.size) failOffice("ambiguous_shape")
        return Slide(this, page, doc, shapes)
    }

    private fun chartParts(page: Int, ids: List<String>): Map<String, String> {
        if (ids.isEmpty()) return emptyMap()
        val targets = archive.relations(path(page), "chart")
        return ids.distinct().associateWith { targets[it] ?: failOffice("missing_chart") }
    }

    private val verifiedCharts = mutableSetOf<String>()

    fun verifyCharts(page: Int, document: Document) {
        // Include charts inside groups even though the layout sketch treats a group as one object.
        val charts = document.getElementsByTagNameNS(C, "chart")
        val ids = List(charts.length) { (charts.item(it) as Element).getAttributeNS(R, "id") }
        for (part in chartParts(page, ids).values) {
            if (!verifiedCharts.add(part)) continue
            val root = archive.xml(part).root(C, "chartSpace")
            root.need(C, "chart")
            val source = root.one(C, "externalData") ?: continue
            val workbook = archive.relations(part, "package")[source.getAttributeNS(R, "id")]
                ?: failOffice("missing_chart_data")
            if (!archive.hasContent(workbook)) failOffice("missing_chart_data")
        }
    }

    fun charts(page: Int, shapes: List<SlideShape>): Map<String, ChartPreview> =
        chartParts(page, shapes.mapNotNull { it.chartId }).entries.mapIndexed { index, (id, part) ->
            id to chartPreview(archive.xmlBytes(part), index < 8)
        }.toMap()

    // A slide placeholder inherits by idx from its layout. The layout inherits by type from
    // the master. Never borrow an arbitrary box in the presence of duplicate candidates.
    private fun template(path: String, layout: Boolean): Template {
        templates[path]?.let { return it }
        val master = if (layout) archive.related(path, "slideMaster")?.let { template(it, false) } else null
        val root = archive.xml(path).root(P, if (layout) "sldLayout" else "sldMaster")
        val tree = root.need(P, "cSld").need(P, "spTree")
        val placeholders = tree.elements().mapNotNull { element ->
            val ph = element.nonVisual()?.one(P, "nvPr")?.one(P, "ph") ?: return@mapNotNull null
            val role = ph.role()
            val fallback = master?.byRole?.get(role.masterRole())
            val box = element.bounds() ?: fallback?.box
            val textStyle = element.one(P, "txBody")?.textBoxStyle()?.merge(fallback?.textStyle) ?: fallback?.textStyle
            Placeholder(ph.index(), role, box, textStyle)
        }
        val result = Template(placeholders.groupBy { it.index }.mapValues { it.value.singleOrNull() },
            placeholders.groupBy { it.role }.mapValues { it.value.singleOrNull() })
        templates[path] = result
        return result
    }
}

private fun OfficeArchive.related(path: String, type: String): String? {
    val choices = relations(path, type).values
    if (choices.size > 1) failOffice("ambiguous_relation")
    return choices.singleOrNull()
}

private data class Template(val byIndex: Map<String, Placeholder?>, val byRole: Map<String, Placeholder?>)
internal data class TextInsets(val left: Long? = null, val top: Long? = null, val right: Long? = null, val bottom: Long? = null) {
    val any get() = left != null || top != null || right != null || bottom != null
    fun merge(fallback: TextInsets?) = if (fallback == null) this else TextInsets(
        left ?: fallback.left,
        top ?: fallback.top,
        right ?: fallback.right,
        bottom ?: fallback.bottom,
    )
}
internal data class TextBoxStyle(
    val align: String? = null,
    val verticalAlign: String? = null,
    val wrap: String? = null,
    val insets: TextInsets = TextInsets(),
) {
    fun merge(fallback: TextBoxStyle?) = if (fallback == null) this else TextBoxStyle(
        align ?: fallback.align,
        verticalAlign ?: fallback.verticalAlign,
        wrap ?: fallback.wrap,
        insets.merge(fallback.insets),
    )
}
internal data class Placeholder(val index: String, val role: String, val box: Box?, val textStyle: TextBoxStyle? = null)
private fun Element.index() = getAttribute("idx").ifEmpty { "0" }
internal fun Element.role() = getAttribute("type").ifEmpty { "obj" }
private fun String.masterRole() = when (this) {
    "ctrTitle" -> "title"
    "obj", "subTitle", "chart", "tbl", "pic", "dgm", "media", "clipArt" -> "body"
    else -> this
}

private fun Element.nonVisual(): Element? {
    if (namespaceURI != P) return null
    val tag = when (localName) {
        "sp" -> "nvSpPr"
        "pic" -> "nvPicPr"
        "graphicFrame" -> "nvGraphicFramePr"
        "grpSp" -> "nvGrpSpPr"
        "cxnSp" -> "nvCxnSpPr"
        else -> return null
    }
    return need(P, tag)
}

internal data class Box(val x: Long, val y: Long, val width: Long, val height: Long) {
    fun outside(deck: Presentation) = x < 0 || y < 0 || x + width > deck.width || y + height > deck.height
    fun intersects(other: Box) = x < other.x + other.width && other.x < x + width &&
        y < other.y + other.height && other.y < y + height
}

internal fun Element.transform(): Element? = when (localName) {
    "graphicFrame" -> one(P, "xfrm")
    "grpSp" -> one(P, "grpSpPr")?.one(A, "xfrm")
    else -> one(P, "spPr")?.one(A, "xfrm")
}

private fun Element.dimension(key: String, min: Long = 0L) =
    getAttribute(key).toLongOrNull()?.takeIf { it in min..27273042329600L } ?: failOffice("invalid_geometry")

internal fun Element.bounds(): Box? {
    val transform = transform() ?: return null
    val off = transform.one(A, "off") ?: return null
    val ext = transform.one(A, "ext") ?: return null
    return Box(off.dimension("x", -27273042329600L), off.dimension("y", -27273042329600L),
        ext.dimension("cx"), ext.dimension("cy"))
}

internal class Slide(
    private val deck: Presentation,
    private val page: Int,
    val document: Document,
    private val shapes: List<SlideShape>,
) {
    fun verifyChartLinks() {
        deck.verifyCharts(page, document)
    }

    fun inspect(): JsonObject = buildJsonObject {
        put("format", "pptx")
        put("page", page)
        put("pageCount", deck.paths.size)
        put("width", deck.width / EMU_PER_POINT)
        put("height", deck.height / EMU_PER_POINT)
        put("approximate", true)
        val charts = deck.charts(page, shapes)
        putJsonArray("shapes") { for (shape in shapes) add(shape.info(shape.chartId?.let { charts[it] })) }
        putJsonArray("warnings") { for (warning in warnings()) add(warning) }
    }

    // Box intersections are layout hints only. Unknown fonts, theme inheritance, group contents,
    // rotations, clipping, intentional layers and actual text fit require a full Office renderer.
    private fun warnings(): List<String> {
        val warnings = mutableListOf<String>()
        val known = mutableListOf<Pair<SlideShape, Box>>()
        for (shape in shapes) {
            val box = shape.box
            if (box == null) warnings.add("bounds_missing:${shape.id}") else {
                if (box.outside(deck)) warnings.add("out_of_bounds:${shape.id}")
                if (shape.rotated) warnings.add("rotated:${shape.id}")
                if (shape.kind in listOf("text", "image", "chart", "table")) {
                    for ((prior, rect) in known) {
                        if (warnings.size >= 64) break
                        if ((shape.kind == "text" || prior.kind == "text") && box.intersects(rect)) {
                            warnings.add("possible_overlap:${prior.id}:${shape.id}")
                        }
                    }
                    known.add(shape to box)
                }
            }
            if (warnings.size >= 64) return warnings.take(64) + "warnings_truncated"
        }
        return warnings
    }

    private fun target(edit: ShapeEdit): SlideShape = shapes.singleOrNull { it.id == edit.id }
        ?: failOffice("missing_shape")

    fun applyEdit(edit: ShapeEdit) = target(edit).applyEdit(edit)
    fun verify(edit: ShapeEdit) = target(edit).verify(edit)
}
