package com.henry.dalapp.desktop

import java.awt.*
import java.awt.geom.*
import javax.swing.Icon
import kotlin.math.PI
import kotlin.math.roundToInt

internal enum class Glyph {
    MIN, MAX, RESTORE, CLOSE, SEARCH, PLUS, SIDE, CHAT, SPLIT, WORK, MORE, BACK, RIGHT, DOWN, SETTINGS,
    FILE, FOLDER, EXPAND, SAVE, TRACE, OUT, EYE, TERM, DIFF, PC, DEVICES, BOLT, MODEL, USAGE, SEND, STOP,
    RETRY, CHECK, PALETTE, KEYBOARD, MOON, FONT, SIZE, LINES, INFO,
}

/** DPI-independent 24-unit strokes in the host control's foreground. */
internal class LineIcon(private val glyph: Glyph, private val size: Int = 18, private val fraction: Double? = null) : Icon {
    override fun getIconWidth() = size
    override fun getIconHeight() = size
    override fun paintIcon(c: Component, g: Graphics, x: Int, y: Int) = g.smooth {
        translate(x, y); scale(size / 24.0, size / 24.0)
        val button = c as? DeskButton
        val colorInk = when {
            button != null && button.getClientProperty("tone") == "close" && button.model.isRollover -> Color.WHITE
            !c.isEnabled && button != null && glyph != Glyph.SEND -> button.ink.soft
            else -> c.foreground
        }
        color = colorInk
        stroke = BasicStroke(when (glyph) { Glyph.SEND -> 1.9f; Glyph.USAGE -> 2f; else -> 1.55f }, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
        fun line(vararg p: Int) = draw(Path2D.Double().apply {
            moveTo(p[0].toDouble(), p[1].toDouble())
            for (i in 2 until p.size step 2) lineTo(p[i].toDouble(), p[i + 1].toDouble())
        })
        fun circle(cx: Double, cy: Double, radius: Double) = Ellipse2D.Double(cx - radius, cy - radius, 2 * radius, 2 * radius)
        when (glyph) {
            Glyph.MIN -> line(4, 12, 20, 12)
            Glyph.MAX -> drawRect(5, 5, 14, 14)
            Glyph.RESTORE -> { line(9, 8, 9, 4, 20, 4, 20, 15, 16, 15); drawRect(4, 8, 12, 12) }
            Glyph.CLOSE -> { line(5, 5, 19, 19); line(19, 5, 5, 19) }
            Glyph.SEARCH -> { draw(circle(10.3, 10.4, 7.3)); line(16, 16, 22, 22) }
            Glyph.PLUS -> { line(12, 5, 12, 19); line(5, 12, 19, 12) }
            Glyph.SIDE, Glyph.SPLIT, Glyph.WORK -> {
                drawRoundRect(3, 4, 18, 16, 3, 3)
                val at = when (glyph) { Glyph.SPLIT -> 12; Glyph.SIDE -> 9; else -> 8 }
                line(at, 4, at, 20)
                if (glyph == Glyph.WORK) { line(12, 9, 17, 9); line(12, 13, 15, 13) }
            }
            Glyph.CHAT -> {
                draw(Path2D.Double().apply {
                    moveTo(21.0, 11.5); curveTo(21.0, 17.8, 14.5, 22.0, 7.6, 19.0)
                    lineTo(3.0, 20.5); lineTo(4.2, 16.0)
                    curveTo(-2.0, 1.0, 20.7, -2.4, 21.0, 11.5); closePath()
                })
                for (i in 8..16 step 4) fill(circle(i.toDouble(), 11.5, .9))
            }
            Glyph.MORE -> for (i in 5..19 step 7) fill(circle(i.toDouble(), 12.0, 1.5))
            Glyph.BACK -> { line(20, 12, 4, 12); line(11, 5, 4, 12, 11, 19) }
            Glyph.RIGHT -> line(9, 5, 16, 12, 9, 19)
            Glyph.DOWN -> line(5, 9, 12, 16, 19, 9)
            Glyph.SETTINGS -> {
                draw(circle(12.0, 12.0, 3.4))
                repeat(6) {
                    draw(Path2D.Double().apply {
                        moveTo(8.24, 5.48); lineTo(9.4, 4.5); lineTo(10.0, 2.0); lineTo(14.0, 2.0)
                        lineTo(14.6, 4.5); lineTo(15.76, 5.48)
                    }); rotate(PI / 3, 12.0, 12.0)
                }
            }
            Glyph.FILE -> { line(6, 2, 14, 2, 19, 7, 19, 22, 5, 22, 5, 2, 6, 2); line(14, 2, 14, 8, 19, 8); line(8, 12, 15, 12); line(8, 16, 13, 16) }
            Glyph.FOLDER -> { line(3, 5, 10, 5, 12, 8, 21, 8, 21, 20, 3, 20, 3, 5); line(3, 10, 21, 10) }
            Glyph.EXPAND -> repeat(4) { line(9, 4, 4, 4, 4, 9); rotate(PI / 2, 12.0, 12.0) }
            Glyph.SAVE -> { line(12, 3, 12, 15); line(7, 10, 12, 15, 17, 10); line(4, 15, 4, 21, 20, 21, 20, 15) }
            Glyph.TRACE -> { line(9, 4, 4, 4, 4, 22, 20, 22, 20, 4, 15, 4); drawRect(9, 3, 6, 4); line(8, 14, 11, 17, 16, 11) }
            Glyph.OUT -> { line(6, 18, 18, 6); line(6, 6, 18, 6, 18, 18) }
            Glyph.EYE -> { draw(Path2D.Double().apply { moveTo(2.0, 12.0); quadTo(12.0, -2.0, 22.0, 12.0); quadTo(12.0, 26.0, 2.0, 12.0) }); draw(circle(12.0, 12.0, 3.4)) }
            Glyph.TERM -> { drawRoundRect(2, 4, 20, 16, 4, 4); line(6, 9, 10, 12, 6, 16); line(13, 16, 18, 16) }
            Glyph.DIFF -> { drawRect(4, 3, 16, 18); line(8, 9, 16, 9); line(12, 6, 12, 12); line(8, 16, 16, 16) }
            Glyph.PC -> { drawRoundRect(3, 4, 18, 13, 4, 4); line(12, 17, 12, 20); line(7, 20, 17, 20) }
            Glyph.DEVICES -> { line(11, 17, 2, 17, 2, 4, 19, 4, 19, 7); line(6, 20, 11, 20); drawRoundRect(14, 10, 8, 12, 2, 2); line(17, 18, 18, 18) }
            Glyph.BOLT -> draw(Path2D.Double().apply {
                moveTo(13.8, 2.0); lineTo(4.5, 13.0); lineTo(10.6, 13.0); lineTo(9.4, 22.0)
                lineTo(19.5, 10.0); lineTo(12.7, 10.0); closePath()
            })
            Glyph.MODEL -> repeat(6) {
                draw(Path2D.Double().apply {
                    moveTo(8.0, 14.25); lineTo(8.0, 6.0); curveTo(8.0, 1.8, 13.7, .35, 15.55, 4.18)
                }); rotate(PI / 3, 12.0, 12.0)
            }
            Glyph.USAGE -> {
                color = button?.ink?.edge ?: colorInk.alpha(50); draw(circle(12.0, 12.0, 10.0)); color = colorInk
                if (fraction != null && fraction > 0) draw(Arc2D.Double(2.0, 2.0, 20.0, 20.0, 90.0, -360 * fraction.coerceAtMost(1.0), Arc2D.OPEN))
            }
            Glyph.SEND -> { line(12, 20, 12, 4); line(5, 11, 12, 4, 19, 11) }
            Glyph.STOP -> fillRoundRect(6, 6, 12, 12, 3, 3)
            Glyph.RETRY -> { line(3, 4, 3, 10, 9, 10); drawArc(3, 4, 17, 17, 163, -300) }
            Glyph.CHECK -> line(4, 12, 9, 17, 20, 6)
            Glyph.PALETTE -> {
                draw(Path2D.Double().apply {
                    moveTo(21.5, 11.2); curveTo(22.0, 18.0, 11.0, 13.0, 14.0, 18.0)
                    curveTo(17.0, 24.0, 2.0, 22.0, 2.0, 12.0); curveTo(2.0, -1.0, 21.0, -1.0, 21.5, 11.2)
                }); for ((a, b) in listOf(7 to 10, 10 to 7, 14 to 7, 17 to 10)) fillOval(a, b, 2, 2)
            }
            Glyph.KEYBOARD -> { drawRoundRect(2, 5, 20, 14, 4, 4); for (i in 6..18 step 4) { fillOval(i, 9, 1, 1); fillOval(i, 12, 1, 1) }; line(8, 16, 16, 16) }
            Glyph.MOON -> { draw(Path2D.Double().apply { moveTo(21.0, 14.0); quadTo(10.0, 15.0, 10.0, 3.0); curveTo(-7.0, 7.0, 11.0, 33.0, 21.0, 14.0) }); line(18, 2, 18, 8); line(15, 5, 21, 5) }
            Glyph.FONT -> { line(3, 8, 3, 4, 21, 4, 21, 8); line(12, 4, 12, 20); line(8, 20, 16, 20) }
            Glyph.SIZE -> { line(2, 19, 8, 5, 14, 19); line(5, 14, 11, 14); line(15, 19, 19, 10, 23, 19); line(17, 16, 21, 16) }
            Glyph.LINES -> for (i in 5..19 step 7) line(4, i, 20, i)
            Glyph.INFO -> { draw(circle(12.0, 12.0, 9.5)); line(12, 11, 12, 16); fillOval(11, 7, 2, 2) }
        }
    }
}

/** Stable, local artwork for identities without photos. Identical names on different homes need not look alike. */
internal class Portrait(private val tag: String?, private val size: Int) : Icon {
    override fun getIconWidth() = size
    override fun getIconHeight() = size
    override fun paintIcon(c: Component, g: Graphics, x: Int, y: Int) = g.smooth {
        translate(x, y); scale(size / 80.0, size / 80.0)
        clip(Ellipse2D.Double(0.0, 0.0, 80.0, 80.0))
        fun ink(rgb: Int) {
            val raw = Color(rgb)
            val gray = raw.red * .213 + raw.green * .715 + raw.blue * .072
            fun mute(channel: Int) = (.54 * channel + .46 * gray).roundToInt()
            color = Color(mute(raw.red), mute(raw.green), mute(raw.blue))
        }
        fun polygon(rgb: Int, vararg p: Int) {
            ink(rgb); fillPolygon(IntArray(p.size / 2) { p[it * 2] }, IntArray(p.size / 2) { p[it * 2 + 1] }, p.size / 2)
        }
        stroke = BasicStroke(1.8f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
        if (tag == null) {
            ink(0xb3d5e5); fillRect(0, 0, 80, 80); ink(0xfff0cf); fillOval(42, 14, 22, 22)
            polygon(0x618ba3, 0, 51, 19, 33, 28, 42, 38, 27, 63, 52, 80, 40, 80, 80, 0, 80)
            polygon(0xf5fbfe, 28, 42, 38, 27, 49, 38, 40, 34, 38, 39, 34, 38)
            polygon(0x315867, 0, 54, 22, 45, 50, 61, 80, 49, 80, 80, 0, 80)
            polygon(0xe0ebdf, 0, 68, 48, 66, 80, 57, 80, 80, 0, 80)
            for (a in listOf(14, 26, 70)) polygon(0x1e4245, a - 9, 73, a, if (a == 26) 48 else 38, a + 8, 73)
            return@smooth
        }
        val type = Math.floorMod(tag.hashCode(), 6)
        ink(intArrayOf(0xcce8df, 0xd9e3f4, 0xf7dfcc, 0xe7def9, 0xbcdff3, 0xf3dfa8)[type]); fillRect(0, 0, 80, 80)
        when (type) {
            4 -> {
                for (a in listOf(26, 54)) {
                    val angle = if (a == 26) -.24 else .19
                    rotate(angle, a.toDouble(), 20.0); ink(0xfffaf2); fillOval(a - 7, 5, 14, 34)
                    ink(0xf4bdba); fillOval(a - 3, 10, 6, 18); rotate(-angle, a.toDouble(), 20.0)
                }
                ink(0xfffaf2); fillOval(13, 24, 54, 46); polygon(0x538db7, 20, 62, 40, 66, 60, 62, 58, 72, 22, 72)
            }
            5 -> {
                polygon(0xe39851, 16, 38, 19, 12, 35, 23, 47, 23, 62, 12, 64, 38); fillOval(14, 23, 52, 48)
                polygon(0xfff3de, 31, 52, 40, 33, 49, 52); fillOval(25, 49, 31, 20)
                ink(0x734a30); drawLine(24, 49, 8, 46); drawLine(26, 54, 9, 56); drawLine(56, 49, 72, 46); drawLine(55, 54, 71, 56)
            }
            else -> {
                val hair = intArrayOf(0x273a35, 0x394052, 0x50302a, 0x38314b)[type]
                ink(hair); fillOval(17, 10, 46, 40)
                if (type >= 2) polygon(hair, 18, 30, 62, 30, 68, 66, 38, 74, 10, 64)
                if (type == 2) { fillOval(42, 2, 24, 24); ink(0xda9466); drawArc(44, 11, 17, 10, 0, 180) }
                ink(intArrayOf(0x277e69, 0x475e80, 0xc16545, 0x8b76be)[type]); fillOval(10, 59, 60, 44)
                polygon(0xfffaf2, 27, 62, 34, 59, 46, 59, 53, 62, 46, 71, 40, 65, 34, 71)
                polygon(0xedb491, 34, 54, 46, 54, 46, 62, 40, 66, 34, 62)
                ink(0xffcfaa); fillOval(17, 36, 9, 12); fillOval(54, 36, 9, 12); fillRoundRect(21, 18, 38, 41, 36, 36)
                if (type == 0) polygon(hair, 20, 42, 19, 23, 14, 22, 25, 15, 23, 10, 35, 12, 51, 7, 57, 15, 63, 14, 61, 19, 60, 43, 52, 26, 31, 35, 36, 29, 24, 34)
                else polygon(hair, 20, 49, 17, 27, 29, 13, 44, 12, 59, 20, 61, 48, 56, 35, 46, 24, 37, 31, 24, 35)
                if (type == 1) polygon(hair, 23, 48, 33, 52, 36, 47, 45, 47, 48, 52, 58, 47, 53, 57, 40, 62, 28, 57)
                if (type == 3) { ink(0xcda5ff); stroke = BasicStroke(4f); drawArc(20, 14, 38, 20, 90, 90) }
                if (type < 2) { ink(0x303536); drawOval(24, 35, 14, 14); drawOval(42, 35, 14, 14); drawLine(38, 41, 42, 41); drawLine(19, 39, 24, 41); drawLine(56, 41, 61, 39) }
            }
        }
        ink(0x282e30); fillOval(30, 40, 4, 5); fillOval(47, 40, 4, 5)
        ink(0x8c4c35); stroke = BasicStroke(1.5f); drawArc(38, 47, 6, 4, 180, 180)
        color = Color(0xed, 0x99, 0x82, 132); fillOval(24, 45, 7, 4); fillOval(49, 45, 7, 4)
    }
}
