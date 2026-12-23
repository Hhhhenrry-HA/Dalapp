package com.henry.dalapp.env.office

import org.w3c.dom.Element

private const val S = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
private val coordinate = Regex("[A-Z]{1,3}[1-9][0-9]{0,6}")
private val numeric = Regex("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?")
private val escape = Regex("_x[0-9A-Fa-f]{4}_")
private fun validNumber(text: String) = text.length in 1..64 && numeric.matches(text) && text.toDoubleOrNull()?.isFinite() == true

/** Office raw values only: no date/locale formatting, formula execution or external data access. */
internal class Workbook(private val archive: OfficeArchive, private val path: String) {
    private data class Shared(val text: String, val plain: Boolean)
    private val strings: List<Shared>

    init {
        val paths = archive.relations(path, "sharedStrings").values
        if (paths.size > 1) failOffice("ambiguous_relation")
        val entries = paths.singleOrNull()?.let { archive.xml(it).root(S, "sst").all(S, "si") }.orEmpty()
        strings = entries.map { it.stringValue() }
    }

    private fun Element.stringValue(): Shared {
        val direct = one(S, "t")
        val value = direct?.textContent ?: all(S, "r").joinToString("") { it.need(S, "t").textContent }
        return Shared(value, direct != null && elements().size == 1 && !escape.containsMatchIn(value))
    }

    fun scan(items: OfficeItems) {
        val root = archive.xml(path).root(S, "workbook")
        val targets = archive.relations(path, "worksheet")
        val parts = hashSetOf<String>()
        for ((index, sheet) in root.need(S, "sheets").all(S, "sheet").withIndex()) {
            val ws = targets[sheet.getAttributeNS(R, "id")] ?: failOffice("unsupported_sheet")
            if (!parts.add(ws)) failOffice("ambiguous_relation")
            val name = sheet.attr("name")
            if (name.length > 255) failOffice("invalid_document")
            val document = archive.xml(ws).root(S, "worksheet")
            val cells = document.need(S, "sheetData").all(S, "row").flatMap { it.all(S, "c") }
            // Array and data-table children can look like literal numbers without an f node.
            // Never replace those cached results even when the user targets the child directly.
            val complex = cells.any { it.one(S, "f")?.getAttribute("t") in listOf("array", "dataTable") }
            val protected = complex || document.one(S, "sheetProtection") != null
            if (complex) items.warn("array_or_data_table_read_only")
            val addresses = hashSetOf<String>()
            var dirty = false
            for (cell in cells) {
                val ref = cell.attr("r")
                if (!coordinate.matches(ref) || !addresses.add(ref)) failOffice("invalid_cell")
                val id = "${index + 1}:$ref"
                val formula = cell.one(S, "f")
                val raw = cell.one(S, "v")
                val value = raw?.textContent
                val inline = cell.one(S, "is")
                val writable = !protected && !cell.hasAttribute("cm") && !cell.hasAttribute("vm")
                if (formula != null) {
                    items.warn("formula_cache_may_be_stale")
                    items.visit(id, "formula", "=" + formula.textContent, false, name, ref)
                    continue
                }
                if (value == null && inline == null) continue
                when (cell.getAttribute("t")) {
                    "", "n" -> {
                        if (raw == null || value == null || inline != null) failOffice("invalid_cell")
                        val next = items.visit(id, "number", value, writable && validNumber(value), name, ref) ?: continue
                        if (!validNumber(next)) failOffice("invalid_number")
                        raw.textContent = next
                    }
                    "s", "inlineStr" -> {
                        val shared = if (cell.getAttribute("t") == "s") {
                            if (inline != null) failOffice("invalid_cell")
                            strings.getOrNull(value?.toIntOrNull() ?: -1) ?: failOffice("invalid_cell")
                        } else {
                            if (inline == null || value != null) failOffice("invalid_cell")
                            inline.stringValue()
                        }
                        val next = items.visit(id, "string", shared.text, writable && shared.plain, name, ref) ?: continue
                        if (next.length > 32767 || escape.containsMatchIn(next)) failOffice("invalid_cell_text")
                        if (inline != null) inline.need(S, "t").writeText(next) else {
                            // Detach this cell only. Other cells and their shared string indices stay intact.
                            val doc = cell.ownerDocument
                            val literal = doc.createElementNS(S, "is")
                            val text = doc.createElementNS(S, "t")
                            text.writeText(next)
                            literal.appendChild(text)
                            cell.replaceChild(literal, raw ?: failOffice("invalid_cell"))
                            cell.setAttribute("t", "inlineStr")
                        }
                    }
                    else -> {
                        items.visit(id, "other", value.orEmpty(), false, name, ref)
                        continue
                    }
                }
                dirty = true
            }
            if (dirty) items.save(ws, document)
        }
    }
}
