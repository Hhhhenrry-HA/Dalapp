package com.henry.dalapp.env.office

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import org.junit.Assert.*
import org.junit.Test

class OfficeItemsTest {
    private val w = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
    private val s = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"

    @Test fun paragraphsIncludeTablesAndUseLogicalPageNumbersWithoutFlatteningRuns() {
        val path = "word/document.xml"
        val parts = baseParts(path, "docx")
        val intro = """<w:p><w:r><w:t>重复</w:t></w:r></w:p>""".repeat(20)
        parts[path] = """<w:document xmlns:w="$w"><w:body>$intro
            <w:tbl><w:tr><w:tc><w:p><w:r><w:rPr><w:b/></w:rPr><w:t>季度</w:t></w:r><w:r><w:t>报告</w:t></w:r></w:p></w:tc></w:tr></w:tbl>
            <w:p><w:r><w:fldChar w:fldCharType="begin"/></w:r></w:p>
            <w:p><w:r><w:t>1</w:t></w:r></w:p><w:p><w:r><w:fldChar w:fldCharType="end"/></w:r></w:p>
            </w:body></w:document>""".toByteArray()
        val bytes = pack(parts)
        val first = OfficeDocuments.inspect(bytes)
        assertEquals("docx", first.value("format"))
        assertEquals(OfficeDocuments.ITEMS_PER_PAGE, first.getValue("items").jsonArray.size)
        val second = OfficeDocuments.inspect(bytes, 2)
        assertEquals("季度报告", second.entry("21").value("text"))
        assertEquals("false", second.entry("23").value("editable"))
        rejected("read_only_item") { OfficeDocuments.edit(bytes, edits("""{"page":2,"id":"23","expected":"1","text":"2"}""")) }
        rejected("invalid_page") { OfficeDocuments.edit(bytes, edits("""{"page":1,"id":"21","expected":"季度报告","text":"新"}""")) }
        val saved = OfficeDocuments.edit(bytes, edits("""{"page":2,"id":"21","expected":"季度报告","text":"年度报告"}"""), "docx")
        assertEquals("年度报告", OfficeDocuments.inspect(saved, 2).entry("21").value("text"))
        assertEquals(first, OfficeDocuments.inspect(saved))
        val xml = parseXml(unpack(saved).getValue(path))
        assertEquals(1, xml.getElementsByTagNameNS(w, "b").length)
    }

    private fun workbook(array: Boolean = false): ByteArray {
        val file = "xl/workbook.xml"
        val parts = baseParts(file, "xlsx")
        parts[file] = """<workbook xmlns="$s" xmlns:r="$R"><sheets><sheet name="原始数据" sheetId="7" r:id="a"/>
            <sheet name="统计" sheetId="1" r:id="b"/></sheets></workbook>""".toByteArray()
        parts["xl/_rels/workbook.xml.rels"] = rels(Triple("b", "worksheet", "worksheets/sheet1.xml"),
            Triple("a", "worksheet", "worksheets/sheet7.xml"), Triple("s", "sharedStrings", "sharedStrings.xml")).toByteArray()
        parts["xl/sharedStrings.xml"] = """<sst xmlns="$s"><si><t>相同文本</t></si></sst>""".toByteArray()
        parts["xl/worksheets/sheet7.xml"] = """<worksheet xmlns="$s"><sheetData><row r="1">
            <c r="A1" t="s"><v>0</v></c><c r="B1" t="s"><v>0</v></c><c r="C1" s="3"><v>7.5</v></c>
            <c r="D1" t="inlineStr"><is><t>备忘录</t></is></c></row></sheetData></worksheet>""".toByteArray()
        val attributes = if (array) " t=\"array\" ref=\"A1:B1\"" else ""
        parts["xl/worksheets/sheet1.xml"] = """<worksheet xmlns="$s"><sheetData><row r="1">
            <c r="A1"><f$attributes>原始数据!C1*2</f><v>15</v></c><c r="B1"><v>5</v></c>
            </row></sheetData></worksheet>""".toByteArray()
        return pack(parts)
    }

    @Test fun chartWithCachedPointsStillNeedsItsReferencedWorkbookForDelivery() {
        val parts = presentationParts()
        val chart = "ppt/charts/chart1.xml"
        val data = "ppt/embeddings/sales.xlsx"
        parts[chart] = parts.getValue(chart).decodeToString().replace("</c:chartSpace>",
            """<c:externalData r:id="source"/></c:chartSpace>""").encodeToByteArray()
        rejected("missing_chart_data") { OfficeDocuments.verifyDelivery(pack(parts), "pptx") }
        parts["ppt/charts/_rels/chart1.xml.rels"] = rels(Triple("source", "package", "../embeddings/sales.xlsx")).encodeToByteArray()
        rejected("missing_part") { OfficeDocuments.verifyDelivery(pack(parts), "pptx") }
        parts[data] = byteArrayOf()
        rejected("missing_chart_data") { OfficeDocuments.verifyDelivery(pack(parts), "pptx") }
        parts[data] = workbook()
        val edited = OfficeDocuments.edit(pack(parts), edits("""{"page":1,"id":"2","expected":"季度销售报告","text":"销售"}"""))
        OfficeDocuments.verifyDelivery(edited, "pptx")
        assertArrayEquals(parts.getValue(data), unpack(edited).getValue(data))
    }

    @Test fun workbookEditsDetachSharedTextAndKeepNumbersAndFormulaPartsIntact() {
        val bytes = workbook()
        val before = OfficeDocuments.inspect(bytes)
        assertEquals("原始数据", before.entry("1:B1").value("sheet"))
        assertEquals("formula", before.entry("2:A1").value("kind"))
        assertTrue(JsonPrimitive("formula_cache_may_be_stale") in before.getValue("warnings").jsonArray)
        val output = OfficeDocuments.edit(bytes, edits(
            """{"page":1,"id":"1:A1","expected":"相同文本","text":"=NOT_A_FORMULA()"}""",
            """{"page":1,"id":"1:C1","expected":"7.5","text":"12.25"}""",
            """{"page":1,"id":"1:D1","expected":"备忘录","text":"本周"}""",
        ), "xlsx")
        val after = OfficeDocuments.inspect(output)
        assertEquals("=NOT_A_FORMULA()", after.entry("1:A1").value("text"))
        assertEquals("string", after.entry("1:A1").value("kind"))
        assertEquals(before.entry("1:B1"), after.entry("1:B1"))
        assertEquals("12.25", after.entry("1:C1").value("text"))
        assertEquals("number", after.entry("1:C1").value("kind"))
        assertEquals("本周", after.entry("1:D1").value("text"))
        val saved = unpack(output)
        for ((name, content) in unpack(bytes)) if (name != "xl/worksheets/sheet7.xml") assertArrayEquals(content, saved.getValue(name))
        val doc = parseXml(saved.getValue("xl/worksheets/sheet7.xml"))
        val cells = doc.root(s, "worksheet").need(s, "sheetData").need(s, "row").all(s, "c")
        assertEquals("inlineStr", cells.first().attr("t"))
        assertEquals("3", cells[2].attr("s"))
        rejected("invalid_number") { OfficeDocuments.edit(bytes, edits("""{"page":1,"id":"1:C1","expected":"7.5","text":"NaN"}""")) }
        rejected("read_only_item") { OfficeDocuments.edit(bytes, edits("""{"page":1,"id":"2:A1","expected":"=原始数据!C1*2","text":"0"}""")) }
        rejected("read_only_item") { OfficeDocuments.edit(workbook(true), edits("""{"page":1,"id":"2:B1","expected":"5","text":"9"}""")) }
    }
}
