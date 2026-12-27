package com.henry.dalapp.desktop

import com.henry.dalapp.agent.DeliverResponseProtocol
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ToolReceipts
import com.henry.dalapp.host.ActiveToolCalls
import com.henry.dalapp.host.HostedChatPages
import com.henry.dalapp.host.ToolActivity
import com.henry.dalapp.host.ToolTimeline
import java.awt.Cursor
import java.awt.Point
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.*
import javax.swing.text.*

/** A plain styled document, not HTML. File links resolve to committed receipts, not model text;
 * step lines resolve to the shared call/receipt pairing, never to raw tool output. */
internal class Transcript(private val open: (DesktopDelivery) -> Unit, private val openSteps: (ToolActivity) -> Unit) {
    private val text = object : JTextPane() {
        override fun getScrollableTracksViewportWidth() = true
    }.apply {
        isEditable = false
        border = BorderFactory.createEmptyBorder(10, 21, 18, 21)
        (caret as DefaultCaret).updatePolicy = DefaultCaret.NEVER_UPDATE
        val handler = object : MouseAdapter() {
            private fun link(event: MouseEvent): Any? {
                val index = viewToModel2D(event.point)
                if (index !in 0 until document.length) return null
                val bounds = modelToView2D(index) ?: return null
                if (event.y > bounds.maxY || event.x > bounds.x + 18) return null
                val attributes = styledDocument.getCharacterElement(index).attributes
                return attributes.getAttribute(DesktopDelivery::class.java) ?: attributes.getAttribute(ToolActivity::class.java)
            }
            override fun mouseClicked(event: MouseEvent) {
                if (!SwingUtilities.isLeftMouseButton(event) || selectionStart != selectionEnd) return
                when (val target = link(event)) {
                    is DesktopDelivery -> open(target)
                    is ToolActivity -> openSteps(target)
                }
            }
            override fun mouseMoved(event: MouseEvent) {
                cursor = Cursor.getPredefinedCursor(if (link(event) == null) Cursor.TEXT_CURSOR else Cursor.HAND_CURSOR)
            }
        }
        addMouseListener(handler); addMouseMotionListener(handler)
    }
    val pane = scroll(text)
    private var owner: ChatAddress? = null
    private var stamp = ""
    private var starts = mapOf<String, Int>()
    private var generation = 0
    var deliveries: List<DesktopDelivery> = emptyList()
        private set
    /** The step groups of the latest render, by their first batch, so an open reading pane can follow its group. */
    private var activities = emptyMap<String, ToolActivity>()
    fun activity(anchor: String) = activities[anchor]

    private data class Anchor(val id: String, val offset: Int, val y: Int)
    private fun readingPoint(): Anchor? {
        val bar = pane.verticalScrollBar
        if (bar.value + bar.visibleAmount >= bar.maximum - 28) return null
        val at = text.viewToModel2D(pane.viewport.viewPosition)
        val row = starts.entries.lastOrNull { it.value <= at } ?: return null
        return Anchor(row.key, at - row.value, (text.modelToView2D(at)?.y?.toInt() ?: bar.value) - bar.value)
    }
    private fun restore(anchor: Anchor?) {
        val ticket = ++generation
        SwingUtilities.invokeLater {
            if (ticket != generation) return@invokeLater
            val start = anchor?.let { starts[it.id] }
            val bar = pane.verticalScrollBar
            if (anchor == null || start == null) bar.value = bar.maximum
            else {
                val index = (start + anchor.offset).coerceAtMost(text.document.length)
                val y = text.modelToView2D(index)?.y?.toInt() ?: return@invokeLater
                pane.viewport.viewPosition = Point(0, (y - anchor.y).coerceAtLeast(0))
            }
        }
    }

    fun clear() {
        generation++
        owner = null
        starts = emptyMap()
        deliveries = emptyList()
        activities = emptyMap()
        text.styledDocument = DefaultStyledDocument()
    }

