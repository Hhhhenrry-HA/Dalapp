package com.henry.dalapp.env.office

import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXParseException
import org.xml.sax.helpers.DefaultHandler
import java.io.StringReader
import java.nio.ByteBuffer
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.parsers.SAXParserFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult

internal const val P = "http://schemas.openxmlformats.org/presentationml/2006/main"
internal const val A = "http://schemas.openxmlformats.org/drawingml/2006/main"
internal const val R = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
internal const val C = "http://schemas.openxmlformats.org/drawingml/2006/chart"
private const val REL = "http://schemas.openxmlformats.org/package/2006/relationships"
private const val TYPES = "http://schemas.openxmlformats.org/package/2006/content-types"

// Android does not uniformly support the JAXP disallow-doctype-decl feature. Both parsers
// receive *these same characters*, never the original encoding, a URI or a system identifier.
private val unsafeDeclaration = Regex("<!\\s*(?:DOCTYPE|ENTITY)", RegexOption.IGNORE_CASE)

internal fun safeXmlSource(bytes: ByteArray): String {
    val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF")
    if ('\u0000' in text || unsafeDeclaration.containsMatchIn(text)) failOffice("unsafe_xml")
    return text
}

private class XmlBudget : DefaultHandler() {
    private var depth = 0
    private var remaining = 60000
    override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes) {
        remaining -= 1 + attributes.length
        if (++depth > 96 || remaining < 0 || attributes.length > 256) failOffice("size_limit")
    }
    override fun endElement(uri: String?, localName: String?, qName: String?) { depth-- }
    override fun startPrefixMapping(prefix: String?, uri: String?) {
        if (--remaining < 0) failOffice("size_limit")
    }
    override fun processingInstruction(target: String?, data: String?) { failOffice("unsafe_xml") }
    override fun resolveEntity(publicId: String?, systemId: String?): InputSource = failOffice("unsafe_xml")
    override fun error(e: SAXParseException) { throw e }
    override fun fatalError(e: SAXParseException) { throw e }
}

internal fun parseXml(bytes: ByteArray): Document {
    val text = safeXmlSource(bytes)
    if (text.count { it == '<' } > 75000) failOffice("size_limit")
    val limits = XmlBudget()
    SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser()
        .parse(InputSource(StringReader(text)), limits)
    val builder = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
        isValidating = false
    }.newDocumentBuilder()
    builder.setEntityResolver(limits)
    builder.setErrorHandler(limits)
    return builder.parse(InputSource(StringReader(text)))
}

internal fun Document.encodeXml(): ByteArray {
    val out = LimitedBytes(MAX_XML_BYTES)
    val transform = TransformerFactory.newInstance().newTransformer()
    transform.setOutputProperty(OutputKeys.ENCODING, "UTF-8")
    transform.setOutputProperty(OutputKeys.INDENT, "no")
    transform.transform(DOMSource(this), StreamResult(out))
    return out.toByteArray()
}

internal fun Element.matches(ns: String, tag: String) = namespaceURI == ns && localName == tag

internal fun Element.elements(): List<Element> = buildList {
    var node: Node? = this@elements.firstChild
    while (node != null) {
        if (node is Element) add(node)
        node = node.nextSibling
    }
}

internal fun Element.all(ns: String, tag: String) = elements().filter { it.matches(ns, tag) }
internal fun Element.one(ns: String, tag: String): Element? {
    val matches = all(ns, tag)
    if (matches.size > 1) failOffice("ambiguous_element")
    return matches.firstOrNull()
}
internal fun Element.need(ns: String, tag: String): Element = one(ns, tag) ?: failOffice("invalid_document")
internal fun Element.attr(key: String) = getAttribute(key).takeIf { it.isNotEmpty() } ?: failOffice("invalid_document")
internal fun Document.root(ns: String, tag: String): Element =
    documentElement?.takeIf { it.matches(ns, tag) } ?: failOffice("unsupported_document")

/** Resolve internal OPC relationship targets against the source part, not against its .rels file. */
internal fun OfficeArchive.relations(source: String, type: String): Map<String, String> {
    val directory = source.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }
    val path = directory + "_rels/" + source.substringAfterLast('/') + ".rels"
    if (path !in this) return emptyMap()
    val result = linkedMapOf<String, String>()
    val ids = hashSetOf<String>()
    for (entry in xml(path).root(REL, "Relationships").all(REL, "Relationship")) {
        val id = entry.attr("Id")
        if (!ids.add(id)) failOffice("ambiguous_relation")
        if (entry.attr("Type") != "$R/$type") continue
        if (entry.getAttribute("TargetMode") !in listOf("", "Internal")) failOffice("unsafe_relation")
        val target = entry.attr("Target")
        if (target.length > 1024 || target.startsWith("//") || target.any { it.isISOControl() || it in "\\:?#" }) {
            failOffice("unsafe_relation")
        }
        val raw = if (target.startsWith('/')) target.drop(1) else directory + target
        val parts = ArrayList<String>()
        for (part in raw.split('/')) when (part) {
            "." -> Unit
            ".." -> if (parts.isEmpty()) failOffice("unsafe_relation") else parts.removeAt(parts.lastIndex)
            "" -> failOffice("unsafe_relation")
            else -> parts.add(part)
        }
        val name = parts.joinToString("/")
        if (!safePartName(name)) failOffice("unsafe_relation")
        if (name !in this) failOffice("missing_part")
        result[id] = name
    }
    return result
}

internal data class MainPart(val path: String, val format: String)

internal fun OfficeArchive.mainPart(): MainPart {
    val main = relations("", "officeDocument").values.singleOrNull() ?: failOffice("invalid_document")
    val types = xml("[Content_Types].xml").root(TYPES, "Types")
    val mime = types.all(TYPES, "Override").singleOrNull { it.getAttribute("PartName") == "/$main" }
        ?.getAttribute("ContentType")
    val format = when (mime) {
        "application/vnd.openxmlformats-officedocument.presentationml.presentation.main+xml" -> "pptx"
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml" -> "docx"
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml" -> "xlsx"
        else -> failOffice("unsupported_document")
    }
    return MainPart(main, format)
}
