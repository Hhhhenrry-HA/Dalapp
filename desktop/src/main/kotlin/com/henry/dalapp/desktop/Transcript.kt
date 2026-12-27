package com.henry.dalapp.desktop

import com.henry.dalapp.agent.DeliverResponseProtocol
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ToolReceipts
import com.henry.dalapp.host.*
import java.awt.*
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.*
import javax.swing.border.EmptyBorder
import javax.swing.text.*
import kotlin.math.roundToInt

/** A visual break between the attachment and question, kept together for selection and copying. */
private object AttachmentBreak
private class ChatKit : StyledEditorKit() {
    override fun getViewFactory(): ViewFactory {
        val base = super.getViewFactory()
        return ViewFactory { element ->
            when {
                element.attributes.isDefined(AttachmentBreak) -> object : LabelView(element) {
                    override fun getBreakWeight(axis: Int, pos: Float, len: Float) = if (axis == X_AXIS) ForcedBreakWeight else BadBreakWeight
                    override fun breakView(axis: Int, offset: Int, pos: Float, len: Float): View = this
                }
                element.name == AbstractDocument.ContentElementName -> object : LabelView(element) {
                    override fun getMinimumSpan(axis: Int) = if (axis == X_AXIS) 0f else super.getMinimumSpan(axis)
                }
                else -> base.create(element)
            }
        }
    }
}

