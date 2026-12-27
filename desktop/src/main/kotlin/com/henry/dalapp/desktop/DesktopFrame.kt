package com.henry.dalapp.desktop

import java.awt.*
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.WindowEvent
import javax.swing.*
import javax.swing.border.EmptyBorder
import kotlin.math.roundToInt

/** The client owns its caption. Keep resizing outside the component tree of the editor and reader. */
internal class DesktopFrame(private val window: JFrame, ink: Ink) : JPanel(BorderLayout()) {
    private val caption = panel(tone = "side").apply { border = EmptyBorder(0, 17, 0, 0) }
    private val max = tool(Glyph.MAX, "最大化", 16) { maximize() }
    private val controls = panel(GridLayout(1, 3)).apply {
        add(tool(Glyph.MIN, "最小化", 16) { window.extendedState = window.extendedState or Frame.ICONIFIED })
        add(max)
        add(tool(Glyph.CLOSE, "关闭", 16) { window.dispatchEvent(WindowEvent(window, WindowEvent.WINDOW_CLOSING)) })
        components.filterIsInstance<DeskButton>().forEachIndexed { i, button ->
            button.radius = 0; button.putClientProperty("tone", if (i == 2) "close" else "caption")
        }
    }
    private val body = panel()
    private val maximized get() = window.extendedState and Frame.MAXIMIZED_BOTH == Frame.MAXIMIZED_BOTH
    private var normal: Rectangle? = null
    private var snap: Rectangle? = null
    init {
        val desktop = usable(window.graphicsConfiguration)
        window.isUndecorated = true
        window.minimumSize = Dimension(320, 520)
        val side = ((desktop.width - 1120) / 3).coerceIn(0, desktop.width / 20)
        val top = if (desktop.width > 1120) (desktop.height / 10 - 48).coerceIn(10, 64) else 0
        window.setBounds(desktop.x + side, desktop.y + top, desktop.width - 2 * side, desktop.height - 2 * top)
        val brand = label("Dalapp", 13).apply {
            putClientProperty("sub", true); iconTextGap = 8
            icon = object : Icon {
                override fun getIconWidth() = 17
                override fun getIconHeight() = 17
                override fun paintIcon(c: Component, g: Graphics, x: Int, y: Int) {
                    g.drawImage(window.iconImages.last(), x, y, 17, 17, c)
                }
            }
        }
        caption.add(brand); caption.add(controls, BorderLayout.EAST)
        add(caption, BorderLayout.NORTH); add(body)
        val mover = object : MouseAdapter() {
            private var anchor: Point? = null
            private var moving = false
            override fun mouseClicked(e: MouseEvent) { if (SwingUtilities.isLeftMouseButton(e) && e.clickCount == 2) maximize() }
            override fun mousePressed(e: MouseEvent) {
                if (!SwingUtilities.isLeftMouseButton(e)) return
                moving = false; anchor = SwingUtilities.convertPoint(e.component, e.point, this@DesktopFrame)
            }
            override fun mouseDragged(e: MouseEvent) {
                val at = anchor ?: return
                val point = e.locationOnScreen
                if (!moving) {
                    if (point.distance(window.x + at.x.toDouble(), window.y + at.y.toDouble()) < 4) return
                    moving = true
                    if (maximized || window.bounds == snap) {
                        val restore = normal ?: window.bounds
                        at.x = (restore.width * at.x.toDouble() / window.width).roundToInt()
                        window.extendedState = Frame.NORMAL; window.bounds = restore
                        snap = null
                    }
                }
                window.setLocation(point.x - at.x, point.y - at.y)
            }
            override fun mouseReleased(e: MouseEvent) {
                anchor = null
                if (!moving) return
                moving = false
                val p = e.locationOnScreen
                val gc = GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices.map { it.defaultConfiguration }
                    .firstOrNull { it.bounds.contains(p) } ?: window.graphicsConfiguration
                val screen = usable(gc)
                val left = p.x <= screen.x + 6; val right = p.x >= screen.x + screen.width - 7
                if (left || right) {
                    normal = window.bounds
                    val half = maxOf(screen.width / 2, window.minimumSize.width)
                    val topEdge = p.y <= screen.y + 32; val bottomEdge = p.y >= screen.y + screen.height - 32
                    val h = if (topEdge || bottomEdge) maxOf(screen.height / 2, window.minimumSize.height) else screen.height
                    val target = Rectangle(if (left) screen.x else screen.x + screen.width - half,
                        if (bottomEdge) screen.y + screen.height - h else screen.y, half, h)
                    window.bounds = target; snap = target
                } else if (p.y <= screen.y + 6) maximize()
                else if (window.y < screen.y) window.setLocation(window.x, screen.y)
            }
        }
        for (part in listOf(caption, brand)) { part.addMouseListener(mover); part.addMouseMotionListener(mover) }
        window.addWindowStateListener {
            max.icon = LineIcon(if (maximized) Glyph.RESTORE else Glyph.MAX, 16)
            max.describe(if (maximized) "向下还原" else "最大化")
        }
        window.glassPane = resizeEdges().also { it.isVisible = true }
        window.glassPane.isVisible = true
        tint(this, ink)
    }
    fun theme(ink: Ink) = tint(caption, ink)
    fun showPage(page: JComponent) {
        if (page.parent === body) return
        body.removeAll(); body.add(page); revalidate(); repaint()
    }
    override fun doLayout() {
        val size = DeskSize(width, height)
        caption.preferredSize = Dimension(1, size.caption)
        controls.preferredSize = Dimension(if (size.single) 114 else 138, size.caption)
        super.doLayout()
    }
    private fun usable(gc: GraphicsConfiguration): Rectangle {
        val i = Toolkit.getDefaultToolkit().getScreenInsets(gc)
        return gc.bounds.apply { x += i.left; y += i.top; width -= i.left + i.right; height -= i.top + i.bottom }
    }
    private fun maximize() {
        if (maximized) window.extendedState = Frame.NORMAL else {
            normal = window.bounds; window.extendedState = Frame.MAXIMIZED_BOTH
        }
    }
    private fun resizeEdges() = object : JComponent() {
        private fun dx(x: Int) = when { x < 5 -> -1; x >= width - 5 -> 1; else -> 0 }
        private fun dy(y: Int) = when { y < 5 -> -1; y >= height - 5 -> 1; else -> 0 }
        override fun contains(x: Int, y: Int) = !maximized && (dx(x) != 0 || dy(y) != 0)
        init {
            val listener = object : MouseAdapter() {
                private var start = Point()
                private var before = Rectangle()
                private var xEdge = 0; private var yEdge = 0
                override fun mouseMoved(e: MouseEvent) {
                    val x = dx(e.x); val y = dy(e.y)
                    cursor = Cursor.getPredefinedCursor(when {
                        x == 0 -> Cursor.N_RESIZE_CURSOR
                        y == 0 -> Cursor.E_RESIZE_CURSOR
                        x == y -> Cursor.NW_RESIZE_CURSOR
                        else -> Cursor.NE_RESIZE_CURSOR
                    })
                }
                override fun mousePressed(e: MouseEvent) {
                    start = e.locationOnScreen; before = window.bounds; xEdge = dx(e.x); yEdge = dy(e.y)
                }
                override fun mouseDragged(e: MouseEvent) {
                    if (maximized || !SwingUtilities.isLeftMouseButton(e)) return
                    val w = maxOf(window.minimumSize.width, before.width + (e.xOnScreen - start.x) * xEdge)
                    val h = maxOf(window.minimumSize.height, before.height + (e.yOnScreen - start.y) * yEdge)
                    window.setBounds(if (xEdge < 0) before.x + before.width - w else before.x,
                        if (yEdge < 0) before.y + before.height - h else before.y, w, h)
                }
            }
            addMouseListener(listener); addMouseMotionListener(listener)
        }
    }
}
