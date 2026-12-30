package com.henry.dalapp.ui.screens

/** Selectable plain-text scrollback. Escape sequences can straddle packets.
 * Never execute terminal control strings (title, clipboard, hyperlinks, etc.). */
internal class TerminalText {
    private enum class Mode { Text, Escape, Csi, Control, EndControl, Charset }
    private var mode = Mode.Text
    private var carriageReturn = false

    fun append(previous: String, chunk: String): String {
        val lines = StringBuilder(previous)
        for (ch in chunk) {
            mode = when (mode) {
                Mode.Text -> when (ch) {
                    '\u001b' -> Mode.Escape
                    '\r' -> { carriageReturn = true; Mode.Text }
                    '\n' -> { lines.append('\n'); carriageReturn = false; Mode.Text }
                    '\b' -> {
                        if (lines.isNotEmpty() && lines.last() != '\n') {
                            lines.setLength(Character.offsetByCodePoints(lines, lines.length, -1))
                        }
                        Mode.Text
                    }
                    else -> {
                        if (!ch.isISOControl() || ch == '\t') {
                            if (carriageReturn) lines.setLength(lines.lastIndexOf("\n") + 1)
                            carriageReturn = false
                            lines.append(ch)
                        }
                        Mode.Text
                    }
                }
                Mode.Escape -> when (ch) {
                    '[' -> Mode.Csi
                    ']', 'P', '^', '_', 'X' -> Mode.Control
                    '(', ')' -> Mode.Charset
                    else -> Mode.Text
                }
                Mode.Csi -> if (ch in '@'..'~') Mode.Text else Mode.Csi
                Mode.Control -> when (ch) {
                    '\u0007' -> Mode.Text
                    '\u001b' -> Mode.EndControl
                    else -> Mode.Control
                }
                Mode.EndControl -> if (ch == '\\') Mode.Text else Mode.Control
                Mode.Charset -> Mode.Text
            }
        }
        if (lines.length <= 60_000) return lines.toString()
        val start = lines.length - 50_000
        return lines.substring(if (lines[start].isLowSurrogate()) start + 1 else start)
    }
}
