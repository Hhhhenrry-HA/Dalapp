package com.henry.dalapp.env.office

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

internal fun samplePresentation(): ByteArray = pack(presentationParts())

internal fun pack(parts: Map<String, ByteArray>): ByteArray {
    val out = ByteArrayOutputStream()
    ZipOutputStream(out).use { zip ->
        for ((name, content) in parts) {
            zip.putNextEntry(ZipEntry(name))
            zip.write(content)
            zip.closeEntry()
        }
    }
    return out.toByteArray()
}

internal fun unpack(bytes: ByteArray): Map<String, ByteArray> = buildMap {
    ZipInputStream(bytes.inputStream()).use { input ->
        while (true) {
            val entry = input.nextEntry ?: break
            put(entry.name, input.readBytes())
        }
    }
}

internal fun rels(vararg entries: Triple<String, String, String>): String =
    """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">""" +
        entries.joinToString("") { (id, type, target) ->
            """<Relationship Id="$id" Type="$R/$type" Target="$target"/>"""
        } + "</Relationships>"

internal fun baseParts(main: String, format: String): MutableMap<String, ByteArray> {
    val mime = when (format) {
        "pptx" -> "presentationml.presentation"
        "docx" -> "wordprocessingml.document"
        "xlsx" -> "spreadsheetml.sheet"
        else -> error("bad fixture")
    }
    val types = """<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
        <Default Extension="xml" ContentType="application/xml"/>
        <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
        <Override PartName="/$main" ContentType="application/vnd.openxmlformats-officedocument.$mime.main+xml"/>
        </Types>"""
    return linkedMapOf("[Content_Types].xml" to types.toByteArray(), "_rels/.rels" to
        rels(Triple("rId1", "officeDocument", main)).toByteArray())
}

internal const val ACTIVE = "ppt/slides/slide7.xml"
internal const val SECOND = "ppt/slides/slide1.xml"
internal const val MAIN_RELS = "ppt/_rels/presentation.xml.rels"

