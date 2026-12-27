package com.henry.dalapp.desktop

import java.awt.*
import java.awt.event.*
import javax.swing.*
import javax.swing.border.EmptyBorder
import javax.swing.text.JTextComponent

internal class Ink(val dark: Boolean) {
    val paper = Color(if (dark) 0x242321 else 0xfffdf9)
    val side = Color(if (dark) 0x1c1b19 else 0xfaf7f2)
    val card = Color(if (dark) 0x34312e else 0xf6f3ed)
    val line = Color(if (dark) 0x49443d else 0xe6e1d9)
    val text = Color(if (dark) 0xf2eee6 else 0x2b2622)
    val soft = Color(if (dark) 0xbfb7ab else 0x756d64)
    val accent = Color(if (dark) 0xf2eee6 else 0x352f2b)
    val selected = Color(if (dark) 0x413d39 else 0xeeeae3)
    // Old/new line backgrounds; same values as the phone's CodeColors.removedLine/addedLine.
    val removed = Color(if (dark) 0x4a2620 else 0xfbe3de)
    val added = Color(if (dark) 0x233b24 else 0xddf0da)
}

internal fun face(size: Int = 14, bold: Boolean = false) = Font("Microsoft YaHei UI", if (bold) Font.BOLD else Font.PLAIN, size)
internal fun panel(layout: LayoutManager = BorderLayout(), tone: String? = null, x: Int = 0, y: Int = 0) = JPanel(layout).apply {
    border = EmptyBorder(y, x, y, x)
    isOpaque = tone != null
    putClientProperty("tone", tone)
}
internal fun row(vararg children: Component) = panel(FlowLayout(FlowLayout.LEFT, 4, 1)).apply { children.forEach { add(it) } }
internal fun label(title: String = "", size: Int = 14, bold: Boolean = false, muted: Boolean = false) = JLabel().apply {
    putClientProperty("html.disable", true)
    if (muted) putClientProperty("muted", true)
    text = title
    font = face(size, bold)
}
private inline fun Graphics.smooth(draw: Graphics2D.() -> Unit) {
    val g = create() as Graphics2D
    try {
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.draw()
    } finally { g.dispose() }
}
internal fun avatar(displayName: String): JLabel = object : JLabel() {
    init { preferredSize = Dimension(38, 38); font = face(17, true) }
    override fun paintComponent(g: Graphics) = g.smooth {
        val y = (height - 38) / 2
        color = if (foreground.red > 150) Color(0x514b43) else Color(0xe6ded2)
        fillOval(0, y, 38, 38)
        color = foreground
        val letter = displayName.substring(displayName.offsetByCodePoints(displayName.length, -1))
        drawString(letter, (38 - fontMetrics.stringWidth(letter)) / 2, y + (38 + fontMetrics.ascent - fontMetrics.descent) / 2)
    }
}
internal fun button(title: String, command: () -> Unit): JButton = object : JButton() {
    override fun paintComponent(g: Graphics) {
        val fill = background
        g.smooth {
            val tone = getClientProperty("tone")
            if (tone == "selected" || tone == "accent" || model.isRollover || isFocusOwner || model.isPressed) {
                color = when {
                    !isEnabled -> Color(128, 122, 116, 110)
                    tone == "selected" || tone == "accent" -> fill
                    else -> Color(128, 122, 116, if (model.isPressed) 55 else 26)
                }
                fillRoundRect(0, 0, width, height, 17, 17)
            }
            if (isFocusOwner) { color = foreground; drawRoundRect(1, 1, width - 3, height - 3, 16, 16) }
        }
        super.paintComponent(g)
    }
}.apply {
    putClientProperty("html.disable", true)
    text = title
    font = face(13)
    cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
    border = EmptyBorder(7, 10, 7, 10)
    isContentAreaFilled = false
    isFocusPainted = false
    isRolloverEnabled = true
    isOpaque = false
    addActionListener { command() }
}
internal fun scroll(child: Component) = JScrollPane(child).apply {
    border = null
    isOpaque = false
    viewport.isOpaque = false
    verticalScrollBar.unitIncrement = 24
    horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
}
internal fun tint(root: Component, ink: Ink) {
    if (root !is JComponent || root.getClientProperty("original") == true) return
    root.foreground = when {
        root.getClientProperty("tone") == "accent" -> ink.paper
        root.getClientProperty("muted") == true -> ink.soft
        root is JButton -> ink.accent
        else -> ink.text
    }
    if (root is JTextComponent) { root.caretColor = ink.text; root.selectionColor = ink.selected; root.selectedTextColor = ink.text }
    root.background = when (root.getClientProperty("tone")) {
        "side" -> ink.side
        "card" -> ink.card
        "accent" -> ink.accent
        "selected" -> ink.selected
        "line" -> ink.line
        else -> if (root is AbstractButton) ink.card else ink.paper
    }
    root.components.forEach { tint(it, ink) }
}

