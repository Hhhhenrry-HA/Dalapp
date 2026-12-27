package com.henry.dalapp.desktop

import java.awt.*
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.*
import kotlin.math.roundToInt

internal enum class ReadingMode(val title: String, val glyph: Glyph) {
    CHAT("聊天", Glyph.CHAT), SIDE_BY_SIDE("并排", Glyph.SPLIT), WORK("工作", Glyph.WORK),
}

/** One toolbar spans chat and reader. All three surfaces stay mounted, including while reversing a glide. */
internal class ReadingDesk(
    private val navigation: JComponent, private val header: JComponent,
    private val chat: JComponent, private val file: JComponent,
) : JPanel(null) {
    var mode = ReadingMode.CHAT
        private set
    var inList = false
        private set
    val narrow get() = width <= 690
    val collapsed get() = narrow || mode == ReadingMode.WORK || mode != ReadingMode.CHAT && width <= 1100
    private var metrics = DeskSize(0, 0)
    private var ratio: Double? = null
    private var from = emptyList<Rectangle>()
    private var began = 0L
    private var initialized = false
    private val timer = Timer(16) { advance() }
    var onResize: (DeskSize) -> Unit = {}
    var onModes: (ReadingMode, Boolean, Double) -> Unit = { _, _, _ -> }
    private var marker = 0.0
    private var oldMarker = 0.0
    private val currentMarker get() = if (metrics.single && mode == ReadingMode.WORK) 1.0 else mode.ordinal.toDouble()
    private val curtain = object : JPanel() {
        init {
            isOpaque = false
            addMouseListener(object : MouseAdapter() { override fun mousePressed(e: MouseEvent) = hideList() })
            addMouseWheelListener { it.consume() }
        }
        override fun paintComponent(g: Graphics) { g.color = Color(24, 18, 10, 35); g.fillRect(0, 0, width, height) }
    }
    private val splitter = object : JPanel() {
        private var hot = false
        init {
            isOpaque = false; isFocusable = true; cursor = Cursor.getPredefinedCursor(Cursor.E_RESIZE_CURSOR)
            getAccessibleContext().accessibleName = "调整阅读区宽度，左右键移动，双击复位"
            val drag = object : MouseAdapter() {
                override fun mouseEntered(e: MouseEvent) { hot = true; repaint() }
                override fun mouseExited(e: MouseEvent) { hot = false; repaint() }
                override fun mouseClicked(e: MouseEvent) { if (e.clickCount == 2) resetWidths() }
                override fun mouseDragged(e: MouseEvent) {
                    val p = SwingUtilities.convertPoint(e.component, e.point, parent)
                    resizeFile(parent.width - p.x)
                }
            }
            addMouseListener(drag); addMouseMotionListener(drag)
            bind("LEFT", true) { resizeFile(file.width + 24) }; bind("RIGHT", true) { resizeFile(file.width - 24) }
            bind("ENTER", true) { resetWidths() }
        }
        override fun paintComponent(g: Graphics) {
            g.color = foreground.alpha(if (hot || isFocusOwner) 140 else 22)
            g.fillRect(4, 0, if (hot || isFocusOwner) 2 else 1, height)
        }
    }
    private val toast = object : JLabel() {
        init {
            isVisible = false; font = face(13); border = BorderFactory.createEmptyBorder(13, 16, 13, 16)
            putClientProperty("html.disable", true); putClientProperty("tone", "card")
        }
        override fun paintComponent(g: Graphics) {
            g.smooth {
                color = background; fillRoundRect(0, 0, width, height, 32, 32)
                color = foreground.alpha(40); drawRoundRect(0, 0, width - 1, height - 1, 32, 32)
            }
            super.paintComponent(g)
        }
    }
    private val dismiss = Timer(2300) { toast.isVisible = false }.apply { isRepeats = false }
    private val sheet = object : Paper() {
        override fun isOptimizedDrawingEnabled() = false
    }.apply {
        layout = null
        add(toast); add(splitter); add(header); add(chat); add(file)
    }
    fun notifyModel(value: String?) {
        toast.text = value.orEmpty(); toast.isVisible = value != null
        if (value != null) { positionToast(); dismiss.restart() } else dismiss.stop()
    }
    private fun positionToast() {
        val w = minOf(toast.preferredSize.width, (sheet.width - 32).coerceAtLeast(0))
        toast.setBounds(sheet.width - 16 - w, metrics.title + 4, w, toast.preferredSize.height)
    }
    private val parts = listOf(navigation, sheet, chat, file)
    init {
        putClientProperty("tone", "side")
        add(navigation); add(curtain); add(sheet)
    }
    override fun isOptimizedDrawingEnabled() = false
    private fun resizeFile(pixels: Int) {
        if (sheet.width < 727 || metrics.single) return
        ratio = pixels.coerceIn(342, sheet.width - 385).toDouble() / sheet.width
        reset()
    }
    fun resetWidths() { ratio = null; reset() }
    private fun reset() { timer.stop(); doLayout(); repaint() }
    fun hideList() { if (inList) showMode(mode) }

    private fun positions(): List<Rectangle> {
        val list = metrics.list
        val left = if (collapsed) 0 else list
        val w = width - left
        val top = metrics.title
        val h = (height - top).coerceAtLeast(0)
        val split = mode != ReadingMode.CHAT
        val span = when { mode != ReadingMode.WORK -> .47; width <= 1100 -> .56; else -> .64 }
        val reader = if (metrics.single) w else (w * (ratio ?: span)).roundToInt().coerceIn(342, maxOf(342, w - 385))
        val x = if (split) w - reader else w
        return listOf(
            Rectangle(if (collapsed && !inList) -list else 0, 0, list, height),
            Rectangle(left, 0, w, height),
            Rectangle(if (metrics.single && split) -w else 0, top, if (metrics.single) w else x, h),
            Rectangle(x, top, reader, h),
        )
    }
    fun showMode(next: ReadingMode, list: Boolean = false) {
        val target = if (width <= 850 && next == ReadingMode.SIDE_BY_SIDE) ReadingMode.WORK else next
        if (target != mode) ratio = null
        mode = target
        inList = list && collapsed
        val motion = Toolkit.getDefaultToolkit().getDesktopProperty("win.animation.on") != false &&
            Toolkit.getDefaultToolkit().getDesktopProperty("win.clientAreaAnimation.on") != false
        if (isShowing && initialized && motion) {
            from = parts.map { it.bounds }; oldMarker = marker; began = System.nanoTime()
            timer.restart(); advance()
        } else reset()
        initialized = true
    }
    override fun doLayout() {
        val next = DeskSize(width, SwingUtilities.getWindowAncestor(this)?.height ?: height)
        if (metrics != next) {
            timer.stop()
            metrics = next
            if (metrics.single && mode == ReadingMode.SIDE_BY_SIDE) mode = ReadingMode.CHAT
            if (!collapsed) inList = false
            onResize(metrics)
        }
        if (!timer.isRunning) applyPositions(positions(), currentMarker)
    }
    private fun applyPositions(boxes: List<Rectangle>, position: Double) {
        marker = position
        parts.forEachIndexed { i, part ->
            val box = boxes[i]
            part.isVisible = box.width > 0 && box.x < part.parent.width && box.x + box.width > 0
            if (part.bounds != box) { part.bounds = box; part.revalidate() }
        }
        curtain.isVisible = inList; curtain.setBounds(0, 0, width, height)
        header.setBounds(0, 0, sheet.width, metrics.title)
        if (toast.isVisible) positionToast()
        splitter.isVisible = !metrics.single && file.isVisible && file.x > 0
        splitter.setBounds(file.x - 4, file.y, 9, file.height)
        onModes(mode, collapsed, marker)
    }
    private fun advance() {
        val time = ((System.nanoTime() - began) / 360_000_000.0).coerceIn(0.0, 1.0)
        val f = glide(time)
        fun interpolate(a: Int, b: Int) = a + ((b - a) * f).roundToInt()
        applyPositions(positions().mapIndexed { i, end ->
            val origin = from[i]
            Rectangle(interpolate(origin.x, end.x), end.y, interpolate(origin.width, end.width), end.height)
        }, oldMarker + (currentMarker - oldMarker) * f)
        if (time == 1.0) timer.stop()
        repaint()
    }
    // Solve x for the elapsed time before evaluating the design's cubic-bezier(.22,.74,.18,1).
    private fun glide(t: Double): Double {
        if (t == 0.0 || t == 1.0) return t
        fun curve(u: Double, a: Double, b: Double) = 3 * u * (1 - u) * ((1 - u) * a + u * b) + u * u * u
        var lo = 0.0; var hi = 1.0
        repeat(14) { val mid = (hi + lo) / 2; if (curve(mid, .22, .18) < t) lo = mid else hi = mid }
        return curve((hi + lo) / 2, .74, 1.0)
    }
}
