package com.henry.dalapp.ui.markdown

/** 轻量 Markdown 块级模型：只覆盖聊天回复中常见的语法。 */
sealed interface MdBlock {
    data class Heading(val level: Int, val text: String) : MdBlock
    data class Paragraph(val text: String) : MdBlock
    data class CodeBlock(val language: String, val code: String) : MdBlock
    data class Quote(val blocks: List<MdBlock>) : MdBlock
    data class ListBlock(val ordered: Boolean, val start: Int, val items: List<ListItem>) : MdBlock
    data class Table(val header: List<String>, val rows: List<List<String>>) : MdBlock
    data object Rule : MdBlock
}

data class ListItem(val text: String, val checked: Boolean? = null, val children: List<MdBlock> = emptyList())

/** 行内片段：样式可叠加。 */
data class MdSpan(
    val text: String,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val strike: Boolean = false,
    val code: Boolean = false,
    val url: String? = null,
)

object MarkdownParser {

    private val HEADING = Regex("""^(#{1,6})\s+(.*?)\s*#*\s*$""")
    private val FENCE = Regex("""^(\s{0,3})(`{3,}|~{3,})\s*([^`\s]*).*$""")
    private val RULE = Regex("""^\s{0,3}([-*_])(\s*\1){2,}\s*$""")
    private val BULLET = Regex("""^(\s*)([-*+])\s+(.*)$""")
    private val ORDERED = Regex("""^(\s*)(\d{1,9})[.)]\s+(.*)$""")
    private val TASK = Regex("""^\[([ xX])]\s+(.*)$""")
    private val TABLE_SEP = Regex("""^\s*\|?\s*:?-{2,}:?\s*(\|\s*:?-{2,}:?\s*)*\|?\s*$""")

    fun parse(markdown: String): List<MdBlock> = parseLines(markdown.replace("\r\n", "\n").split('\n'))

