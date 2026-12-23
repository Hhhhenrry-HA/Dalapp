package com.henry.dalapp.env.office

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.w3c.dom.Element

private const val W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"

/** Logical pages, not print pagination. A scan visits parts in document order once, retaining
 * only the requested page and serialized changes. Verification repeats the same address checks. */
internal class OfficeItems(
    private val requested: Int? = null,
    edits: List<ItemEdit> = emptyList(),
    private val updates: ChangedParts? = null,
) {
    private val pending = edits.associateByTo(mutableMapOf()) { it.id }
    private val result = mutableListOf<JsonObject>()
    private val warnings = linkedSetOf<String>()
    private var remaining = 128 * 1024
    var count = 0
        private set

    fun scan(archive: OfficeArchive, main: MainPart): OfficeItems {
        when (main.format) {
            "docx" -> paragraphs(archive, main.path)
            "xlsx" -> Workbook(archive, main.path).scan(this)
            else -> failOffice("unsupported_document")
        }
        if (pending.isNotEmpty()) failOffice("missing_item")
        return this
    }

    fun inspect(format: String): JsonObject {
        val pages = maxOf(1, (count + OfficeDocuments.ITEMS_PER_PAGE - 1) / OfficeDocuments.ITEMS_PER_PAGE)
        if (requested == null || requested !in 1..pages) failOffice("invalid_page")
        return buildJsonObject {
            put("format", format)
            put("page", requested)
            put("pageCount", pages)
            put("items", JsonArray(result))
            put("warnings", JsonArray(warnings.map { JsonPrimitive(it) }))
        }
    }

    fun warn(code: String) { warnings.add(code) }
    fun save(path: String, root: Element) { updates?.add(path, root.ownerDocument) }

    /** Returns a replacement only while editing. Verification must find it at the same address. */
    fun visit(id: String, kind: String, text: String, editable: Boolean, sheet: String? = null, cell: String? = null): String? {
        val page = count++ / OfficeDocuments.ITEMS_PER_PAGE + 1
        val writable = editable && text.length <= 32768
        if (requested == page) {
            remaining -= text.length + (sheet?.length ?: 0)
            if (remaining < 0) failOffice("size_limit")
            result.add(buildJsonObject {
                put("id", id)
                put("kind", kind)
                put("text", text)
                put("editable", writable)
                if (sheet != null) put("sheet", sheet)
                if (cell != null) put("cell", cell)
            })
        }
        val edit = pending.remove(id) ?: return null
        if (edit.page != page) failOffice("invalid_page")
        if (!writable) failOffice("read_only_item")
        if (updates == null) {
            if (text != edit.replacement) failOffice("verification_failed")
            return null
        }
        if (edit.expected != text) failOffice("expected_mismatch")
        return edit.replacement
    }

    private fun paragraphs(archive: OfficeArchive, path: String) {
        val root = archive.xml(path).root(W, "document")
        val body = root.need(W, "body")
        val settings = archive.relations(path, "settings").values
        val protected = settings.any { name ->
            val config = archive.xml(name).root(W, "settings")
            config.one(W, "documentProtection")?.getAttributeNS(W, "enforcement") in listOf("1", "true", "on") ||
                config.one(W, "trackRevisions") != null
        }
        var dirty = false
        var fields = 0
        fun paragraph(p: Element) {
            val nodes = mutableListOf<Element>()
            var plain = fields == 0 && !protected
            val value = StringBuilder()
            fun read(element: Element) {
                for (child in element.elements()) when {
                    child.matches(W, "pPr") || child.matches(W, "rPr") -> Unit
                    child.matches(W, "r") || child.matches(W, "hyperlink") -> read(child)
                    child.matches(W, "t") -> { nodes.add(child); value.append(child.textContent) }
                    child.matches(W, "br") || child.matches(W, "cr") -> { plain = false; value.append('\n') }
                    child.matches(W, "tab") -> { plain = false; value.append('\t') }
                    child.matches(W, "fldChar") -> {
                        plain = false
                        when (child.getAttributeNS(W, "fldCharType")) {
                            "begin" -> fields++
                            "end" -> fields = maxOf(0, fields - 1)
                        }
                    }
                    child.matches(W, "proofErr") || child.matches(W, "bookmarkStart") || child.matches(W, "bookmarkEnd") -> Unit
                    else -> { plain = false; read(child) }
                }
            }
            read(p)
            val previous = value.toString()
            val next = visit((count + 1).toString(), "paragraph", previous, plain && nodes.isNotEmpty()) ?: return
            if ('\n' in next || '\t' in next) failOffice("line_structure")
            replaceRuns(nodes, previous, next)
            dirty = true
        }
        fun walk(parent: Element) {
            for (child in parent.elements()) when {
                child.matches(W, "p") -> paragraph(child)
                child.matches(W, "tbl") || child.matches(W, "tr") || child.matches(W, "tc") -> walk(child)
            }
        }
        walk(body)
        if (dirty) save(path, root)
    }
}