/** A selectable styled document, not HTML. Click targets are actual delivery receipts or tool groups. */
internal class Transcript(private val open: (DesktopDelivery) -> Unit, private val openSteps: (ToolActivity) -> Unit) {
    private data class Anchor(val id: String, val offset: Int, val y: Int)
    private data class Block(
        val id: String, val start: Int, val last: Int, val time: Long, val mine: Boolean,
        val link: Any?, val width: Int, val muted: Boolean,
    )
    private var blocks = emptyList<Block>()
    private var owner: ChatAddress? = null
    private var other = ""
    private var ink = Ink(false)
    private var metrics = DeskSize(1280, 800)
    private var stamp = ""
    private var generation = 0
    private var lastSize = Dimension()
    private var restoring = false
    private var saved: Anchor? = null
    private var tipBlock: Block? = null
    var deliveries: List<DesktopDelivery> = emptyList()
        private set
    private var activities = emptyMap<String, ToolActivity>()
    fun activity(anchor: String) = activities[anchor]
    val groups get() = activities.values.toList()
    private val text: JTextPane = object : JTextPane() {
        override fun getScrollableTracksViewportWidth() = true
        override fun paintComponent(g: Graphics) {
            paintBubbles(g)
            super.paintComponent(g)
        }
        override fun getToolTipText(event: MouseEvent): String? {
            val block = at(event) ?: return null
            if (block.time <= 0) return null
            tipBlock = block
            val time = Instant.ofEpochMilli(block.time).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("yyyy年M月d日 HH:mm"))
            return "${if (block.mine) "我" else other} · $time"
        }
        override fun createToolTip(): JToolTip = JToolTip().apply {
            setUIForChat(this@Transcript.text)
        }
    }.apply {
        editorKit = ChatKit(); isEditable = false; isOpaque = false; border = EmptyBorder(0, 0, 0, 0)
        (caret as DefaultCaret).updatePolicy = DefaultCaret.NEVER_UPDATE
        ToolTipManager.sharedInstance().registerComponent(this)
        val handler = object : MouseAdapter() {
            override fun mouseClicked(event: MouseEvent) {
                if (!SwingUtilities.isLeftMouseButton(event) || selectionStart != selectionEnd) return
                when (val target = at(event)?.link) {
                    is DesktopDelivery -> open(target)
                    is ToolActivity -> openSteps(target)
                }
            }
            override fun mouseMoved(event: MouseEvent) {
                cursor = Cursor.getPredefinedCursor(if (at(event)?.link == null) Cursor.TEXT_CURSOR else Cursor.HAND_CURSOR)
            }
        }
        addMouseListener(handler); addMouseMotionListener(handler)
    }
    private fun JToolTip.setUIForChat(source: JComponent) {
        component = source; putClientProperty("html.disable", true); font = face(12); foreground = ink.sub; background = ink.card
        border = object : EmptyBorder(7, 38, 7, 12) {
            override fun paintBorder(c: Component, g: Graphics, x: Int, y: Int, width: Int, height: Int) {
                g.color = ink.edge; g.drawRect(x, y, width - 1, height - 1)
                Portrait(if (tipBlock?.mine == true) null else owner?.tag, 22).paintIcon(c, g, x + 9, y + (height - 22) / 2)
            }
        }
    }
    val pane = scroll(text).apply {
        viewport.addChangeListener {
            val size = viewport.extentSize
            if (size != lastSize && size.width > 0 && size.height > 0) {
                lastSize = size
                restore(saved)
            } else if (!restoring && size == lastSize) saved = readingPoint()
        }
    }
    private fun at(event: MouseEvent): Block? {
        val i = text.viewToModel2D(event.point)
        val block = blocks.lastOrNull { i >= it.start }?.takeIf { i <= it.last + 1 } ?: return null
        val point = text.modelToView2D(i) ?: return null
        if (event.y < point.y - 3 || event.y > point.maxY + 3 || event.x < point.x - 16 || event.x > point.x + 20) return null
        return block
    }
    private val padding get() = when { metrics.small -> 15; metrics.wide -> 21; else -> 19 }
    private val vertical get() = when { metrics.small -> 9; metrics.wide -> 14; else -> 11 }
    private fun widthOf(block: Block, area: Int) = minOf((area * if (metrics.small) .95 else .88).toInt(), block.width + 2 * padding + 3)
    private fun paintBubbles(g: Graphics) {
        if (blocks.isEmpty()) return
        val inset = text.insets.left
        val area = text.width - inset * 2
        if (area < 1) return
        val clip = g.clipBounds ?: return
        val first = text.viewToModel2D(Point(inset, clip.y))
        val last = text.viewToModel2D(Point(text.width - inset, clip.y + clip.height))
        g.smooth {
            color = ink.selected
            for (block in blocks) {
                if (!block.mine || block.last < first - 1 || block.start > last + 1) continue
                val top = text.modelToView2D(block.start) ?: continue
                val bottom = text.modelToView2D(block.last) ?: continue
                val w = widthOf(block, area)
                val x = inset + area - w
                val y = top.y.toInt() - vertical
                val h = (bottom.maxY - top.y).toInt() + vertical * 2
                translate(x, y); fill(bubbleShape(w, h, 21, 6)); translate(-x, -y)
            }
        }
    }
    private fun readingPoint(): Anchor? {
        val view = pane.viewport
        val pos = view.viewPosition.y
        if (pos + view.height >= text.height - 28) return null
        val at = text.viewToModel2D(Point(text.insets.left, pos))
        val block = blocks.lastOrNull { it.start <= at } ?: return null
        return Anchor(block.id, at - block.start, (text.modelToView2D(at)?.y?.toInt() ?: pos) - pos)
    }
    fun bottom() = restore(null)
    private fun restore(anchor: Anchor?) {
        saved = anchor; restoring = true
        val ticket = ++generation
        SwingUtilities.invokeLater {
            if (ticket != generation) return@invokeLater
            val extent = pane.viewport.extentSize
            if (extent.width > 0 && extent.height > 0) {
                fit(extent)
                val start = anchor?.let { value -> blocks.firstOrNull { it.id == value.id }?.start }
                val max = (text.height - extent.height).coerceAtLeast(0)
                val pos = if (anchor == null || start == null) max else {
                    val index = (start + anchor.offset).coerceIn(0, text.document.length)
                    (text.modelToView2D(index)?.y?.toInt() ?: max) - anchor.y
                }
                pane.viewport.viewPosition = Point(0, pos.coerceIn(0, max))
            }
            if (ticket == generation) restoring = false
        }
    }
    private var laidOutWidth = -1
    private fun fit(extent: Dimension) {
        val inset = metrics.inset(extent.width)
        val area = extent.width - inset * 2
        if (area <= 0) return
        if (laidOutWidth != area) {
            laidOutWidth = area
            val doc = text.styledDocument
            for ((index, block) in blocks.withIndex()) {
                val previous = blocks.getOrNull(index - 1)
                val gap = when {
                    previous == null -> 0
                    previous.link is ToolActivity && !block.mine -> if (metrics.tiny) 8 else 13
                    block.link is DesktopDelivery -> 15
                    else -> metrics.gap
                }
                val margin = if (metrics.small) 2f else 6f
                val left = if (block.mine) (area - widthOf(block, area) + padding).toFloat() else margin
                val font = if (block.muted) face(if (metrics.wide) 14 else 13) else ink.prose(metrics)
                val height = text.getFontMetrics(font).height
                val line = when { block.muted -> 1.7; block.mine -> 1.78; metrics.tiny -> 1.7; else -> 1.9 }
                val style = SimpleAttributeSet().apply {
                    StyleConstants.setLeftIndent(this, left)
                    StyleConstants.setRightIndent(this, if (block.mine) padding.toFloat() else margin)
                    StyleConstants.setLineSpacing(this, (font.size * line / height - 1).toFloat().coerceAtLeast(0f))
                }
                doc.setParagraphAttributes(block.start, block.last - block.start + 1, style, true)
                doc.setParagraphAttributes(block.start, 1, SimpleAttributeSet().apply {
                    StyleConstants.setSpaceAbove(this, (gap + if (block.mine) vertical else 0).toFloat())
                }, false)
                if (block.mine) doc.setParagraphAttributes(block.last, 1, SimpleAttributeSet().apply {
                    StyleConstants.setSpaceBelow(this, vertical.toFloat())
                }, false)
            }
        }
        val top = when { metrics.tiny -> 10; metrics.low -> 18; else -> (metrics.h * .042).roundToInt().coerceIn(24, 54) }
        val bottom = when { metrics.tiny -> 10; metrics.low -> 16; else -> 30 }
        text.border = EmptyBorder(top, inset, bottom, inset)
        text.setSize(extent.width, extent.height)
        val natural = text.preferredSize.height
        val extra = (extent.height - natural).coerceAtLeast(0) / 2
        if (extra > 0) text.border = EmptyBorder(top + extra, inset, bottom, inset)
        text.setSize(extent.width, maxOf(natural, extent.height))
        text.repaint()
    }
    fun clear() {
        generation++; owner = null; saved = null; restoring = false
        blocks = emptyList(); deliveries = emptyList(); activities = emptyMap(); text.styledDocument = DefaultStyledDocument()
    }
    fun render(id: ChatAddress, pages: HostedChatPages, verified: Boolean, palette: Ink, size: DeskSize = metrics, canOpen: Boolean = true) {
        val draft = pages.visibleDraft(verified)
        val run = pages.head?.assistant?.active
        val live = pages.visibleToolActivity(run, verified)
        val key = "${pages.first}:${pages.last}:${pages.head?.changeToken}:${draft?.row?.id}:${run?.status}:${live?.runningCallIds}:$verified:$canOpen"
        val changedSize = metrics.body != size.body || metrics.wide != size.wide
        if (metrics != size) { metrics = size; laidOutWidth = -1; restore(saved) }
        if (owner == id && stamp == key && ink == palette && !changedSize) return
        val anchor = if (owner == id) saved else null
        val selection = if (owner == id && text.selectionStart != text.selectionEnd) text.selectionStart to text.selectionEnd else null
        stamp = key; owner = id; ink = palette; laidOutWidth = -1
        other = pages.head?.assistant?.name.orEmpty()
        val products = mutableListOf<DesktopDelivery>()
        val groups = mutableMapOf<String, ToolActivity>()
        val doc = DefaultStyledDocument()
        val positions = mutableListOf<Block>()
        val prose = ink.prose(size); val small = face(if (metrics.wide) 14 else 13)
        fun style(font: Font, color: Color) = SimpleAttributeSet().apply {
            StyleConstants.setFontFamily(this, font.family); StyleConstants.setFontSize(this, font.size); StyleConstants.setForeground(this, color)
        }
        val rows = pages.history.map { it.row }
        val receipts = ToolReceipts(rows)
        val timeline = ToolTimeline(rows, privateChat = true)
        val generating = verified && (run?.status == "RUNNING" || run?.status == "APPROVAL")
        val running = live?.let { ActiveToolCalls(it.batchId, it.runningCallIds) }
        val waiting = run?.takeIf { it.status == "APPROVAL" }?.approvalCall?.wireId()
        for (entry in pages.history + listOfNotNull(draft)) {
            val row = entry.row
            var part = 0
            fun paragraph(value: String, mine: Boolean = false, muted: Boolean = false, link: Any? = null, attachment: String = "") {
                if (value.isBlank() && attachment.isBlank()) return
                val body = value.trimEnd()
                val start = doc.length
                val attrs = if (muted) style(small, if (link is DesktopDelivery) ink.sub else ink.soft) else style(prose, ink.text)
                fun glyph(icon: Glyph) = doc.insertString(doc.length, " ", SimpleAttributeSet(attrs).apply { StyleConstants.setIcon(this, LineIcon(icon, 15)) })
                if (attachment.isNotEmpty()) {
                    glyph(Glyph.FILE); doc.insertString(doc.length, "  $attachment", style(small, ink.sub))
                    if (body.isNotEmpty()) doc.insertString(doc.length, " ", SimpleAttributeSet().apply { addAttribute(AttachmentBreak, true) })
                }
                if (link != null) { glyph(if (link is ToolActivity) Glyph.TRACE else Glyph.FILE); doc.insertString(doc.length, "  ", attrs) }
                doc.insertString(doc.length, body, attrs)
                if (link != null) { doc.insertString(doc.length, "  ", attrs); glyph(if (link is ToolActivity) Glyph.RIGHT else Glyph.OUT) }
                val w = if (!mine) 0 else maxOf(body.lineSequence().maxOf { text.getFontMetrics(prose).stringWidth(it) },
                    if (attachment.isBlank()) 0 else text.getFontMetrics(small).stringWidth(attachment) + 32)
                positions.add(Block("${row.id}:${part++}",
                    start, doc.length - 1, row.createdAt, mine, link, w, muted))
                doc.insertString(doc.length, "\n", attrs)
            }
            when (row.role) {
                MessageRole.USER -> paragraph(row.content, mine = true, attachment = row.attachments.joinToString("   ") { it.name }.ifBlank { if (entry.hasAttachments) "已发送附件" else "" })
                MessageRole.ASSISTANT -> {
                    if (entry !== draft && timeline.anchor(row.id) == row.id) timeline.activity(row, generating, running, waiting)?.let {
                        groups[it.anchor] = it; paragraph(it.summary(), muted = true, link = it)
                    }
                    paragraph(DeliverResponseProtocol.readableText(row, receipts))
                }
                MessageRole.NOTICE -> paragraph(row.content, muted = true)
                MessageRole.CHECKPOINT -> paragraph("已整理上下文", muted = true)
                MessageRole.TOOL -> Unit
            }
            if (entry !== draft && (row.role == MessageRole.TOOL || row.role == MessageRole.ASSISTANT)) {
                id.home.files.deliveries(row).forEach { file -> products.add(file); paragraph(file.name, muted = true, link = file.takeIf { canOpen }) }
            }
        }
        if (positions.isEmpty() && verified) {
            val avatar = SimpleAttributeSet().apply { StyleConstants.setIcon(this, Portrait(id.tag, 68)) }
            doc.insertString(0, " ", avatar)
            doc.insertString(doc.length, "\n$other\n", style(face(20), ink.text).apply { StyleConstants.setBold(this, true) })
            doc.insertString(doc.length, "${id.home.label} · 还没有消息", style(face(), ink.sub))
            doc.setParagraphAttributes(0, doc.length, SimpleAttributeSet().apply {
                StyleConstants.setAlignment(this, StyleConstants.ALIGN_CENTER); StyleConstants.setLineSpacing(this, .32f)
            }, false)
        }
        blocks = positions; deliveries = products; activities = groups
        text.styledDocument = doc
        if (selection != null) text.select(selection.first.coerceAtMost(doc.length), selection.second.coerceAtMost(doc.length))
        restore(anchor)
    }
}