internal enum class ReadingMode { CHAT, SIDE_BY_SIDE, WORK }

/** The same three components move between layouts; a direction change starts at the current
 * positions. Never clone the editor or preview. Hide offscreen panes from keyboard traversal. */
internal class ReadingDesk(private val navigation: JComponent, private val chat: JComponent, private val file: JComponent) : JPanel(null) {
    var mode = ReadingMode.CHAT
        private set
    var inList = true
        private set
    val narrow get() = width < 675
    private var listWidth = 244
    private var ratio = .47
    private val navBar = divider(true)
    private val fileBar = divider(false)
    private val parts = listOf(navigation, navBar, chat, fileBar, file)
    private val timer = Timer(16) { movePanes() }
    private var start = 0L
    private var origin = emptyList<Rectangle>()
    private var moved = false
    var onResize: () -> Unit = {}

    init {
        parts.forEach { add(it) }
        addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) { timer.stop(); doLayout(); onResize() }
        })
    }

    private fun divider(nav: Boolean) = panel(tone = "line").apply {
        cursor = Cursor.getPredefinedCursor(Cursor.E_RESIZE_CURSOR)
        val drag = object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2) { if (nav) listWidth = 244 else ratio = .47; reset() }
            }
            override fun mouseDragged(e: MouseEvent) {
                val point = SwingUtilities.convertPoint(e.component, e.point, this@ReadingDesk)
                if (nav) listWidth = point.x.coerceIn(188, 370)
                else ratio = ((point.x - chat.x).toDouble() / (this@ReadingDesk.width - chat.x).coerceAtLeast(1)).coerceIn(.28, .74)
                reset()
            }
        }
        addMouseListener(drag); addMouseMotionListener(drag)
    }

    fun resetWidths() { listWidth = 244; ratio = .47; reset() }
    private fun reset() { timer.stop(); doLayout(); repaint() }
    private fun positions(): List<Rectangle> {
        val split = mode != ReadingMode.CHAT
        val alone = narrow && split
        val nav = when {
            narrow -> if (inList) width else 0
            mode == ReadingMode.WORK || split && width < 925 -> 0
            else -> minOf(listWidth, width - if (split) 680 else 380)
        }
        val left = nav + if (nav in 1 until width) 4 else 0
        val middle = when {
            narrow && inList -> width * 2
            alone -> 0
            !split -> width
            else -> left + ((width - left) * ratio).toInt().coerceIn(342, width - left - 292)
        }
        val navSize = if (narrow) width else if (nav > 0) nav else listWidth
        val divider = if (middle in 1 until width) 4 else 0
        return listOf(Rectangle(nav - navSize, 0, navSize, height), Rectangle(nav, 0, left - nav, height),
            Rectangle(if (alone && !inList) -width else left, 0, if (narrow) width else middle - left, height),
            Rectangle(middle, 0, divider, height), Rectangle(middle + divider, 0, if (middle >= width) width else width - middle - divider, height))
    }

    fun showMode(next: ReadingMode, list: Boolean = false) {
        mode = next
        inList = list
        val motion = Toolkit.getDefaultToolkit().getDesktopProperty("win.animation.on") != false &&
            Toolkit.getDefaultToolkit().getDesktopProperty("win.clientAreaAnimation.on") != false
        if (!isShowing || !motion || !moved) reset() else {
            origin = parts.map { it.bounds }
            start = System.nanoTime()
            timer.restart()
        }
        moved = true
    }

    override fun doLayout() { if (!timer.isRunning) applyPositions(positions()) }
    private fun applyPositions(boxes: List<Rectangle>) {
        parts.forEachIndexed { index, part ->
            val box = boxes[index]
            part.isVisible = box.width > 0 && box.x < width && box.x + box.width > 0
            if (part.bounds != box) { part.bounds = box; part.revalidate() }
        }
    }
    private fun movePanes() {
        val t = ((System.nanoTime() - start) / 360_000_000.0).coerceIn(0.0, 1.0)
        val f = 1 - (1 - t) * (1 - t) * (1 - t)
        applyPositions(positions().mapIndexed { i, end ->
            val from = origin[i]
            Rectangle(from.x + ((end.x - from.x) * f).toInt(), 0, from.width + ((end.width - from.width) * f).toInt(), height)
        })
        repaint()
        if (t == 1.0) timer.stop()
    }
}
