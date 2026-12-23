package com.henry.dalapp.env.office

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

internal fun edits(vararg values: String) = JsonArray(values.map { Json.parseToJsonElement(it) })
internal fun JsonObject.value(name: String): String = getValue(name).jsonPrimitive.content
internal fun JsonObject.entry(id: String): JsonObject = (this["items"] ?: getValue("shapes")).jsonArray
    .single { it.jsonObject.value("id") == id }.jsonObject
internal fun rejected(code: String, action: () -> Unit) {
    try {
        action()
        fail("Expected a rejected operation")
    } catch (e: OfficeDocumentException) {
        assertEquals(code, e.code)
    }
}

class OfficeDocumentsTest {
    @Test fun realSlideOrderAndInheritedGeometryAreUsedAndOnlyTargetPartChanges() {
        val parts = presentationParts()
        parts["ppt/media/picture.png"] = byteArrayOf(0, -1, 0, 30, 64)
        val bytes = pack(parts)
        val original = bytes.copyOf()
        val first = OfficeDocuments.inspect(bytes)
        assertEquals("pptx", first.value("format"))
        assertEquals("2", first.value("pageCount"))
        assertEquals("true", first.value("approximate"))
        assertEquals(720.0, first.value("width").toDouble(), 0.0001)
        assertEquals(10.0, first.entry("2").value("x").toDouble(), 0.0001)
        assertEquals("chart", first.entry("3").value("kind"))
        assertEquals(64, first.entry("3").value("chartSha256").length)
        val series = first.entry("3").getValue("chartSeries").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive("123"), series.getValue("values").jsonArray.single())
        assertEquals("false", first.entry("3").value("editable"))
        assertEquals("目标\n增长\n复盘", first.entry("4").value("text"))
        val saved = OfficeDocuments.edit(bytes, edits(
            """{"page":1,"id":"2","expected":"季度销售报告","text":"📈销售报告","fontSize":25.5,"color":"#10bBff","x":50,"y":110,"width":200}""",
            """{"page":1,"id":"4","expected":"目标\n增长\n复盘","text":" A & B\n<收入>\n总结 ","x":10,"y":500,"width":710,"height":45}""",
        ), "pptx")
        assertArrayEquals(original, bytes)
        val after = OfficeDocuments.inspect(saved, 1)
        val changedTitle = after.entry("2")
        assertEquals("📈销售报告", changedTitle.value("text"))
        assertEquals("#10BBFF", changedTitle.value("color"))
        assertEquals(25.5, changedTitle.value("fontSize").toDouble(), 0.0001)
        assertEquals(60.0, changedTitle.value("height").toDouble(), 0.0001)
        assertEquals(200.0, changedTitle.value("width").toDouble(), 0.0001)
        assertEquals(" A & B\n<收入>\n总结 ", after.entry("4").value("text"))
        assertEquals(first.entry("3"), after.entry("3"))
        val warnings = after.getValue("warnings").jsonArray
        assertTrue(JsonPrimitive("possible_overlap:2:3") in warnings)
        assertTrue(JsonPrimitive("out_of_bounds:4") in warnings)
        val updated = unpack(saved)
        assertEquals(parts.keys, updated.keys)
        for ((name, data) in parts) if (name != ACTIVE) assertArrayEquals(name, data, updated.getValue(name))
        val slide = parseXml(updated.getValue(ACTIVE))
        val title = slide.root(P, "sld").need(P, "cSld").need(P, "spTree").all(P, "sp").first()
        val runs = title.need(P, "txBody").need(A, "p").all(A, "r")
        assertEquals("Aptos", runs.first().need(A, "rPr").need(A, "latin").attr("typeface"))
        assertEquals("微软雅黑", runs.last().need(A, "rPr").need(A, "ea").attr("typeface"))
        assertEquals("销售报告", runs.last().need(A, "t").textContent)
        assertEquals("季度销售报告", OfficeDocuments.inspect(saved, 2).entry("2").value("text"))
        val twice = OfficeDocuments.edit(saved, edits("""{"page":1,"id":"2","expected":"📈销售报告","color":"#0000ff"}"""))
        assertEquals("#0000FF", OfficeDocuments.inspect(twice).entry("2").value("color"))
    }

    @Test fun changesAreAtomicAndStaleOrAmbiguousTargetsCannotFallBackToMatchingText() {
        val bytes = samplePresentation()
        val valid = """{"page":1,"id":"2","expected":"季度销售报告","text":"摘要"}"""
        rejected("duplicate_target") { OfficeDocuments.edit(bytes, edits(valid, valid)) }
        rejected("format_mismatch") { OfficeDocuments.edit(bytes, edits(valid), "xlsx") }
        rejected("invalid_page") { OfficeDocuments.inspect(bytes, 3) }
        rejected("expected_mismatch") {
            OfficeDocuments.edit(bytes, edits(valid, """{"page":2,"id":"2","expected":"过期文本","fontSize":21}"""))
        }
        assertEquals("季度销售报告", OfficeDocuments.inspect(bytes).entry("2").value("text"))
        rejected("line_structure") { OfficeDocuments.edit(bytes, edits(valid.replace("摘要", "摘要\\n第二行"))) }
        rejected("read_only_shape") { OfficeDocuments.edit(bytes, edits("""{"page":1,"id":"3","expected":"","text":"x"}""")) }
        rejected("missing_geometry") { OfficeDocuments.edit(bytes, edits("""{"page":1,"id":"4","expected":"目标\n增长\n复盘","x":1}""")) }
        for (fields in listOf("\"width\":0", "\"y\":\"1\"", "\"color\":\"blue\"", "\"bogus\":0", "\"text\":\"\\u0000\"")) {
            rejected("invalid_changes") { OfficeDocuments.edit(bytes, edits("""{"page":1,"id":"2","expected":"季度销售报告",$fields}""")) }
        }
        val ambiguous = presentationParts()
        ambiguous[ACTIVE] = ambiguous.getValue(ACTIVE).decodeToString().replace("id=\"4\"", "id=\"2\"").toByteArray()
        rejected("ambiguous_shape") { OfficeDocuments.edit(pack(ambiguous), edits(valid)) }
    }

    @Test fun trustsNeitherLocalNorCentralHeadersAndNeverFollowsUnsafeReferences() {
        val parts = presentationParts()
        val bytes = pack(parts)
        rejected("invalid_zip") { OfficeDocuments.inspect(bytes.copyOf(bytes.size - 1)) }
        val conflict = bytes.copyOf().apply { this[30] = 'x'.code.toByte() }
        rejected("invalid_zip") { OfficeDocuments.inspect(conflict) }
        for (path in listOf("../outside", "dir\\bad", "ppt/%2E%2e/file", "PPT/SLIDES/slide7.xml", "/bad")) {
            rejected("unsafe_part") { OfficeDocuments.inspect(pack(parts + (path to byteArrayOf(0)))) }
        }
        val rel = parts.getValue(MAIN_RELS).decodeToString()
        for (target in listOf("../../$ACTIVE", "https://example.invalid/a.xml", "file:///a.xml", "//$ACTIVE")) {
            val links = rel.replace("/$ACTIVE", target).toByteArray()
            rejected("unsafe_relation") { OfficeDocuments.inspect(pack(parts + (MAIN_RELS to links))) }
        }
        val dtd = """<!DOCTYPE x [<!ENTITY ext SYSTEM "file:///do-not-open">]><x>&ext;</x>""".toByteArray()
        rejected("unsafe_xml") { OfficeDocuments.inspect(pack(parts + (SECOND to dtd))) }
        val deep = ("<x>".repeat(100) + "</x>".repeat(100)).toByteArray()
        rejected("size_limit") { OfficeDocuments.inspect(pack(parts + (ACTIVE to deep))) }
        rejected("size_limit") { OfficeDocuments.inspect(pack(parts + ("ppt/media/large" to ByteArray(512 * 1024)))) }
    }

    @Test fun slideTextBoxExposesExplicitAlignmentWrapAndInheritedInsetsWithoutFabricatingMixedAlignment() {
        val parts = presentationParts()
        val layout = parts.getValue("ppt/slideLayouts/layout.xml").decodeToString().replace(
            "<p:spPr/></p:sp>",
            """<p:spPr/><p:txBody><a:bodyPr anchor="ctr" lIns="0" tIns="63500"/><a:lstStyle><a:lvl1pPr algn="ctr"/></a:lstStyle></p:txBody></p:sp>""",
        )
        parts["ppt/slideLayouts/layout.xml"] = layout.toByteArray()
        val slide = parts.getValue(ACTIVE).decodeToString()
            .replaceFirst("<a:bodyPr/>", """<a:bodyPr rIns="127000" wrap="none"/>""")
            .replace("<a:p><a:r><a:t>目标</a:t>", """<a:p><a:pPr algn="r"/><a:r><a:t>目标</a:t>""")
            .replace("<a:p><a:r><a:t>复盘</a:t>", """<a:p><a:pPr algn="l"/><a:r><a:t>复盘</a:t>""")
        parts[ACTIVE] = slide.toByteArray()
        val page = OfficeDocuments.inspect(pack(parts), 1)
        val title = page.entry("2")
        assertEquals("center", title.value("align"))
        assertEquals("middle", title.value("verticalAlign"))
        assertEquals("none", title.value("wrap"))
        val insets = title.getValue("insets").jsonObject
        assertEquals(0.0, insets.value("left").toDouble(), 0.0001)
        assertEquals(5.0, insets.value("top").toDouble(), 0.0001)
        assertEquals(10.0, insets.value("right").toDouble(), 0.0001)
        assertNull(insets["bottom"])
        val body = page.entry("4")
        assertNull(body["align"])
        assertNull(body["verticalAlign"])
        assertNull(body["wrap"])
        assertNull(body["insets"])
    }
}
