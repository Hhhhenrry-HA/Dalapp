package com.henry.dalapp.ui.markdown

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.withStyle
import com.henry.dalapp.ui.theme.CodeColors

enum class CodeTokenKind { PLAIN, KEYWORD, STRING, COMMENT, NUMBER }

data class CodeToken(val kind: CodeTokenKind, val text: String)

/** 通用词法着色：字符串、注释、数字、常见关键字。不做语法分析。 */
object CodeHighlighter {

    private val KEYWORDS = setOf(
        "fun", "val", "var", "class", "object", "interface", "data", "sealed", "enum", "when", "is", "in",
        "if", "else", "for", "while", "do", "return", "break", "continue", "try", "catch", "finally", "throw",
        "import", "package", "private", "public", "protected", "internal", "override", "suspend", "const",
        "def", "lambda", "pass", "from", "as", "with", "yield", "async", "await", "None", "True", "False",
        "function", "let", "new", "this", "typeof", "export", "default", "extends", "implements", "static",
        "void", "int", "long", "double", "float", "boolean", "char", "string", "bool", "struct", "impl", "fn",
        "pub", "mut", "match", "use", "mod", "go", "func", "type", "null", "true", "false", "nil", "self",
        "echo", "then", "fi", "done", "esac", "select", "where", "and", "or", "not",
    )

    private val HASH_COMMENT_LANGS = setOf("python", "py", "bash", "sh", "shell", "zsh", "yaml", "yml", "toml", "ruby", "rb", "r", "ps1", "powershell")

    fun tokenize(code: String, language: String): List<CodeToken> {
        val hashComments = language.lowercase() in HASH_COMMENT_LANGS
        val out = mutableListOf<CodeToken>()
        val plain = StringBuilder()
        fun flushPlain() {
            if (plain.isNotEmpty()) {
                out.add(CodeToken(CodeTokenKind.PLAIN, plain.toString()))
                plain.clear()
            }
        }
        fun emit(kind: CodeTokenKind, text: String) {
            flushPlain()
            out.add(CodeToken(kind, text))
        }

        var i = 0
        while (i < code.length) {
            val c = code[i]
            when {
                code.startsWith("//", i) && !hashComments || hashComments && c == '#' -> {
                    val end = code.indexOf('\n', i).let { if (it < 0) code.length else it }
                    emit(CodeTokenKind.COMMENT, code.substring(i, end))
                    i = end
                }

                code.startsWith("/*", i) && !hashComments -> {
                    val end = code.indexOf("*/", i + 2).let { if (it < 0) code.length else it + 2 }
                    emit(CodeTokenKind.COMMENT, code.substring(i, end))
                    i = end
                }

                c == '"' || c == '\'' || c == '`' -> {
                    var j = i + 1
                    while (j < code.length && code[j] != c && code[j] != '\n') {
                        if (code[j] == '\\') j++
                        j++
                    }
                    val end = minOf(j + 1, code.length)
                    emit(CodeTokenKind.STRING, code.substring(i, end))
                    i = end
                }

                c.isDigit() && (i == 0 || !code[i - 1].isLetterOrDigit() && code[i - 1] != '_') -> {
                    var j = i
                    while (j < code.length && (code[j].isLetterOrDigit() || code[j] == '.' || code[j] == '_')) j++
                    emit(CodeTokenKind.NUMBER, code.substring(i, j))
                    i = j
                }

                c.isLetter() || c == '_' -> {
                    var j = i
                    while (j < code.length && (code[j].isLetterOrDigit() || code[j] == '_')) j++
                    val word = code.substring(i, j)
                    if (word in KEYWORDS) emit(CodeTokenKind.KEYWORD, word) else plain.append(word)
                    i = j
                }

                else -> {
                    plain.append(c)
                    i++
                }
            }
        }
        flushPlain()
        return out
    }

    fun highlight(code: String, language: String, colors: CodeColors): AnnotatedString = buildAnnotatedString {
        for (t in tokenize(code, language)) {
            val style = when (t.kind) {
                CodeTokenKind.KEYWORD -> SpanStyle(color = colors.keyword)
                CodeTokenKind.STRING -> SpanStyle(color = colors.string)
                CodeTokenKind.COMMENT -> SpanStyle(color = colors.comment, fontStyle = FontStyle.Italic)
                CodeTokenKind.NUMBER -> SpanStyle(color = colors.number)
                CodeTokenKind.PLAIN -> null
            }
            if (style == null) append(t.text) else withStyle(style) { append(t.text) }
        }
    }
}