    fun render(id: ChatAddress, pages: HostedChatPages, verified: Boolean, ink: Ink) {
        val files = id.home.files
        val draft = pages.visibleDraft(verified)
        val run = pages.head?.assistant?.active
        val live = pages.visibleToolActivity(run, verified)
        val key = "${pages.first}:${pages.last}:${pages.head?.changeToken}:${ink.dark}:${draft?.row?.id}:" +
            "${run?.status}:${live?.runningCallIds}"
        if (owner == id && stamp == key) return
        val anchor = if (owner == id) readingPoint() else null
        stamp = key
        owner = id
        val products = mutableListOf<DesktopDelivery>()
        val groups = mutableMapOf<String, ToolActivity>()
        val doc = DefaultStyledDocument()
        val positions = linkedMapOf<String, Int>()
        fun paragraph(value: String, user: Boolean = false, muted: Boolean = false, link: Any? = null) {
            if (value.isBlank()) return
            val style = SimpleAttributeSet().apply {
                StyleConstants.setFontFamily(this, face().family)
                StyleConstants.setFontSize(this, if (muted) 13 else 16)
                StyleConstants.setForeground(this, when { link is DesktopDelivery -> ink.accent; muted || user -> ink.soft; else -> ink.text })
                when (link) {
                    is DesktopDelivery -> { StyleConstants.setUnderline(this, true); addAttribute(DesktopDelivery::class.java, link) }
                    is ToolActivity -> addAttribute(ToolActivity::class.java, link)
                }
            }
            val at = doc.length
            doc.insertString(at, value.trimEnd() + "\n", style)
            val format = SimpleAttributeSet().apply {
                StyleConstants.setAlignment(this, if (user) StyleConstants.ALIGN_RIGHT else StyleConstants.ALIGN_LEFT)
                StyleConstants.setLineSpacing(this, .28f)
            }
            doc.setParagraphAttributes(at, doc.length - at, format, false)
            doc.setParagraphAttributes(at, 1, SimpleAttributeSet().apply {
                StyleConstants.setSpaceAbove(this, if (user) 15f else 5f)
            }, false)
            doc.setParagraphAttributes(doc.length - 1, 1, SimpleAttributeSet().apply {
                StyleConstants.setSpaceBelow(this, 12f)
            }, false)
        }
        val receipts = ToolReceipts(pages.history.map { it.row })
        // Same pairing as the phone: each group of tool rounds becomes one collapsed line.
        val timeline = ToolTimeline(pages.history.map { it.row }, privateChat = true)
        val generating = verified && (run?.status == "RUNNING" || run?.status == "APPROVAL")
        val running = live?.let { ActiveToolCalls(it.batchId, it.runningCallIds) }
        val waiting = run?.takeIf { it.status == "APPROVAL" }?.approvalCall?.wireId()
        for (entry in pages.history + listOfNotNull(draft)) {
            val row = entry.row
            val start = doc.length
            when (row.role) {
                MessageRole.USER -> {
                    val names = row.attachments.joinToString("   ") { it.name }
                    val attachment = names.ifBlank { if (entry.hasAttachments) "已发送附件" else "" }
                    paragraph(listOf(attachment, row.content).filter(String::isNotBlank).joinToString("  ·  "), user = true)
                }
                MessageRole.ASSISTANT -> {
                    paragraph(DeliverResponseProtocol.readableText(row, receipts))
                    if (entry !== draft && timeline.anchor(row.id) == row.id) {
                        timeline.activity(row, generating, running, waiting)?.let {
                            groups[it.anchor] = it
                            paragraph(it.summary(), muted = true, link = it)
                        }
                    }
                }
                MessageRole.NOTICE -> paragraph(row.content, muted = true)
                MessageRole.CHECKPOINT -> paragraph("已整理上下文", muted = true)
                MessageRole.TOOL -> Unit // Never show a raw tool result as the assistant's answer.
            }
            if (entry !== draft && (row.role == MessageRole.TOOL || row.role == MessageRole.ASSISTANT)) {
                files.deliveries(row).forEach { delivery -> products.add(delivery); paragraph("▤  ${delivery.name}", link = delivery) }
            }
            if (doc.length > start) positions[row.id] = start
        }
        if (doc.length == 0 && verified) paragraph("还没有消息", muted = true)
        starts = positions
        deliveries = products
        activities = groups
        text.styledDocument = doc
        restore(anchor)
    }
}
