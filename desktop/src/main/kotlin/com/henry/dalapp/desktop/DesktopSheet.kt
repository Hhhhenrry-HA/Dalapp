package com.henry.dalapp.desktop

import java.awt.*
import java.awt.geom.RoundRectangle2D
import javax.swing.*
import javax.swing.border.EmptyBorder

/** Modal, keyboard-dismissible controls above the existing conversation, never an HTML surface. */
internal class DesktopSheet(private val parent: JComponent, title: String, private val ink: Ink, width: Int = 416) {
    private val owner = SwingUtilities.getWindowAncestor(parent)
    private val dialog = JDialog(owner, title, Dialog.ModalityType.APPLICATION_MODAL).apply {
        isUndecorated = true; defaultCloseOperation = WindowConstants.DISPOSE_ON_CLOSE
    }
    private val rows = stack()
    private val head = panel(BorderLayout(8, 0), "card").apply {
        border = EmptyBorder(18, 24, 0, 18)
        add(label(title, 17, true)); add(tool(Glyph.CLOSE, "关闭") { close() }, BorderLayout.EAST)
    }
    private val content = panel(tone = "card").apply {
        add(head, BorderLayout.NORTH)
        add(scroll(panel().apply { add(rows, BorderLayout.NORTH) }))
        bind("ESCAPE") { close() }
    }
    private val measure = minOf(width, ((owner?.width ?: width) * .94).toInt())
    init {
        rows.border = EmptyBorder(16, 24, 24, 24)
        dialog.contentPane = content
    }
    fun add(view: JComponent, height: Int) { rows.add(view.lineHeight(height)) }
    fun gap(h: Int = 10) { add(panel(), h) }
    fun note(value: String) {
        val text = JTextArea(value).apply {
            font = face(13); lineWrap = true; wrapStyleWord = true; isEditable = false; isOpaque = false
            border = EmptyBorder(3, 0, 3, 0); putClientProperty("sub", true)
            setSize((measure - 56).coerceAtLeast(1), 1)
        }
        add(text, maxOf(26, text.preferredSize.height))
    }
    fun entry(glyph: Glyph, title: String, checked: Boolean = false, action: () -> Unit) {
        val choice = button("") { close(); action() }.apply {
            layout = BorderLayout(10, 0); border = EmptyBorder(0, 8, 0, 8)
            if (checked) putClientProperty("tone", "selected")
            add(label().apply { icon = LineIcon(glyph) }, BorderLayout.WEST)
            add(label(title, 14, checked))
            add(label(muted = true).apply { icon = LineIcon(if (checked) Glyph.CHECK else Glyph.RIGHT, 15) }, BorderLayout.EAST)
            describe(title)
        }
        add(choice, 41)
    }
    fun profile(tag: String?, name: String, device: String) {
        add(panel(BorderLayout(15, 0)).apply {
            add(label().apply { icon = Portrait(tag, 54) }, BorderLayout.WEST)
            add(panel(GridLayout(2, 1)).apply { add(label(name, 20, true)); add(label(device, 13, muted = true)) })
        }, 56)
        gap(14)
    }
    fun close() = dialog.dispose()
    fun show(focus: JComponent? = null) {
        val height = minOf(head.preferredSize.height + rows.preferredSize.height + 2, ((owner?.height ?: 720) * .9).toInt())
        content.border = BorderFactory.createLineBorder(ink.edge)
        tint(content, ink)
        dialog.setSize(measure, height)
        if (dialog.graphicsConfiguration.device.isWindowTranslucencySupported(GraphicsDevice.WindowTranslucency.PERPIXEL_TRANSPARENT)) {
            dialog.shape = RoundRectangle2D.Double(0.0, 0.0, measure.toDouble(), height.toDouble(), 36.0, 36.0)
        }
        dialog.setLocationRelativeTo(owner)
        val root = (owner as? RootPaneContainer)?.rootPane
        val shade = object : JComponent() {
            override fun paintComponent(g: Graphics) { g.color = Color(0, 0, 0, 77); g.fillRect(0, 0, width, height) }
        }
        val glass = root?.glassPane
        val wasVisible = glass?.isVisible == true
        if (root != null) { root.glassPane = shade; shade.isVisible = true }
        val detach = java.awt.event.HierarchyListener { if (!parent.isShowing) close() }
        parent.addHierarchyListener(detach)
        try {
            if (focus != null) SwingUtilities.invokeLater { focus.requestFocusInWindow() }
            dialog.isVisible = true
        } finally {
            parent.removeHierarchyListener(detach)
            if (root != null && glass != null) { root.glassPane = glass; glass.isVisible = wasVisible }
            dialog.dispose()
        }
    }
}

internal fun notice(parent: JComponent, ink: Ink, title: String, message: String) {
    DesktopSheet(parent, title, ink).apply { note(message); show() }
}
