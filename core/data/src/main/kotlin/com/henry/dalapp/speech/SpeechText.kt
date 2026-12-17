package com.henry.dalapp.speech

import java.text.BreakIterator
import java.util.Locale

internal object SpeechText {
    private val fence = Regex("^ {0,3}(`{3,}|~{3,})")
    private val structure = Regex("(?m)^ {0,3}(?:#{1,6}\\s+|(?:>\\s*)+|(?:[-+*]|\\d+[.)])\\s+)")
    private val rule = Regex("(?m)^\\s*(?:-{3,}|\\*{3,}|_{3,})\\s*$")
    private val image = Regex("!\\[[^\\]\\n]*]\\([^\\n)]*\\)")
    private val link = Regex("\\[([^\\]\\n]+)]\\([^\\n)]*\\)")
    private val code = Regex("`+([^`\\n]+)`+")
    private val emphasize = Regex("(\\*{1,3}|_{1,3}|~~)(\\S(?:[^\\n]*?\\S)?)\\1")
    private val html = Regex("</?[A-Za-z][^>\\n]*>")
    private val blankLines = Regex("\\n[ \\t]*\\n+")
    private val whitespace = Regex("\\s+")

    fun plain(text: String): String {
        var marker: String? = null
        val lines = text.lineSequence().mapNotNull { line ->
            val delimiter = fence.find(line)?.groupValues?.get(1)
            val open = marker
            if (open != null) {
                if (delimiter != null && delimiter.first() == open.first() && delimiter.length >= open.length &&
                    line.trim() == delimiter) marker = null
                null
            } else if (delimiter != null) {
                marker = delimiter
                null
            } else line
        }.joinToString("\n")
        return lines.replace(image, "").replace(link, "$1").replace(html, "")
            .replace(rule, "").replace(structure, "").replace(code, "$1").replace(emphasize, "$2").trim()
    }

    fun segments(text: String, limit: Int = 1000): List<String> {
        require(limit >= 2)
        val result = mutableListOf<String>()
        val rest = StringBuilder()
        fun flush() {
            if (rest.isNotEmpty()) result += rest.toString()
            rest.clear()
        }
        fun append(part: String) {
            if (rest.length + part.length + (if (rest.isEmpty()) 0 else 1) > limit) flush()
            if (rest.isNotEmpty()) rest.append(' ')
            rest.append(part)
        }
        for (paragraph in text.split(blankLines)) {
            val line = paragraph.replace(whitespace, " ").trim()
            if (line.isEmpty()) continue
            val iterator = BreakIterator.getSentenceInstance(Locale.ROOT).apply { setText(line) }
            var start = iterator.first()
            var end = iterator.next()
            while (end != BreakIterator.DONE) {
                val sentence = line.substring(start, end).trim()
                var offset = 0
                while (offset < sentence.length) {
                    var cut = minOf(offset + limit, sentence.length)
                    if (cut < sentence.length) {
                        val wordBoundary = sentence.lastIndexOf(' ', cut)
                        if (wordBoundary > offset + limit / 2) cut = wordBoundary
                        if (Character.isHighSurrogate(sentence[cut - 1]) && Character.isLowSurrogate(sentence[cut])) cut--
                    }
                    append(sentence.substring(offset, cut).trim())
                    offset = cut
                    while (offset < sentence.length && sentence[offset].isWhitespace()) offset++
                }
                start = end
                end = iterator.next()
            }
        }
        flush()
        return result
    }
}
