package com.henry.dalapp.desktop

import java.awt.*
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.geom.Path2D
import javax.swing.*
import javax.swing.border.EmptyBorder
import javax.swing.plaf.basic.BasicScrollBarUI
import javax.swing.text.JTextComponent
import kotlin.math.roundToInt

/** All dimensions are Windows logical pixels. Sizing follows the window, not the monitor. */
internal data class DeskSize(val w: Int, val h: Int) {
    val wide = w >= 1680 && h >= 900
    val low = h <= 750
    val small = w <= 690
    val single = w <= 850
    val tiny = w <= 380 && h <= 640
    val caption = when { low -> 32; wide -> 40; else -> 38 }
    val title = when { low -> 46; small -> 48; wide -> 64; else -> 58 }
    val list = if (small) minOf(300, (w * .91).roundToInt()) else (w * .19).roundToInt().coerceIn(248, 318)
    val gutter = if (small) 16 else (w * .0225).roundToInt().coerceIn(20, 40)
    val measure = (w * .44).roundToInt().coerceIn(760, 884)
    fun inset(width: Int) = maxOf(gutter, (width - measure) / 2)
    val body = (w / 100.0).roundToInt().coerceIn(16, 18)
    val gap = when { tiny -> 17; low -> 22; else -> (h * .038).roundToInt().coerceIn(25, 44) }
    val dock = if (low) 12 else (h * .038).roundToInt().coerceIn(18, 56)
}

internal enum class Accent(val title: String, val day: Int, val night: Int) {
    INK("墨色", 0x2b2622, 0xddd7ce), SEA("海青", 0x286f71, 0x91c7c9), IRIS("鸢尾", 0x685a96, 0xc2b5ea),
    LAKE("湖蓝", 0x285ea8, 0xa8c1e3), PLUM("梅紫", 0x9c2774, 0xff9dda), JADE("翡翠", 0x167448, 0x7ce0ac),
    ROSE("玫瑰", 0x985267, 0xedabb9),
}

internal data class Ink(
    val dark: Boolean, val highlight: Accent = Accent.INK, val compact: Boolean = false,
    val serif: Boolean = false, val fontSize: Int = 0, val previews: Boolean = true,
) {
    private fun neutral(day: Int, night: Int) = Color(if (dark) night else day)
    val text = neutral(Accent.INK.day, Accent.INK.night)
    val sub = neutral(0x5b534b, 0xb8b0a5)
    val soft = neutral(0x756d64, 0xaaa295)
    val paper = neutral(0xfffdf9, 0x1c1a17)
    val side = neutral(0xfaf7f2, 0x211f1c)
    val card = if (dark) Color(0x25221f) else paper
    val accent = neutral(highlight.day, highlight.night)
    val danger = neutral(0xac454d, 0xef9da3)
    val success = neutral(0x426250, 0x95d3b0)
    val wash = neutral(0x382816, 0xffebd7).alpha(if (dark) 11 else 10)
    val line = neutral(0x362413, 0xffebd7).alpha(if (dark) 24 else 22)
    val edge = neutral(0x362413, 0xffebd7).alpha(if (dark) 42 else 40)
    val selected = neutral(0x382816, 0xffebd7).alpha(if (dark) 20 else 16)
    val removed = neutral(0xfbe3de, 0x4a2620)
    val added = neutral(0xddf0da, 0x233b24)
    fun prose(size: DeskSize) = Font(if (serif) "SimSun" else face().family, Font.PLAIN, fontSize.takeIf { it != 0 } ?: size.body)
}

internal fun Color.alpha(a: Int) = Color(red, green, blue, a)
internal fun face(size: Int = 14, bold: Boolean = false) = Font("Microsoft YaHei UI", if (bold) Font.BOLD else Font.PLAIN, size)
internal fun panel(layout: LayoutManager = BorderLayout(), tone: String? = null, x: Int = 0, y: Int = 0) = JPanel(layout).apply {
    border = EmptyBorder(y, x, y, x)
    isOpaque = tone != null
    putClientProperty("tone", tone)
}
internal fun row(vararg children: Component) = panel(FlowLayout(FlowLayout.LEFT, 4, 1)).apply { children.forEach { add(it) } }
internal fun stack() = panel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS) }
internal fun <T : JComponent> T.lineHeight(h: Int): T = apply {
    preferredSize = Dimension(1, h); maximumSize = Dimension(Int.MAX_VALUE, h); minimumSize = Dimension(0, h)
    alignmentX = Component.LEFT_ALIGNMENT
}
internal fun label(title: String = "", size: Int = 14, bold: Boolean = false, muted: Boolean = false) = JLabel().apply {
    putClientProperty("html.disable", true)
    if (muted) putClientProperty("muted", true)
    text = title
    font = face(size, bold)
}
internal inline fun Graphics.smooth(draw: Graphics2D.() -> Unit) {
    val g = create() as Graphics2D
    try {
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.draw()
    } finally { g.dispose() }
}

