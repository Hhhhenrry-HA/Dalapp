package com.henry.dalapp.agent

import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser
import org.jsoup.select.NodeFilter
import org.jsoup.select.NodeFilter.FilterResult
import java.io.ByteArrayInputStream

private const val MAX_HTML_DEPTH = 512
private val NON_CONTENT_TAGS = setOf("script", "style", "noscript", "template", "svg", "iframe")
private val CONTENT_SCOPES = setOf("main", "article", "section")
private val CONTENT_ROLES = setOf("main", "article", "region")
private val HEADINGS = setOf("h1", "h2", "h3", "h4", "h5", "h6")
private val PARAGRAPH_TAGS = setOf("p", "blockquote", "figure", "figcaption", "caption", "table")
private val AD_CONTAINERS = setOf("div", "aside", "ins")
private val AD_MARKER = Regex("(?:^|\\s)(?:ads?|ad[-_](?:banner|slot|container)|advertisement)(?:\\s|$)", RegexOption.IGNORE_CASE)

/** Parses the supplied snapshot only; no second entity decode or requests for linked resources. */
internal fun extractReadableTextFromHtml(html: String): String =
    extractReadableTextFromHtml(html.toByteArray(Charsets.UTF_8), Charsets.UTF_8.name())

internal fun extractReadableTextFromHtml(bytes: ByteArray, httpCharset: String?): String {
    val document = ByteArrayInputStream(bytes).use { input ->
        Jsoup.parse(input, httpCharset, "", Parser.htmlParser().setMaxDepth(MAX_HTML_DEPTH))
    }
    val body = document.body()
    // Do not pick a single largest article or assume <main> owns all the content. Forum
    // replies, side-by-side documents, and page headings can be siblings of that candidate.
    return renderPageBody(body, filterChrome = true).ifBlank { renderPageBody(body, filterChrome = false) }
}

private fun renderPageBody(body: Element, filterChrome: Boolean): String =
    PageBodyText(filterChrome).apply { traverse(body) }.result()

/** Jsoup's NodeFilter traversal is iterative; there is no recursive rendering for deep DOMs. */
private class PageBodyText(private val filterChrome: Boolean) : NodeFilter {
    private class ListNumbering(var next: Long?, val step: Long)
    private class TableRow(var cells: Int = 0)

    private val text = StringBuilder()
    private val lists = ArrayDeque<ListNumbering>()
    private val rows = ArrayDeque<TableRow>()
    private var contentDepth = 0
    private var preDepth = 0
    private var cellDepth = 0
    private var pendingLines = 0
    private var pendingSpace = false
    private var pendingMarker = ""

    fun result(): String = text.toString().trimEnd('\r', '\n')

    override fun head(node: Node, depth: Int): FilterResult {
        if (node is TextNode) {
            // getWholeText reads the already-decoded text node and retains code indentation.
            val value = node.getWholeText()
            if (preDepth > 0) append(value) else appendFlowing(value)
            return FilterResult.CONTINUE
        }
        if (node !is Element) return FilterResult.CONTINUE

        val tag = node.normalName()
        val role = node.attr("role").lowercase().trim()
        if (tag in NON_CONTENT_TAGS || node.hasAttr("hidden") ||
            node.attr("aria-hidden").equals("true", ignoreCase = true) ||
            (tag in AD_CONTAINERS && (AD_MARKER.containsMatchIn(node.id()) || AD_MARKER.containsMatchIn(node.className()))) ||
            (filterChrome && (tag == "nav" || role == "navigation" || role == "contentinfo" ||
                (tag == "footer" && contentDepth == 0)))
        ) return FilterResult.SKIP_ENTIRELY

        if (tag in CONTENT_SCOPES || role in CONTENT_ROLES) contentDepth++
        if (preDepth > 0) {
            if (tag == "pre") preDepth++
            if (tag == "br") append("\n")
            return FilterResult.CONTINUE
        }
        when (tag) {
            "pre" -> { newLine(2); preDepth++ }
            "ol" -> {
                newLine()
                val reversed = node.hasAttr("reversed")
                val start = node.attr("start").trim().toIntOrNull()?.toLong()
                    ?: if (reversed) node.children().count { it.normalName() == "li" }.toLong() else 1L
                lists.addLast(ListNumbering(start, if (reversed) -1L else 1L))
            }
            "ul", "menu" -> { newLine(); lists.addLast(ListNumbering(null, 0L)) }
            "li" -> {
                newLine()
                val list = lists.lastOrNull()
                val n = list?.next?.let { node.attr("value").trim().toIntOrNull()?.toLong() ?: it }
                if (list != null && n != null) list.next = n + list.step
                val indent = "  ".repeat((lists.size - 1).coerceIn(0, 6))
                pendingMarker = indent + if (n == null) "- " else "$n. "
            }
            "tr" -> { newLine(); rows.addLast(TableRow()) }
            "td", "th" -> {
                val row = rows.lastOrNull()
                if (row != null && row.cells++ > 0) {
                    pendingSpace = false
                    append(" | ")
                }
                cellDepth++
            }
            in HEADINGS -> { newLine(2); pendingMarker = "#".repeat(tag[1].digitToInt()) + " " }
            in PARAGRAPH_TAGS -> newLine(2)
            "br", "hr" -> newLine()
            else -> if (node.isBlock) newLine()
        }
        return FilterResult.CONTINUE
    }

    override fun tail(node: Node, depth: Int): FilterResult {
        if (node !is Element) return FilterResult.CONTINUE
        val tag = node.normalName()
        if (tag in CONTENT_SCOPES || node.attr("role").lowercase().trim() in CONTENT_ROLES) contentDepth--
        if (preDepth > 0) {
            if (tag == "pre" && --preDepth == 0) newLine(2)
            return FilterResult.CONTINUE
        }
        when (tag) {
            "ol", "ul", "menu" -> { lists.removeLast(); newLine() }
            "tr" -> { rows.removeLast(); newLine() }
            "td", "th" -> { cellDepth--; pendingSpace = false }
            "li" -> { pendingMarker = ""; newLine() }
            in HEADINGS -> { pendingMarker = ""; newLine(2) }
            in PARAGRAPH_TAGS -> newLine(2)
            else -> if (node.isBlock) newLine()
        }
        return FilterResult.CONTINUE
    }

    private fun newLine(lines: Int = 1) {
        if (cellDepth > 0) {
            pendingSpace = true
        } else {
            pendingLines = maxOf(pendingLines, lines)
            pendingSpace = false
        }
    }

    private fun flushSpacing() {
        if (text.isNotEmpty()) {
            if (pendingLines > 0) {
                var already = 0
                while (already < pendingLines && text.getOrNull(text.lastIndex - already) == '\n') already++
                repeat(pendingLines - already) { text.append('\n') }
            } else if (pendingSpace && !text.last().isWhitespace()) {
                text.append(' ')
            }
        }
        text.append(pendingMarker)
        pendingMarker = ""
        pendingLines = 0
        pendingSpace = false
    }

    private fun append(value: String) {
        if (value.isEmpty()) return
        flushSpacing()
        text.append(value)
    }

    private fun appendFlowing(value: String) {
        for (ch in value) {
            if (ch.isWhitespace()) {
                pendingSpace = true
            } else {
                flushSpacing()
                text.append(ch)
            }
        }
    }
}