internal fun presentationParts(): MutableMap<String, ByteArray> {
    val parts = baseParts("ppt/presentation.xml", "pptx")
    fun part(path: String, value: String) { parts[path] = value.trimIndent().toByteArray() }
    val common = "xmlns:p=\"$P\" xmlns:a=\"$A\" xmlns:r=\"$R\" xmlns:c=\"$C\""
    val tree = """<p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr><p:grpSpPr/>"""
    val title = """<p:nvSpPr><p:cNvPr id="2" name="Title"/><p:cNvSpPr/><p:nvPr><p:ph type="title"/></p:nvPr></p:nvSpPr>"""
    val box = """<a:xfrm><a:off x="127000" y="254000"/><a:ext cx="3810000" cy="762000"/></a:xfrm>"""
    val types = parts.getValue("[Content_Types].xml").decodeToString().replace("</Types>", """
        <Override PartName="/$ACTIVE" ContentType="application/vnd.openxmlformats-officedocument.presentationml.slide+xml"/>
        <Override PartName="/$SECOND" ContentType="application/vnd.openxmlformats-officedocument.presentationml.slide+xml"/>
        <Override PartName="/ppt/slideLayouts/layout.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.slideLayout+xml"/>
        <Override PartName="/ppt/slideMasters/master.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.slideMaster+xml"/>
        <Override PartName="/ppt/charts/chart1.xml" ContentType="application/vnd.openxmlformats-officedocument.drawingml.chart+xml"/>
        </Types>""")
    part("[Content_Types].xml", types)
    part("ppt/presentation.xml", """<p:presentation $common>
        <p:sldMasterIdLst><p:sldMasterId id="2147483648" r:id="M"/></p:sldMasterIdLst>
        <p:sldIdLst><p:sldId id="262" r:id="B"/><p:sldId id="256" r:id="A"/></p:sldIdLst>
        <p:sldSz cx="9144000" cy="6858000"/><p:notesSz cx="6858000" cy="9144000"/></p:presentation>""")
    part(MAIN_RELS, rels(Triple("A", "slide", "slides/slide1.xml"), Triple("M", "slideMaster", "slideMasters/master.xml"),
        Triple("B", "slide", "/$ACTIVE")))
    part(SECOND, """<p:sld $common><p:cSld><p:spTree>$tree<p:sp>$title<p:spPr>$box</p:spPr>
        <p:txBody><a:bodyPr/><a:p><a:r><a:t>季度销售报告</a:t></a:r></a:p></p:txBody></p:sp></p:spTree></p:cSld></p:sld>""")
    part(ACTIVE, """<p:sld $common><p:cSld><p:spTree>$tree
        <p:sp>$title<p:spPr/><p:txBody><a:bodyPr/><a:p>
        <a:r><a:rPr b="1" sz="2400"><a:solidFill><a:schemeClr val="accent1"/></a:solidFill><a:latin typeface="Aptos"/></a:rPr><a:t>季度</a:t></a:r>
        <a:r><a:rPr i="1"><a:ea typeface="微软雅黑"/></a:rPr><a:t>销售报告</a:t></a:r></a:p></p:txBody></p:sp>
        <p:graphicFrame><p:nvGraphicFramePr><p:cNvPr id="3" name="Sales"/><p:cNvGraphicFramePr/><p:nvPr/></p:nvGraphicFramePr>
        <p:xfrm><a:off x="127000" y="1270000"/><a:ext cx="5080000" cy="3810000"/></p:xfrm>
        <a:graphic><a:graphicData uri="$C"><c:chart r:id="chartRef"/></a:graphicData></a:graphic></p:graphicFrame>
        <p:sp><p:nvSpPr><p:cNvPr id="4" name="Body"/><p:cNvSpPr/><p:nvPr/></p:nvSpPr><p:spPr/>
        <p:txBody><a:bodyPr/><a:p><a:r><a:t>目标</a:t></a:r><a:br/><a:r><a:t>增长</a:t></a:r></a:p>
        <a:p><a:r><a:t>复盘</a:t></a:r></a:p></p:txBody></p:sp>
        </p:spTree></p:cSld></p:sld>""")
    val layout = Triple("L", "slideLayout", "../slideLayouts/layout.xml")
    part("ppt/slides/_rels/slide7.xml.rels", rels(layout, Triple("chartRef", "chart", "../charts/chart1.xml")))
    part("ppt/slides/_rels/slide1.xml.rels", rels(layout))
    part("ppt/slideLayouts/layout.xml", """<p:sldLayout $common><p:cSld><p:spTree>$tree<p:sp>$title<p:spPr/></p:sp></p:spTree></p:cSld></p:sldLayout>""")
    part("ppt/slideLayouts/_rels/layout.xml.rels", rels(Triple("M", "slideMaster", "../slideMasters/master.xml")))
    part("ppt/slideMasters/master.xml", """<p:sldMaster $common><p:cSld><p:spTree>$tree<p:sp>$title<p:spPr>$box</p:spPr></p:sp></p:spTree></p:cSld>
        <p:clrMap bg1="lt1" tx1="dk1" bg2="lt2" tx2="dk2" accent1="accent1" accent2="accent2" accent3="accent3" accent4="accent4" accent5="accent5" accent6="accent6" hlink="hlink" folHlink="folHlink"/>
        <p:sldLayoutIdLst><p:sldLayoutId id="2147483649" r:id="L"/></p:sldLayoutIdLst></p:sldMaster>""")
    part("ppt/slideMasters/_rels/master.xml.rels", rels(layout))
    part("ppt/charts/chart1.xml", """<c:chartSpace $common><c:chart><c:plotArea><c:pieChart><c:ser><c:idx val="0"/><c:order val="0"/>
        <c:val><c:numLit><c:ptCount val="1"/><c:pt idx="0"><c:v>123</c:v></c:pt></c:numLit></c:val></c:ser></c:pieChart></c:plotArea></c:chart></c:chartSpace>""")
    return parts
}