internal fun bubbleShape(w: Int, h: Int, radius: Int, end: Int = radius) = Path2D.Float().apply {
    val r = minOf(radius, w / 2, h / 2).coerceAtLeast(0).toFloat()
    val b = minOf(end.toFloat(), r)
    val x = w.toFloat(); val y = h.toFloat()
    moveTo(r, 0f); lineTo(x - r, 0f); quadTo(x, 0f, x, r)
    lineTo(x, y - b); quadTo(x, y, x - b, y); lineTo(r, y); quadTo(0f, y, 0f, y - r)
    lineTo(0f, r); quadTo(0f, 0f, r, 0f); closePath()
}

internal open class Paper : JPanel(BorderLayout()) {
    init { isOpaque = false }
    override fun paintComponent(g: Graphics) = g.smooth {
        color = background
        fillRoundRect(0, 0, width + 30, height + 30, 30, 30)
    }
}

internal open class DeskButton : JButton() {
    var ink = Ink(false)
    var radius = 8
    var underline = false
    var alert = false
    init {
        putClientProperty("html.disable", true)
        font = face(13)
        border = EmptyBorder(7, 10, 7, 10)
        isContentAreaFilled = false; isFocusPainted = false; isRolloverEnabled = true; isOpaque = false
    }
    override fun createToolTip(): JToolTip = super.createToolTip().apply {
        putClientProperty("html.disable", true); background = ink.card; foreground = ink.text; font = face(12)
        border = BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(ink.edge), EmptyBorder(6, 9, 6, 9))
    }
    override fun paintComponent(g: Graphics) {
        val hot = isEnabled && (model.isRollover || model.isPressed)
        val tone = getClientProperty("tone")
        g.smooth {
            val fill = when (tone) {
                "selected" -> ink.selected
                "accent" -> ink.accent
                "send" -> if (hot) ink.sub else ink.text
                "round" -> if (hot) ink.edge else ink.selected
                "pill" -> if (hot) ink.edge else ink.wash
                "close" -> if (hot) Color(0xc42b1c) else null
                "caption" -> if (hot) ink.selected else null
                else -> if (hot) ink.wash else null
            }
            if (fill != null) {
                color = fill
                fillRoundRect(0, 0, width, height, radius * 2, radius * 2)
            }
            if (isFocusOwner) { color = ink.accent; drawRoundRect(1, 1, width - 3, height - 3, radius * 2, radius * 2) }
            if (underline && isSelected) { color = ink.accent; fillRoundRect((width - 16) / 2, height - 2, 16, 2, 2, 2) }
            if (alert) { color = ink.accent; fillOval(width - 6, 6, 6, 6) }
        }
        super.paintComponent(g)
    }
}
internal fun button(title: String, command: () -> Unit) = DeskButton().apply {
    text = title; addActionListener { command() }
}
internal fun tool(symbol: Glyph, description: String, size: Int = 18, action: () -> Unit) = button("", action).apply {
    describe(description)
    icon = LineIcon(symbol, size)
    disabledIcon = icon
    border = EmptyBorder(0, 0, 0, 0)
    preferredSize = Dimension(32, 32)
    putClientProperty("sub", true)
}
internal fun JButton.describe(value: String) { accessibleContext.accessibleName = value; toolTipText = value }
internal fun tab(title: String, action: () -> Unit) = button(title, action).apply {
    border = EmptyBorder(0, 7, 0, 7)
    underline = true
}
internal fun DeskButton.selectTab(active: Boolean, size: Int, ink: Ink) {
    isSelected = active; font = face(size, active); foreground = if (active) ink.text else ink.soft
}

