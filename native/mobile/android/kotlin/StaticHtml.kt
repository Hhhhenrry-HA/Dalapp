package com.henry.dalapp.mobile

import org.jsoup.nodes.Element
import org.jsoup.nodes.Entities
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser
import java.security.MessageDigest
import java.util.Base64

/** Rebuild a document, never edit the untrusted markup in place. The only strings
 * from the source emitted into the new document are escaped text and known tags. */
internal object StaticHtml {
    private const val INPUT_BYTES = 64 * 1024
    private const val OUTPUT_BYTES = 128 * 1024
    private const val NODES = 2048
    private const val DEPTH = 32
    private val layout = setOf("main", "article", "section", "header", "footer", "aside", "div", "p",
        "h1", "h2", "h3", "h4", "h5", "h6", "blockquote", "pre", "code", "strong", "b", "i", "em", "u",
        "s", "del", "ins", "small", "sub", "sup", "mark", "ul", "ol", "li", "dl", "dt", "dd", "figure",
        "figcaption", "table", "caption", "thead", "tbody", "tfoot", "tr", "td", "th")
    private val omit = setOf("script", "style", "template", "noscript", "iframe", "frame", "object", "embed",
        "audio", "video", "canvas", "svg", "math", "form", "button", "select", "textarea", "dialog", "title")
    private const val STYLE = """html{color-scheme:light dark}body{font:1rem/1.6 sans-serif;margin:16px;overflow-wrap:anywhere;-webkit-user-select:none}h1,h2,h3{line-height:1.3}blockquote{border-inline-start:.2rem solid #6789b0;margin:1em 0;padding-inline-start:1rem}pre{white-space:pre-wrap}pre,code{background:#879bb326;border-radius:4px}pre{padding:.75rem}table{border-collapse:collapse}td,th{border:1px solid #879bb388;padding:.4rem}th{background:#879bb326}ul,ol{padding-inline-start:1.5rem}"""
    private val head: String by lazy {
        val hash = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(STYLE.toByteArray()))
        """<!doctype html><html><head><meta charset="utf-8"><meta http-equiv="Content-Security-Policy" content="default-src 'none'; base-uri 'none'; form-action 'none'; style-src 'sha256-$hash'"><meta name="viewport" content="width=device-width,initial-scale=1"><meta name="format-detection" content="telephone=no"><style>$STYLE</style></head><body>"""
    }

    fun document(source: String): String? {
        if (source.length > INPUT_BYTES || source.toByteArray().size > INPUT_BYTES) return null
        val body = Parser.htmlParser().setMaxDepth(DEPTH + 8).parseInput(source, "").body()
        val result = StringBuilder(head)
        var count = 0
        var visible = false
        fun append(node: Node, depth: Int): Boolean {
            if (++count > NODES || depth > DEPTH) return false
            when (node) {
                is TextNode -> {
                    val text = node.wholeText
                    if (text.isNotBlank()) visible = true
                    result.append(Entities.escape(text))
                }
                is Element -> {
                    val tag = node.normalName()
                    if (node.tag().namespace() != Parser.NamespaceHtml || tag in omit || node.hasAttr("hidden")) return true
                    val wrap = tag in layout
                    if (wrap || tag == "br" || tag == "hr") result.append('<').append(tag).append('>')
                    for (child in node.childNodes()) if (!append(child, depth + 1)) return false
                    if (wrap) result.append("</").append(tag).append('>')
                }
            }
            return result.length <= OUTPUT_BYTES
        }
        if (!append(body, 0) || !visible) return null
        return result.append("</body></html>").toString().takeIf { it.toByteArray().size <= OUTPUT_BYTES }
    }
}