    private fun parseLines(lines: List<String>): List<MdBlock> {
        val blocks = mutableListOf<MdBlock>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (line.isBlank()) {
                i++
                continue
            }

            FENCE.matchEntire(line)?.let { m ->
                val fence = m.groupValues[2]
                val lang = m.groupValues[3]
                val body = mutableListOf<String>()
                i++
                // 未闭合的代码块（流式输出中常见）一直延续到末尾
                while (i < lines.size && !lines[i].trimStart().startsWith(fence)) {
                    body.add(lines[i])
                    i++
                }
                i++
                blocks.add(MdBlock.CodeBlock(lang, body.joinToString("\n")))
                return@let
            }?.let { continue }

            HEADING.matchEntire(line)?.let { m ->
                blocks.add(MdBlock.Heading(m.groupValues[1].length, m.groupValues[2]))
                i++
            }?.let { continue }

            if (RULE.matches(line)) {
                blocks.add(MdBlock.Rule)
                i++
                continue
            }

            if (line.trimStart().startsWith(">")) {
                val inner = mutableListOf<String>()
                while (i < lines.size && lines[i].trimStart().startsWith(">")) {
                    inner.add(lines[i].trimStart().removePrefix(">").removePrefix(" "))
                    i++
                }
                blocks.add(MdBlock.Quote(parseLines(inner)))
                continue
            }

            if (line.contains('|') && i + 1 < lines.size && TABLE_SEP.matches(lines[i + 1])) {
                val header = splitRow(line)
                val rows = mutableListOf<List<String>>()
                i += 2
                while (i < lines.size && lines[i].contains('|') && lines[i].isNotBlank()) {
                    val cells = splitRow(lines[i])
                    rows.add(List(header.size) { idx -> cells.getOrElse(idx) { "" } })
                    i++
                }
                blocks.add(MdBlock.Table(header, rows))
                continue
            }

            if (BULLET.matches(line) || ORDERED.matches(line)) {
                val (block, next) = parseList(lines, i)
                blocks.add(block)
                i = next
                continue
            }

            val para = mutableListOf(line.trim())
            i++
            while (i < lines.size && lines[i].isNotBlank() && !startsBlock(lines, i)) {
                para.add(lines[i].trim())
                i++
            }
            blocks.add(MdBlock.Paragraph(para.joinToString("\n")))
        }
        return blocks
    }

    private fun startsBlock(lines: List<String>, i: Int): Boolean {
        val line = lines[i]
        return FENCE.matches(line) || HEADING.matches(line) || RULE.matches(line) ||
            line.trimStart().startsWith(">") || BULLET.matches(line) || ORDERED.matches(line) ||
            (line.contains('|') && i + 1 < lines.size && TABLE_SEP.matches(lines[i + 1]))
    }

    private fun parseList(lines: List<String>, startIdx: Int): Pair<MdBlock.ListBlock, Int> {
        val first = lines[startIdx]
        val ordered = ORDERED.matches(first) && !BULLET.matches(first)
        val baseIndent = first.length - first.trimStart().length
        val start = if (ordered) ORDERED.matchEntire(first)!!.groupValues[2].toInt() else 1
        val items = mutableListOf<ListItem>()
        var i = startIdx
        while (i < lines.size) {
            val line = lines[i]
            val indent = line.length - line.trimStart().length
            val m = (if (ordered) ORDERED else BULLET).matchEntire(line)
            if (m == null || indent != baseIndent) break
            var text = m.groupValues[3]
            var checked: Boolean? = null
            TASK.matchEntire(text)?.let { t ->
                checked = t.groupValues[1].isNotBlank()
                text = t.groupValues[2]
            }
            i++
            val childLines = mutableListOf<String>()
            while (i < lines.size) {
                val l = lines[i]
                if (l.isBlank()) {
                    val nextNonBlank = (i + 1 until lines.size).firstOrNull { lines[it].isNotBlank() }
                    val nextIndent = nextNonBlank?.let { lines[it].length - lines[it].trimStart().length } ?: -1
                    if (nextIndent > baseIndent) {
                        childLines.add("")
                        i++
                        continue
                    }
                    break
                }
                val lIndent = l.length - l.trimStart().length
                if (lIndent <= baseIndent) break
                childLines.add(l.drop(minOf(lIndent, baseIndent + 2)))
                i++
            }
            val children = if (childLines.isEmpty()) emptyList() else parseLines(childLines)
            // 紧跟在条目后的缩进续行属于同一段落
            val (mergedText, restChildren) = if (children.firstOrNull() is MdBlock.Paragraph && childLines.first().isNotBlank()) {
                "$text\n${(children.first() as MdBlock.Paragraph).text}" to children.drop(1)
            } else {
                text to children
            }
            items.add(ListItem(mergedText, checked, restChildren))
            while (i < lines.size && lines[i].isBlank() &&
                i + 1 < lines.size && (if (ordered) ORDERED else BULLET).matchEntire(lines[i + 1])
                    ?.let { lines[i + 1].length - lines[i + 1].trimStart().length == baseIndent } == true
            ) {
                i++
            }
        }
        return MdBlock.ListBlock(ordered, start, items) to i
    }

    private fun splitRow(line: String): List<String> {
        var s = line.trim()
        if (s.startsWith("|")) s = s.drop(1)
        if (s.endsWith("|") && !s.endsWith("\\|")) s = s.dropLast(1)
        val cells = mutableListOf<String>()
        val cur = StringBuilder()
        var k = 0
        while (k < s.length) {
            val c = s[k]
            if (c == '\\' && k + 1 < s.length && s[k + 1] == '|') {
                cur.append('|')
                k += 2
                continue
            }
            if (c == '|') {
                cells.add(cur.toString().trim())
                cur.clear()
            } else {
                cur.append(c)
            }
            k++
        }
        cells.add(cur.toString().trim())
        return cells
    }

    /** 行内解析：`code`、**粗体**、*斜体*、~~删除线~~、[链接](url)、裸 URL。 */
    fun parseInline(text: String): List<MdSpan> {
        val out = mutableListOf<MdSpan>()
        parseInlineInto(text, MdSpan(""), out)
        return mergeAdjacent(out)
    }

    private fun parseInlineInto(text: String, style: MdSpan, out: MutableList<MdSpan>) {
        val buf = StringBuilder()
        fun flush() {
            if (buf.isNotEmpty()) {
                out.add(style.copy(text = buf.toString()))
                buf.clear()
            }
        }
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '\\' && i + 1 < text.length && text[i + 1] in "\\`*_~[]()#!|>-+.") {
                buf.append(text[i + 1])
                i += 2
                continue
            }
            if (c == '`') {
                val ticks = text.substring(i).takeWhile { it == '`' }.length
                val close = text.indexOf("`".repeat(ticks), i + ticks)
                if (close > 0) {
                    flush()
                    out.add(style.copy(text = text.substring(i + ticks, close).trim(), code = true))
                    i = close + ticks
                    continue
                }
            }
            if (c == '[') {
                val closeBracket = findClosing(text, i, '[', ']')
                if (closeBracket > 0 && closeBracket + 1 < text.length && text[closeBracket + 1] == '(') {
                    val closeParen = text.indexOf(')', closeBracket + 2)
                    if (closeParen > 0) {
                        flush()
                        val url = text.substring(closeBracket + 2, closeParen).trim().substringBefore(' ')
                        parseInlineInto(text.substring(i + 1, closeBracket), style.copy(url = url), out)
                        i = closeParen + 1
                        continue
                    }
                }
            }
            if (style.url == null && (text.startsWith("https://", i) || text.startsWith("http://", i))) {
                var end = i
                while (end < text.length && !text[end].isWhitespace() && text[end] !in "<>\"）)，。、") end++
                while (end > i && text[end - 1] in ".,;:!?") end--
                flush()
                val url = text.substring(i, end)
                out.add(style.copy(text = url, url = url))
                i = end
                continue
            }
            val delim = when {
                text.startsWith("~~", i) -> "~~"
                text.startsWith("**", i) -> "**"
                text.startsWith("__", i) && isWordBoundary(text, i - 1) -> "__"
                c == '*' -> "*"
                c == '_' && isWordBoundary(text, i - 1) -> "_"
                else -> null
            }
            if (delim != null && i + delim.length < text.length && !text[i + delim.length].isWhitespace()) {
                val close = findDelimiterClose(text, i + delim.length, delim)
                if (close > 0) {
                    flush()
                    val inner = text.substring(i + delim.length, close)
                    val nested = when (delim) {
                        "~~" -> style.copy(strike = true)
                        "**", "__" -> style.copy(bold = true)
                        else -> style.copy(italic = true)
                    }
                    parseInlineInto(inner, nested, out)
                    i = close + delim.length
                    continue
                }
            }
            buf.append(c)
            i++
        }
        flush()
    }

    private fun isWordBoundary(text: String, idx: Int): Boolean = idx < 0 || !text[idx].isLetterOrDigit()

    private fun findDelimiterClose(text: String, from: Int, delim: String): Int {
        var j = from
        while (j < text.length) {
            if (text[j] == '`') {
                val end = text.indexOf('`', j + 1)
                if (end > 0) {
                    j = end + 1
                    continue
                }
            }
            if (text.startsWith(delim, j) && !text[j - 1].isWhitespace()) {
                // 单星号不应匹配双星号的一半
                if (delim.length == 1 && j + 1 < text.length && text[j + 1] == delim[0]) {
                    j += 2
                    continue
                }
                if (delim.startsWith("_") && j + delim.length < text.length && text[j + delim.length].isLetterOrDigit()) {
                    j++
                    continue
                }
                // `***` 收尾时，外层双星号取连续段末尾，留出内层单星号
                if (delim.length == 2) {
                    var runEnd = j
                    while (runEnd < text.length && text[runEnd] == delim[0]) runEnd++
                    return runEnd - delim.length
                }
                return j
            }
            j++
        }
        return -1
    }

    private fun findClosing(text: String, open: Int, o: Char, c: Char): Int {
        var depth = 0
        for (j in open until text.length) {
            when (text[j]) {
                o -> depth++
                c -> {
                    depth--
                    if (depth == 0) return j
                }
            }
        }
        return -1
    }

    private fun mergeAdjacent(spans: List<MdSpan>): List<MdSpan> {
        val merged = mutableListOf<MdSpan>()
        for (s in spans) {
            if (s.text.isEmpty()) continue
            val last = merged.lastOrNull()
            if (last != null && last.copy(text = "") == s.copy(text = "")) {
                merged[merged.lastIndex] = last.copy(text = last.text + s.text)
            } else {
                merged.add(s)
            }
        }
        return merged
    }
}