private class ThinTrack : BasicScrollBarUI() {
    override fun createDecreaseButton(orientation: Int) = JButton().apply { preferredSize = Dimension(0, 0) }
    override fun createIncreaseButton(orientation: Int) = createDecreaseButton(orientation)
    override fun paintTrack(g: Graphics, c: JComponent, r: Rectangle) = Unit
    override fun paintThumb(g: Graphics, c: JComponent, r: Rectangle) = g.smooth {
        color = if (isThumbRollover || isDragging) Color(0x93, 0xa5, 0xa1, 125) else Color(0x99, 0xaa, 0xa7, 86)
        fillRoundRect(r.x + 1, r.y + 1, r.width - 2, r.height - 2, 6, 6)
    }
}
internal fun scroll(child: Component) = JScrollPane(child).apply {
    border = null; isOpaque = false; viewport.isOpaque = false
    verticalScrollBar.unitIncrement = 24
    listOf(verticalScrollBar, horizontalScrollBar).forEach {
        it.setUI(ThinTrack()); it.isOpaque = false; it.preferredSize = Dimension(7, 7)
    }
    horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
}
internal fun tint(root: Component, ink: Ink) {
    if (root !is JComponent || root.getClientProperty("original") == true) return
    if (root is DeskButton) root.ink = ink
    root.foreground = when {
        root.getClientProperty("tone") in listOf("accent", "send") -> ink.paper
        root.getClientProperty("error") == true -> ink.danger
        root.getClientProperty("muted") == true || root is DeskButton && root.underline && !root.isSelected -> ink.soft
        root.getClientProperty("sub") == true -> ink.sub
        else -> ink.text
    }
    if (root is JTextComponent) {
        root.caretColor = ink.text; root.selectionColor = ink.accent.alpha(60); root.selectedTextColor = ink.text
    }
    root.background = when (root.getClientProperty("tone")) {
        "side" -> ink.side
        "card" -> ink.card
        "accent" -> ink.accent
        "selected" -> ink.selected
        "line" -> ink.line
        else -> ink.paper
    }
    root.components.forEach { tint(it, ink) }
}

/** The placeholder belongs to the field, never its document or its accessibility value. */
internal class SearchBox(placeholder: String, endIcon: Boolean = false, changed: () -> Unit) : JPanel(BorderLayout(8, 0)) {
    var prompt = placeholder
        set(value) { field = value; editor.accessibleContext.accessibleName = value; repaint() }
    val editor = object : JTextField() {
        override fun paintComponent(g: Graphics) {
            super.paintComponent(g)
            if (text.isEmpty()) g.smooth {
                color = clear.ink.soft
                drawString(prompt, 0, (height + fontMetrics.ascent - fontMetrics.descent) / 2)
            }
        }
    }
    private val clear: DeskButton = tool(Glyph.CLOSE, "清空搜索", 15) { editor.text = ""; editor.requestFocusInWindow() }
    init {
        isOpaque = false; border = EmptyBorder(0, 11, 0, 11); preferredSize = Dimension(0, 35)
        val glass = label().apply { icon = LineIcon(Glyph.SEARCH, 16); putClientProperty("sub", true) }
        add(glass, if (endIcon) BorderLayout.EAST else BorderLayout.WEST)
        add(editor.apply {
            font = face(13); border = null; isOpaque = false; accessibleContext.accessibleName = prompt
            addFocusListener(object : FocusAdapter() {
                override fun focusGained(e: FocusEvent) = this@SearchBox.repaint()
                override fun focusLost(e: FocusEvent) = this@SearchBox.repaint()
            })
            onChange { clear.isVisible = text.isNotEmpty(); changed() }
        })
        clear.isVisible = false; clear.preferredSize = Dimension(23, 24)
        add(clear, if (endIcon) BorderLayout.WEST else BorderLayout.EAST)
    }
    override fun paintComponent(g: Graphics) = g.smooth {
        color = if (editor.isFocusOwner) clear.ink.paper else clear.ink.wash
        fillRoundRect(0, 0, width, height, 20, 20)
        if (editor.isFocusOwner) { color = clear.ink.edge; drawRoundRect(0, 0, width - 1, height - 1, 20, 20) }
    }
}

internal fun JComponent.bind(key: String, focused: Boolean = false, action: () -> Unit) {
    getInputMap(if (focused) JComponent.WHEN_FOCUSED else JComponent.WHEN_IN_FOCUSED_WINDOW).put(KeyStroke.getKeyStroke(key), key)
    actionMap.put(key, object : AbstractAction() { override fun actionPerformed(event: java.awt.event.ActionEvent) = action() })
}
